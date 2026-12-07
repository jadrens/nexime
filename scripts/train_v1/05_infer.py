"""CLI & interactive inference helper for Qwen3-0.6B Pinyin LLM (Hybrid 4-Stage Pipeline)."""

from __future__ import annotations

import argparse
import os
import pickle
import re
import sys
import time
from functools import lru_cache
from itertools import accumulate
from typing import Any

import pypinyin
import torch
import torch.nn.functional as F
from pypinyin import Style
from transformers import AutoModelForCausalLM, AutoTokenizer

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)

from pinyin_utils import (
    CTX_TOKEN,
    EOS_TOKEN,
    OUT_TOKEN,
    PY_TOKEN,
    build_pinyin_token_ids,
    get_pinyin_vocab,
    load_pinyin_dicts,
    segment_pinyin,
)
from typo_graph import build_valid_typo_graph

DEFAULT_MODEL = "/content/drive/MyDrive/pinyin_llm/final_model_v3_typo"
LOCAL_LEXICON_PATH = "/content/work/lexicon/pinyin_lexicon.pkl"
DRIVE_LEXICON_PATH = "/content/drive/MyDrive/pinyin_llm/lexicon/pinyin_lexicon.pkl"


def _norm_syl(s: str) -> str:
    return re.sub(r"[^a-z0-9]", "", s.replace("ü", "v").lower())


def _parse_py_input(py_raw: str) -> tuple[str, list[str], set[int]]:
    py_lower = py_raw.replace("ü", "v").lower()
    chunks = [
        re.sub(r"[^a-z0-9]", "", c)
        for c in re.split(r"[\s']+", py_lower)
    ]
    chunks = [c for c in chunks if c]
    py_clean = "".join(chunks)
    boundaries: set[int] = set()
    if len(chunks) > 1:
        boundaries = set(accumulate(len(c) for c in chunks[:-1]))
    return py_clean, chunks, boundaries


def _fuzzy_canonical_str(py_clean: str) -> str:
    s = re.sub(r"([zcs])h", r"\1", py_clean)
    s = re.sub(r"([aei])ng", r"\1n", s)
    s = s.replace("lve", "lue").replace("nve", "nue")
    return s


def _jianpin_of_syls(word: str, syls: tuple[str, ...]) -> str:
    out = []
    for ch, sy in zip(word, syls):
        if "\u4e00" <= ch <= "\u9fff":
            if sy:
                out.append(sy[0])
        elif ch.isascii() and ch.isalnum():
            out.append(ch.lower())
    return "".join(out)


class LexiconMatcher:
    """CPU-only lexicon recall + phonetic consistency verifier."""

    def __init__(
        self,
        lexicon_path: str | None = None,
        syl_set: set[str] | None = None,
    ) -> None:
        load_pinyin_dicts()
        if syl_set is None:
            syl_set, _, _ = get_pinyin_vocab()
        self.syl_set = syl_set
        self.exact_map: dict[str, list[tuple[str, float, tuple[str, ...], str]]] = {}
        self.jianpin_map: dict[str, list[tuple[str, float, tuple[str, ...], str]]] = {}
        self.fuzzy_map: dict[str, list[tuple[str, float, tuple[str, ...], str]]] = {}
        self.char_pinyin: dict[str, tuple[str, ...]] = {}
        self.exact_word_index: dict[tuple[str, str], tuple[float, tuple[str, ...], str]] = {}
        self.lexicon_loaded = False

        _, self.reverse_typo_cost, self.reverse_typo_by_true = build_valid_typo_graph(
            self.syl_set
        )

        resolved = self._resolve_path(lexicon_path)
        if resolved and os.path.exists(resolved):
            with open(resolved, "rb") as f:
                data = pickle.load(f)
            self.exact_map = data.get("exact_map", {})
            self.jianpin_map = data.get("jianpin_map", {})
            self.fuzzy_map = data.get("fuzzy_map", {})
            self.char_pinyin = data.get("char_pinyin", {})
            self.lexicon_loaded = True

    @staticmethod
    def _resolve_path(lexicon_path: str | None) -> str | None:
        if lexicon_path is not None:
            return lexicon_path if os.path.exists(lexicon_path) else None
        for p in (LOCAL_LEXICON_PATH, DRIVE_LEXICON_PATH):
            if os.path.exists(p):
                return p
        return None

    @lru_cache(maxsize=32768)
    def get_char_readings(self, ch: str) -> tuple[str, ...]:
        readings = set(self.char_pinyin.get(ch, ()))
        for lst in pypinyin.pinyin(
            ch, style=Style.NORMAL, heteronym=True, v_to_u=False
        ):
            for s in lst:
                ns = _norm_syl(s)
                if ns:
                    readings.add(ns)
                    if ns == "lve":
                        readings.add("lue")
                    elif ns == "nve":
                        readings.add("nue")
        return tuple(sorted(readings))

    def _check_syls_boundaries(
        self, syls: tuple[str, ...], boundaries: set[int]
    ) -> bool:
        if not boundaries:
            return True
        pos = 0
        for sy in syls[:-1]:
            pos += len(sy)
            if pos not in boundaries and any(pos - len(sy) < b < pos for b in boundaries):
                return False
        ends = set(accumulate(len(s) for s in syls))
        return boundaries.issubset(ends)

    @staticmethod
    def _effective_exact_boost(
        word: str, base_boost: float, src: str, n_exact_hits: int
    ) -> float:
        n_han = sum(1 for ch in word if "\u4e00" <= ch <= "\u9fff")
        if n_han <= 2:
            return float(base_boost)
        if n_han == 3:
            len_bonus = 4.4 if src in ("moegirl", "thuocl", "web_slang", "zhwiki") else 4.0
            uniq_bonus = 1.2 if 1 <= n_exact_hits <= 3 else 0.0
            return min(12.0, float(base_boost) + len_bonus + uniq_bonus)
        per_char = 2.3 if src in ("moegirl", "thuocl", "web_slang", "zhwiki") else 1.8
        len_bonus = per_char * (n_han - 1)
        uniq_bonus = 1.5 if 1 <= n_exact_hits <= 3 else (0.7 if n_exact_hits <= 6 else 0.0)
        return min(16.0, float(base_boost) + len_bonus + uniq_bonus)

    def lookup_exact_boost(self, cand: str, py_clean: str) -> tuple[float, tuple[str, ...] | None]:
        exact_hits = self.exact_map.get(py_clean, ())
        n_hits = len(exact_hits)
        for word, boost, syls, src in exact_hits:
            if word == cand:
                return self._effective_exact_boost(word, float(boost), src, n_hits), syls
        return 0.0, None

    def match_pinyin_to_hanzi(
        self,
        cand: str,
        py_raw: str,
        known_syls: tuple[str, ...] | None = None,
    ) -> tuple[bool, int]:
        """Verify candidate strictly phonetically matches `py_raw`.

        Returns (matched, n_abbrevs) where n_abbrevs counts Jianpin-abbreviated Hanzi.
        """
        cand = cand.strip()
        if not cand:
            return False, 0
        py_clean, _, boundaries = _parse_py_input(py_raw)
        if not py_clean:
            return False, 0

        if known_syls is None:
            for w, _, sy, _ in self.exact_map.get(py_clean, ()):
                if w == cand and self._check_syls_boundaries(sy, boundaries):
                    return True, 0
        else:
            if "".join(known_syls) == py_clean and self._check_syls_boundaries(known_syls, boundaries):
                return True, 0

        cand_chars = [ch for ch in cand if not ch.isspace()]
        n_c = len(cand_chars)
        n_p = len(py_clean)
        if n_c == 0:
            return False, 0

        for ch in cand_chars:
            if not ("\u4e00" <= ch <= "\u9fff" or (ch.isascii() and ch.isalnum())):
                return False, 0

        def run_dp(allow_abbrev: bool) -> int | None:
            memo: dict[tuple[int, int], int | None] = {}

            def dp(ci: int, pi: int) -> int | None:
                state = (ci, pi)
                if state in memo:
                    return memo[state]
                if ci == n_c:
                    res = 0 if pi == n_p else None
                    memo[state] = res
                    return res
                if pi >= n_p:
                    memo[state] = None
                    return None

                ch = cand_chars[ci]
                best: int | None = None

                if ch.isascii() and ch.isalnum():
                    if py_clean[pi] == ch.lower():
                        if not (boundaries and False):
                            sub = dp(ci + 1, pi + 1)
                            if sub is not None:
                                best = sub
                    memo[state] = best
                    return best

                readings = self.get_char_readings(ch)
                for syl in readings:
                    L = len(syl)
                    if pi + L <= n_p and py_clean.startswith(syl, pi):
                        if boundaries and any(pi < b < pi + L for b in boundaries):
                            continue
                        sub = dp(ci + 1, pi + L)
                        if sub is not None and (best is None or sub < best):
                            best = sub

                if allow_abbrev:
                    tried_abbr: set[str] = set()
                    for syl in readings:
                        if not syl:
                            continue
                        cands_abbr = [syl[0]]
                        if len(syl) >= 2 and syl[:2] in ("zh", "ch", "sh"):
                            cands_abbr.append(syl[:2])
                        for ab in cands_abbr:
                            if ab in tried_abbr:
                                continue
                            tried_abbr.add(ab)
                            L = len(ab)
                            if pi + L <= n_p and py_clean.startswith(ab, pi):
                                if boundaries and any(pi < b < pi + L for b in boundaries):
                                    continue
                                sub = dp(ci + 1, pi + L)
                                if sub is not None:
                                    cand_ab = sub + 1
                                    if best is None or cand_ab < best:
                                        best = cand_ab

                memo[state] = best
                return best

            return dp(0, 0)

        full_res = run_dp(allow_abbrev=False)
        if full_res is not None:
            return True, 0

        segs = segment_pinyin(py_raw, syllable_set=self.syl_set)
        has_single_letter = any(len(t) == 6 and t.startswith("<py:") for t in segs)
        if has_single_letter or n_c == n_p:
            ab_res = run_dp(allow_abbrev=True)
            if ab_res is not None:
                return True, ab_res

        return False, 0

    def match_pinyin_to_hanzi_typo(
        self,
        cand: str,
        py_raw: str,
        max_typos: int = 2,
    ) -> tuple[bool, int, float]:
        """Typo-tolerant phonetic verifier allowing <= `max_typos` valid-syllable neighbors.

        Returns (matched, n_abbrevs, typo_cost).
        """
        cand = cand.strip()
        if not cand:
            return False, 0, 0.0
        py_clean, _, boundaries = _parse_py_input(py_raw)
        if not py_clean:
            return False, 0, 0.0

        cand_chars = [ch for ch in cand if not ch.isspace()]
        n_c = len(cand_chars)
        n_p = len(py_clean)
        if n_c == 0:
            return False, 0, 0.0

        for ch in cand_chars:
            if not ("\u4e00" <= ch <= "\u9fff" or (ch.isascii() and ch.isalnum())):
                return False, 0, 0.0

        def run_typo_dp(allow_abbrev: bool) -> tuple[int, float] | None:
            memo: dict[tuple[int, int, int], tuple[int, float] | None] = {}

            def dp(ci: int, pi: int, used_typos: int) -> tuple[int, float] | None:
                state = (ci, pi, used_typos)
                if state in memo:
                    return memo[state]
                if ci == n_c:
                    res = (0, 0.0) if pi == n_p else None
                    memo[state] = res
                    return res
                if pi >= n_p:
                    memo[state] = None
                    return None

                ch = cand_chars[ci]
                best: tuple[int, float] | None = None

                def _consider(cand_val: tuple[int, float]) -> None:
                    nonlocal best
                    if best is None:
                        best = cand_val
                    else:
                        c_score = cand_val[1] + 1.2 * cand_val[0]
                        b_score = best[1] + 1.2 * best[0]
                        if c_score < b_score:
                            best = cand_val

                if ch.isascii() and ch.isalnum():
                    if py_clean[pi] == ch.lower():
                        sub = dp(ci + 1, pi + 1, used_typos)
                        if sub is not None:
                            _consider(sub)
                    memo[state] = best
                    return best

                readings = self.get_char_readings(ch)

                # 1. Exact full syllable matches
                for syl in readings:
                    L = len(syl)
                    if pi + L <= n_p and py_clean.startswith(syl, pi):
                        if boundaries and any(pi < b < pi + L for b in boundaries):
                            continue
                        sub = dp(ci + 1, pi + L, used_typos)
                        if sub is not None:
                            _consider(sub)

                # 2. Valid-syllable typo neighbors
                if used_typos < max_typos:
                    best_nb: dict[str, float] = {}
                    for syl in readings:
                        for nb_syl, pen in self.reverse_typo_by_true.get(syl, ()):
                            prev_p = best_nb.get(nb_syl)
                            if prev_p is None or pen < prev_p:
                                best_nb[nb_syl] = pen
                    for nb_syl, pen in best_nb.items():
                        L = len(nb_syl)
                        if pi + L <= n_p and py_clean.startswith(nb_syl, pi):
                            if boundaries and any(pi < b < pi + L for b in boundaries):
                                continue
                            sub = dp(ci + 1, pi + L, used_typos + 1)
                            if sub is not None:
                                _consider((sub[0], sub[1] + pen))

                # 3. Jianpin abbreviations
                if allow_abbrev:
                    tried_abbr: set[str] = set()
                    for syl in readings:
                        if not syl:
                            continue
                        cands_abbr = [syl[0]]
                        if len(syl) >= 2 and syl[:2] in ("zh", "ch", "sh"):
                            cands_abbr.append(syl[:2])
                        for ab in cands_abbr:
                            if ab in tried_abbr:
                                continue
                            tried_abbr.add(ab)
                            L = len(ab)
                            if pi + L <= n_p and py_clean.startswith(ab, pi):
                                if boundaries and any(pi < b < pi + L for b in boundaries):
                                    continue
                                sub = dp(ci + 1, pi + L, used_typos)
                                if sub is not None:
                                    _consider((sub[0] + 1, sub[1]))

                memo[state] = best
                return best

            return dp(0, 0, 0)

        full_res = run_typo_dp(allow_abbrev=False)
        if full_res is not None:
            return True, full_res[0], full_res[1]

        segs = segment_pinyin(py_raw, syllable_set=self.syl_set)
        has_single_letter = any(len(t) == 6 and t.startswith("<py:") for t in segs)
        if has_single_letter or n_c == n_p:
            ab_res = run_typo_dp(allow_abbrev=True)
            if ab_res is not None:
                return True, ab_res[0], ab_res[1]

        return False, 0, 0.0

    def recall(
        self,
        py_raw: str,
        seg_tokens: list[str] | None = None,
        max_cands: int = 24,
    ) -> list[tuple[str, float, float, int, str]]:
        """Recall lexicon candidates: (word, boost, fuzzy_penalty, n_abbrevs, source)."""
        if not self.lexicon_loaded:
            return []

        py_clean, chunks, boundaries = _parse_py_input(py_raw)
        if not py_clean:
            return []

        if seg_tokens is None:
            seg_tokens = segment_pinyin(py_raw, syllable_set=self.syl_set)
        has_single = any(len(t) == 6 and t.startswith("<py:") for t in seg_tokens)

        recalls: dict[str, tuple[float, float, int, str]] = {}

        def add_item(word: str, boost: float, f_pen: float, n_abbr: int, src: str) -> None:
            prev = recalls.get(word)
            eff = boost - f_pen - 1.2 * n_abbr
            if prev is None or eff > (prev[0] - prev[1] - 1.2 * prev[2]):
                recalls[word] = (boost, f_pen, n_abbr, src)

        exact_hits = self.exact_map.get(py_clean, [])
        n_exact = len(exact_hits)
        for word, boost, syls, src in exact_hits:
            if boundaries and not self._check_syls_boundaries(syls, boundaries):
                continue
            eff_b = self._effective_exact_boost(word, float(boost), src, n_exact)
            add_item(word, eff_b, 0.0, 0, src)

        if 2 <= len(py_clean) <= 10 and py_clean.isalpha():
            no_vowels = not any(c in "aeiou" for c in py_clean)
            if has_single or no_vowels or len(exact_hits) < 3:
                for word, boost, syls, src in self.jianpin_map.get(py_clean, []):
                    jp = _jianpin_of_syls(word, syls)
                    if jp == py_clean:
                        add_item(word, float(boost), 0.0, len(word), src)

        fuzzy_queries: list[tuple[str, float, bool]] = []
        fuzzy_queries.append((py_clean, 2.5, True))
        f_canon = _fuzzy_canonical_str(py_clean)
        if f_canon != py_clean:
            fuzzy_queries.append((f_canon, 2.5, True))
        if len(py_clean) >= 4 and py_clean.endswith(("an", "en", "in")):
            fuzzy_queries.append((py_clean + "g", 2.4, False))
        if len(py_clean) >= 5:
            p_trim = py_clean[:-1]
            fuzzy_queries.append((p_trim, 2.6, True))
            if p_trim.endswith(("an", "en", "in")):
                fuzzy_queries.append((p_trim + "g", 2.6, False))
        if len(exact_hits) == 0 and len(py_clean) >= 6:
            offset = 0
            for tok in seg_tokens:
                if len(tok) == 6 and tok.startswith("<py:"):
                    if offset > 0:
                        cand_q = py_clean[:offset] + py_clean[offset + 1 :]
                        fuzzy_queries.append((cand_q, 2.8, True))
                    offset += 1
                elif tok.startswith("<py:") and tok.endswith(">"):
                    offset += len(tok) - 5
                else:
                    offset += len(tok)

        seen_fq = set()
        for fq, pen, check_fuzzy_map in fuzzy_queries:
            if not fq or fq in seen_fq:
                continue
            seen_fq.add(fq)
            for word, boost, syls, src in self.exact_map.get(fq, []):
                if word not in recalls:
                    add_item(word, float(boost), pen, 0, src)
            if check_fuzzy_map:
                for word, boost, syls, src in self.fuzzy_map.get(fq, []):
                    if word not in recalls:
                        add_item(word, float(boost), pen, 0, src)

        ranked = [
            (w, b, fp, na, src) for w, (b, fp, na, src) in recalls.items()
        ]
        ranked.sort(key=lambda x: (x[1] - x[2] - 1.2 * x[3]), reverse=True)
        return ranked[:max_cands]


class PinyinPredictor:
    def __init__(
        self,
        model_dir: str = DEFAULT_MODEL,
        use_hybrid: bool = True,
        lexicon_path: str | None = None,
        typo_tolerant: bool = True,
        typo_penalty_scale: float = 1.0,
    ) -> None:
        load_pinyin_dicts()
        self.syl_set, py_tokens, _ = get_pinyin_vocab()
        self.use_hybrid = use_hybrid
        self.typo_tolerant = typo_tolerant
        self.typo_penalty_scale = float(typo_penalty_scale)
        self.device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
        if self.device.type == "cuda":
            dtype = torch.bfloat16 if torch.cuda.is_bf16_supported() else torch.float16
        else:
            dtype = torch.float32
        self.tokenizer = AutoTokenizer.from_pretrained(model_dir)
        self.model = AutoModelForCausalLM.from_pretrained(
            model_dir, dtype=dtype
        ).to(self.device)
        self.model.eval()
        self.py_tok_to_id = {
            tok: self.tokenizer.convert_tokens_to_ids(tok) for tok in py_tokens
        }
        self.ctx_id = self.tokenizer.convert_tokens_to_ids(CTX_TOKEN)
        self.py_id = self.tokenizer.convert_tokens_to_ids(PY_TOKEN)
        self.out_id = self.tokenizer.convert_tokens_to_ids(OUT_TOKEN)
        self.eos_id = self.tokenizer.convert_tokens_to_ids(EOS_TOKEN)
        self.pad_id = (
            self.tokenizer.pad_token_id
            if self.tokenizer.pad_token_id is not None
            else self.eos_id
        )

        if lexicon_path is None and use_hybrid:
            cand_model_lex = os.path.join(model_dir, "pinyin_lexicon.pkl")
            if os.path.exists(cand_model_lex):
                lexicon_path = cand_model_lex
        self.lexicon = LexiconMatcher(
            lexicon_path=lexicon_path if use_hybrid else "__disabled__",
            syl_set=self.syl_set,
        )

    @torch.no_grad()
    def _score_candidates_batched(
        self, prompt_ids: list[int], candidates: list[str]
    ) -> list[float]:
        """Score sum log P(cand_token_i | prompt, cand_<i) in one batched forward pass."""
        if not candidates:
            return []
        seqs: list[list[int]] = []
        cand_lens: list[int] = []
        for c in candidates:
            c_ids = self.tokenizer.encode(c, add_special_tokens=False) + [self.eos_id]
            seqs.append(prompt_ids + c_ids)
            cand_lens.append(len(c_ids))

        max_len = max(len(s) for s in seqs)
        bs = len(seqs)
        inp = torch.full((bs, max_len), self.pad_id, dtype=torch.long, device=self.device)
        mask = torch.zeros((bs, max_len), dtype=torch.long, device=self.device)
        for i, s in enumerate(seqs):
            L = len(s)
            inp[i, :L] = torch.tensor(s, dtype=torch.long, device=self.device)
            mask[i, :L] = 1

        logits = self.model(input_ids=inp, attention_mask=mask).logits
        log_probs = F.log_softmax(logits[:, :-1, :].float(), dim=-1)

        prompt_len = len(prompt_ids)
        scores: list[float] = []
        for i, c_len in enumerate(cand_lens):
            pos_idx = torch.arange(
                prompt_len, prompt_len + c_len, device=self.device
            )
            tgt_ids = inp[i, pos_idx]
            tok_lps = log_probs[i, pos_idx - 1, tgt_ids]
            scores.append(float(tok_lps.sum().item()))
        return scores

    @torch.no_grad()
    def predict(
        self, ctx: str, py_raw: str, top_k: int = 5, max_new_tokens: int = 40
    ) -> tuple[list[str], list[str], float]:
        seg_tokens = segment_pinyin(py_raw, syllable_set=self.syl_set)
        ctx_ids = (
            self.tokenizer.encode(ctx, add_special_tokens=False) if ctx else []
        )
        py_ids = build_pinyin_token_ids(
            py_raw, self.py_tok_to_id, self.tokenizer, syllable_set=self.syl_set
        )
        ctx_budget = max(0, 200 - len(py_ids))
        if len(ctx_ids) > ctx_budget:
            ctx_ids = ctx_ids[-ctx_budget:] if ctx_budget > 0 else []

        prompt_ids = (
            [self.ctx_id] + ctx_ids + [self.py_id] + py_ids + [self.out_id]
        )
        inp = torch.tensor([prompt_ids], dtype=torch.long, device=self.device)

        t0 = time.perf_counter()

        if not self.use_hybrid:
            out = self.model.generate(
                input_ids=inp,
                max_new_tokens=max_new_tokens,
                num_beams=top_k,
                num_return_sequences=top_k,
                early_stopping=True,
                do_sample=False,
                pad_token_id=self.pad_id,
                eos_token_id=self.eos_id,
            )
            ms = (time.perf_counter() - t0) * 1000.0
            cands: list[str] = []
            seen: set[str] = set()
            for seq in out:
                toks = seq[len(prompt_ids) :].tolist()
                if self.eos_id in toks:
                    toks = toks[: toks.index(self.eos_id)]
                txt = self.tokenizer.decode(toks, skip_special_tokens=True).strip()
                if txt and txt not in seen:
                    seen.add(txt)
                    cands.append(txt)
            return cands[:top_k], seg_tokens, ms

        # Stage 1: LLM Beam Recall
        num_beams = max(8, top_k + 3)
        out = self.model.generate(
            input_ids=inp,
            max_new_tokens=max_new_tokens,
            num_beams=num_beams,
            num_return_sequences=num_beams,
            early_stopping=True,
            do_sample=False,
            pad_token_id=self.pad_id,
            eos_token_id=self.eos_id,
        )
        beam_cands: list[str] = []
        seen_beam: set[str] = set()
        for seq in out:
            toks = seq[len(prompt_ids) :].tolist()
            if self.eos_id in toks:
                toks = toks[: toks.index(self.eos_id)]
            txt = self.tokenizer.decode(toks, skip_special_tokens=True).strip()
            if txt and txt not in seen_beam:
                seen_beam.add(txt)
                beam_cands.append(txt)

        # Stage 2: Lexicon Recall (exact + jianpin + fuzzy)
        lex_recalls = self.lexicon.recall(py_raw, seg_tokens=seg_tokens, max_cands=20)
        lex_map: dict[str, tuple[float, float, int]] = {
            w: (b, fp, na) for w, b, fp, na, _ in lex_recalls
        }
        py_clean, _, _ = _parse_py_input(py_raw)

        # Stage 3: Phonetic Consistency Filter
        # Map cand -> (boost, fuzzy_penalty, abbrev_penalty, typo_cost)
        pool_meta: dict[str, tuple[float, float, float, float]] = {}
        for c in beam_cands:
            ok, n_abbr = self.lexicon.match_pinyin_to_hanzi(c, py_raw)
            if ok:
                exact_b, _ = self.lexicon.lookup_exact_boost(c, py_clean)
                lex_b, lex_fp, _ = lex_map.get(c, (exact_b, 0.0, n_abbr))
                boost = max(exact_b, lex_b if lex_fp == 0.0 else 0.0)
                pool_meta[c] = (boost, 0.0, 1.2 * n_abbr, 0.0)
            elif self.typo_tolerant:
                tok_ok, tok_abbr, tok_cost = self.lexicon.match_pinyin_to_hanzi_typo(
                    c, py_raw, max_typos=2
                )
                if tok_ok:
                    pool_meta[c] = (
                        0.0,
                        0.0,
                        1.2 * tok_abbr,
                        tok_cost * self.typo_penalty_scale,
                    )
                elif c in lex_map:
                    lex_b, lex_fp, lex_na = lex_map[c]
                    pool_meta[c] = (lex_b, lex_fp, 1.2 * lex_na, 0.0)
            elif c in lex_map:
                lex_b, lex_fp, lex_na = lex_map[c]
                pool_meta[c] = (lex_b, lex_fp, 1.2 * lex_na, 0.0)

        for w, boost, fp, na, _ in lex_recalls:
            if w not in pool_meta:
                pool_meta[w] = (boost, fp, 1.2 * na, 0.0)

        if not pool_meta:
            ms = (time.perf_counter() - t0) * 1000.0
            return beam_cands[:top_k], seg_tokens, ms

        cand_list = list(pool_meta.keys())
        if len(cand_list) > 24:
            beam_keep = [c for c in beam_cands if c in pool_meta]
            lex_extra = [c for c in cand_list if c not in set(beam_keep)]
            lex_extra.sort(
                key=lambda w: pool_meta[w][0] - pool_meta[w][1] - pool_meta[w][2] - pool_meta[w][3],
                reverse=True,
            )
            cand_list = (beam_keep + lex_extra)[:24]

        # Stage 4: Single Batched GPU/CPU Forward Rerank
        if len(cand_list) == 1:
            ms = (time.perf_counter() - t0) * 1000.0
            return cand_list, seg_tokens, ms

        lm_scores = self._score_candidates_batched(prompt_ids, cand_list)
        scored: list[tuple[float, str]] = []
        for c, lm_lp in zip(cand_list, lm_scores):
            boost, fp, ap, tc = pool_meta[c]
            total_s = lm_lp + boost - fp - ap - tc
            scored.append((total_s, c))
        scored.sort(key=lambda x: x[0], reverse=True)

        ms = (time.perf_counter() - t0) * 1000.0
        return [c for _, c in scored[:top_k]], seg_tokens, ms


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--model_dir", type=str, default=DEFAULT_MODEL)
    parser.add_argument("--ctx", type=str, default=None)
    parser.add_argument("--py", type=str, default=None)
    parser.add_argument("--top_k", type=int, default=5)
    parser.add_argument("--no_hybrid", action="store_true")
    parser.add_argument("--no_typo_tolerant", action="store_true")
    parser.add_argument("--typo_penalty", type=float, default=1.0)
    parser.add_argument("--lexicon_path", type=str, default=None)
    args = parser.parse_args()

    predictor = PinyinPredictor(
        args.model_dir,
        use_hybrid=not args.no_hybrid,
        lexicon_path=args.lexicon_path,
        typo_tolerant=not args.no_typo_tolerant,
        typo_penalty_scale=args.typo_penalty,
    )

    if args.py is not None:
        cands, segs, ms = predictor.predict(args.ctx or "", args.py, top_k=args.top_k)
        print(f"Segmented: {' '.join(segs)}")
        print(f"Latency:   {ms:.1f} ms")
        for i, c in enumerate(cands, 1):
            print(f"  {i}. {c}")
        return

    print("Interactive Pinyin Predictor (Ctrl+D / empty py to quit)")
    while True:
        try:
            ctx = input("\nContext (optional): ").strip()
            py_raw = input("Pinyin: ").strip()
        except EOFError:
            break
        if not py_raw:
            break
        cands, segs, ms = predictor.predict(ctx, py_raw, top_k=args.top_k)
        print(f"Tokens ({ms:.1f} ms): {' '.join(segs)}")
        for i, c in enumerate(cands, 1):
            print(f"  {i}. {c}")


if __name__ == "__main__":
    main()
