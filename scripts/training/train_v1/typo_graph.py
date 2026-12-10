"""Valid-syllable QWERTY typo perturbation graph for Phase 4 training & 05_infer.py.

Strictly restricts all perturbed/accepted typos to the 420 valid 2+ letter
Mandarin syllables from pinyin_utils.get_pinyin_vocab(), preventing garbage
syllables (e.g. 'dongxo') while covering realistic keyboard mispresses:
  Tier 1 (qwerty_sub, w=0.65, penalty=1.35): 1-char QWERTY neighbor sub (d<=1.25)
  Tier 2 (valid_edit, w=0.25, penalty=1.65): valid swap / del / ins (g,h,nbr)
  Tier 3 (vowel_slip, w=0.10, penalty=1.80): colloquial -e <-> -a tail slip (le<->la)
"""

from __future__ import annotations

import math
import random
from collections import defaultdict
from typing import Any

from pinyin_utils import build_pinyin_token_ids, get_pinyin_vocab, segment_pinyin

TIER_WEIGHTS: dict[str, float] = {
    "qwerty_sub": 0.65,
    "valid_edit": 0.25,
    "vowel_slip": 0.10,
}

TIER_PENALTIES: dict[str, float] = {
    "qwerty_sub": 1.35,
    "valid_edit": 1.65,
    "vowel_slip": 1.80,
}

_QWERTY_ROWS = [
    ("qwertyuiop", 0.0),
    ("asdfghjkl", 0.25),
    ("zxcvbnm", 0.75),
]

QWERTY_POS: dict[str, tuple[float, float]] = {
    ch: (col + offset, float(row))
    for row, (chars, offset) in enumerate(_QWERTY_ROWS)
    for col, ch in enumerate(chars)
}


def key_distance(a: str, b: str) -> float:
    pa = QWERTY_POS.get(a)
    pb = QWERTY_POS.get(b)
    if pa is None or pb is None:
        return 99.0
    return math.hypot(pa[0] - pb[0], pa[1] - pb[1])


QWERTY_NBRS: dict[str, list[tuple[str, float]]] = {
    a: [
        (b, key_distance(a, b))
        for b in QWERTY_POS
        if b != a and key_distance(a, b) <= 1.25
    ]
    for a in QWERTY_POS
}

# Exact pairs covered by Tier 3 (excluding compound finals like ie/ia/ue/ua)
_VOWEL_SLIP_PAIRS: tuple[tuple[str, str], ...] = (
    ("le", "la"),
    ("de", "da"),
    ("me", "ma"),
    ("ne", "na"),
    ("ge", "ga"),
    ("he", "ha"),
    ("te", "ta"),
    ("ze", "za"),
    ("ce", "ca"),
    ("se", "sa"),
    ("she", "sha"),
    ("zhe", "zha"),
    ("che", "cha"),
)


def build_valid_typo_graph(
    syl_set: set[str] | None = None,
) -> tuple[
    dict[str, list[tuple[str, str, float, float]]],
    dict[tuple[str, str], float],
    dict[str, list[tuple[str, float]]],
]:
    """Build valid-syllable typo graph.

    Returns:
      forward_map: true_syl -> [(typo_syl, tier, intra_weight, infer_penalty), ...]
      reverse_cost_map: (input_typo_syl, true_syl) -> min_infer_penalty
      reverse_by_true: true_syl -> [(input_typo_syl, min_infer_penalty), ...]
    """
    if syl_set is None:
        syl_set, _, _ = get_pinyin_vocab()

    vowel_map: dict[str, str] = {}
    for e_syl, a_syl in _VOWEL_SLIP_PAIRS:
        if e_syl in syl_set and a_syl in syl_set:
            vowel_map[e_syl] = a_syl
            vowel_map[a_syl] = e_syl

    forward_map: dict[str, list[tuple[str, str, float, float]]] = {}
    reverse_cost_map: dict[tuple[str, str], float] = {}
    reverse_by_true_dict: dict[str, dict[str, float]] = defaultdict(dict)

    for syl in sorted(syl_set):
        # Track best (lowest penalty) tier per target typo_syl
        best_for_nb: dict[str, tuple[str, float, float]] = {}

        def register(nb: str, tier: str, intra_w: float) -> None:
            if nb == syl or nb not in syl_set:
                return
            pen = TIER_PENALTIES[tier]
            prev = best_for_nb.get(nb)
            if prev is None or pen < prev[2]:
                best_for_nb[nb] = (tier, intra_w, pen)

        # Tier 1: QWERTY adjacent-key 1-char substitution
        for i, ch in enumerate(syl):
            for nb_ch, dist in QWERTY_NBRS.get(ch, ()):
                cand = syl[:i] + nb_ch + syl[i + 1 :]
                if cand in syl_set:
                    register(cand, "qwerty_sub", 1.0 / max(0.25, dist * dist))

        # Tier 2a: 1-char adjacent transposition inside syllable
        for i in range(len(syl) - 1):
            if syl[i] != syl[i + 1]:
                cand = syl[:i] + syl[i + 1] + syl[i] + syl[i + 2 :]
                register(cand, "valid_edit", 1.0)

        # Tier 2b: 1-char deletion (len >= 3)
        if len(syl) >= 3:
            for i in range(len(syl)):
                cand = syl[:i] + syl[i + 1 :]
                register(cand, "valid_edit", 1.0)

        # Tier 2c: 1-char neighbor or g/h insertion
        for i in range(len(syl) + 1):
            ins_chars: set[str] = {"g", "h"}
            if i > 0:
                ins_chars.update(c for c, _ in QWERTY_NBRS.get(syl[i - 1], ()))
            if i < len(syl):
                ins_chars.update(c for c, _ in QWERTY_NBRS.get(syl[i], ()))
            for ch in ins_chars:
                cand = syl[:i] + ch + syl[i:]
                register(cand, "valid_edit", 1.0)

        # Tier 3: Colloquial -e <-> -a tail vowel slip
        if syl in vowel_map:
            register(vowel_map[syl], "vowel_slip", 1.0)

        entries: list[tuple[str, str, float, float]] = []
        for nb, (tier, iw, pen) in sorted(best_for_nb.items()):
            entries.append((nb, tier, iw, pen))
            key = (nb, syl)
            prev_cost = reverse_cost_map.get(key)
            if prev_cost is None or pen < prev_cost:
                reverse_cost_map[key] = pen
            prev_rev = reverse_by_true_dict[syl].get(nb)
            if prev_rev is None or pen < prev_rev:
                reverse_by_true_dict[syl][nb] = pen
        forward_map[syl] = entries

    reverse_by_true: dict[str, list[tuple[str, float]]] = {
        syl: sorted(nb_map.items(), key=lambda kv: (kv[1], kv[0]))
        for syl, nb_map in reverse_by_true_dict.items()
    }
    return forward_map, reverse_cost_map, reverse_by_true


def sample_typo_neighbor(
    syl: str,
    forward_map: dict[str, list[tuple[str, str, float, float]]],
    rng: random.Random,
) -> tuple[str, str] | None:
    """Sample a valid-syllable neighbor according to Tier 1/2/3 and intra-tier weights."""
    entries = forward_map.get(syl)
    if not entries:
        return None

    by_tier: dict[str, list[tuple[str, float]]] = defaultdict(list)
    for nb, tier, intra_w, _ in entries:
        by_tier[tier].append((nb, intra_w))

    avail_tiers = list(by_tier.keys())
    tier_weights = [TIER_WEIGHTS[t] for t in avail_tiers]
    chosen_tier = rng.choices(avail_tiers, weights=tier_weights, k=1)[0]

    tier_cands = by_tier[chosen_tier]
    nbs = [c[0] for c in tier_cands]
    ws = [c[1] for c in tier_cands]
    chosen_nb = rng.choices(nbs, weights=ws, k=1)[0]
    return chosen_nb, chosen_tier


def _reconstruct_raw_from_tokens(
    tok_strs: list[str],
) -> str:
    """Reconstruct raw input string from token strings, preserving non-py separators cleanly."""
    parts: list[str] = []
    for tok in tok_strs:
        if tok.startswith("<py:") and tok.endswith(">"):
            parts.append(tok[4:-1])
        else:
            parts.append(tok)
    return "".join(parts)


def perturb_token_sequence(
    seq: list[int],
    out_start: int,
    py_id: int,
    out_id: int,
    id_to_py_syl: dict[int, str],
    id_to_any_py_tok: dict[int, str],
    py_tok_to_id: dict[str, int],
    syl_set: set[str],
    tokenizer: Any,
    forward_map: dict[str, list[tuple[str, str, float, float]]],
    rng: random.Random,
    p_syl: float = 0.03,
    max_typos: int = 2,
    max_len: int = 256,
) -> tuple[list[int], int, int]:
    """Apply syllable-level 3% valid-syllable perturbations to a training sequence.

    Only 2+ letter <py:syl> tokens (in `id_to_py_syl`) are eligible. Single-letter
    jianpin tokens (<py:a>..<py:z>) and raw ASCII/digits are never perturbed.
    Re-tokenizes perturbed pinyin through `segment_pinyin` + `build_pinyin_token_ids`
    for strict train-inference tokenization parity.
    """
    try:
        py_pos = seq.index(py_id)
    except ValueError:
        return seq, out_start, 0

    if out_start <= py_pos + 1 or out_start - 1 >= len(seq) or seq[out_start - 1] != out_id:
        return seq, out_start, 0

    ctx_part = seq[: py_pos + 1]
    py_slice = seq[py_pos + 1 : out_start - 1]
    out_part = seq[out_start - 1 :]

    # Strictly 2+ letter pinyin syllable positions
    valid_positions = [
        idx
        for idx, tid in enumerate(py_slice)
        if tid in id_to_py_syl and forward_map.get(id_to_py_syl[tid])
    ]
    ctx_tok_len = max(0, py_pos - 1)

    if len(valid_positions) == 0 or (len(valid_positions) == 1 and ctx_tok_len < 2):
        return seq, out_start, 0

    cap = 1 if (len(valid_positions) <= 2 and ctx_tok_len < 2) else max_typos
    flipped = [pos for pos in valid_positions if rng.random() < p_syl]
    if not flipped:
        return seq, out_start, 0
    if len(flipped) > cap:
        flipped = rng.sample(flipped, cap)

    # Decode original py_slice into token strings
    tok_strs: list[str] = []
    for tid in py_slice:
        if tid in id_to_any_py_tok:
            tok_strs.append(id_to_any_py_tok[tid])
        else:
            tok_strs.append(tokenizer.decode([tid], skip_special_tokens=False))

    n_applied = 0
    for pos in flipped:
        orig_syl = id_to_py_syl[py_slice[pos]]
        sampled = sample_typo_neighbor(orig_syl, forward_map, rng)
        if sampled is not None:
            nb_syl, _ = sampled
            tok_strs[pos] = f"<py:{nb_syl}>"
            n_applied += 1

    if n_applied == 0:
        return seq, out_start, 0

    raw_py = _reconstruct_raw_from_tokens(tok_strs)
    new_py_ids = build_pinyin_token_ids(
        raw_py, py_tok_to_id, tokenizer, syllable_set=syl_set
    )
    new_seq = ctx_part + new_py_ids + out_part
    if len(new_seq) > max_len:
        return seq, out_start, 0
    new_out_start = len(ctx_part) + len(new_py_ids) + 1
    return new_seq, new_out_start, n_applied


if __name__ == "__main__":
    from pinyin_utils import load_pinyin_dicts

    load_pinyin_dicts()
    syl_set, py_tokens, _ = get_pinyin_vocab()
    fwd, rev_cost, rev_true = build_valid_typo_graph(syl_set)

    covered = sum(1 for s in syl_set if fwd.get(s))
    print(f"Syllables covered: {covered}/{len(syl_set)} | reverse pairs: {len(rev_cost)}")

    # 1. Verify key target typo pairs exist
    assert ("ding", "dong") in rev_cost
    assert ("la", "le") in rev_cost
    assert ("na", "an") in rev_cost
    assert ("shui", "shuo") in rev_cost
    assert ("zong", "zhong") in rev_cost
    assert ("jin", "jing") in rev_cost
    assert all(
        nb in syl_set and orig in syl_set for nb, orig in rev_cost.keys()
    ), "Illegal syllable found in reverse_cost_map!"

    # 2. Verify 10,000 random samples NEVER produce an illegal syllable
    rng = random.Random(2026)
    syl_list = sorted(s for s in syl_set if fwd.get(s))
    tier_counts: dict[str, int] = defaultdict(int)
    for _ in range(10000):
        s = rng.choice(syl_list)
        res = sample_typo_neighbor(s, fwd, rng)
        assert res is not None
        nb, tier = res
        assert nb in syl_set, f"Illegal typo {nb} from {s}"
        assert nb != s
        tier_counts[tier] += 1
    print("10k sampling tier distribution:", dict(tier_counts))

    # 3. Verify token-level perturbation logic with a lightweight mock tokenizer
    class _MockTok:
        def encode(self, txt, add_special_tokens=False):
            return [90000 + ord(c) for c in txt]

        def decode(self, ids, skip_special_tokens=False):
            return "".join(chr(i - 90000) for i in ids)

    mock_tok = _MockTok()
    py_tok_to_id = {tok: 151672 + i for i, tok in enumerate(py_tokens)}
    id_to_any_py = {tid: tok for tok, tid in py_tok_to_id.items()}
    id_to_2plus = {
        tid: tok[4:-1]
        for tok, tid in py_tok_to_id.items()
        if len(tok) > 6  # exclude <py:a>..<py:z>
    }
    CTX_ID, PY_ID, OUT_ID, EOS_ID = 151669, 151670, 151671, 151643

    # 3a. Single-letter jianpin 'nmsl' has 0 eligible tokens and is NEVER perturbed
    nmsl_ids = [py_tok_to_id[f"<py:{c}>"] for c in "nmsl"]
    seq_nmsl = [CTX_ID, PY_ID] + nmsl_ids + [OUT_ID, 90001, EOS_ID]
    for _ in range(200):
        out_seq, out_s, nt = perturb_token_sequence(
            seq_nmsl,
            2 + len(nmsl_ids) + 1,
            PY_ID,
            OUT_ID,
            id_to_2plus,
            id_to_any_py,
            py_tok_to_id,
            syl_set,
            mock_tok,
            fwd,
            rng,
            p_syl=1.0,
        )
        assert nt == 0 and out_seq == seq_nmsl

    # 3b. 'sm' + 'dong' + 'xi' with dong -> ding yields exact tokens ['<py:s>','<py:m>','<py:ding>','<py:xi>']
    sm_dong_xi_toks = ["<py:s>", "<py:m>", "<py:dong>", "<py:xi>"]
    sm_ids = [py_tok_to_id[t] for t in sm_dong_xi_toks]
    # Check deterministic re-segmentation when dong -> ding
    raw = _reconstruct_raw_from_tokens(["<py:s>", "<py:m>", "<py:ding>", "<py:xi>"])
    assert raw == "smdingxi"
    assert segment_pinyin(raw, syl_set) == ["<py:s>", "<py:m>", "<py:ding>", "<py:xi>"]

    # 3c. Verify p_syl=0.03 statistical rate over 5000 6-syllable sequences
    six_syl_ids = [py_tok_to_id[f"<py:{s}>"] for s in ("jin", "tian", "tian", "qi", "zhen", "hao")]
    seq_6 = [CTX_ID, 90001, 90002, PY_ID] + six_syl_ids + [OUT_ID, 90003, EOS_ID]
    tot_typos = 0
    perturbed_seqs = 0
    for _ in range(5000):
        ns, nos, nt = perturb_token_sequence(
            seq_6, 4 + 6 + 1, PY_ID, OUT_ID, id_to_2plus, id_to_any_py,
            py_tok_to_id, syl_set, mock_tok, fwd, rng, p_syl=0.03, max_typos=2
        )
        assert nt <= 2
        if nt > 0:
            perturbed_seqs += 1
            tot_typos += nt
            assert ns[nos - 1] == OUT_ID
            assert ns[-1] == EOS_ID
    print(f"5000 x 6-syl seqs @ p=0.03 -> perturbed_seqs={perturbed_seqs} ({100*perturbed_seqs/5000:.2f}%), avg_syl_rate={100*tot_typos/(5000*6):.2f}%")
    print("ALL TYPO_GRAPH SELF-TESTS PASSED!")
