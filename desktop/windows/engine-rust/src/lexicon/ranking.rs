use super::*;

#[derive(Default)]
struct Ranked(HashMap<String, CandidateItem>);

impl Ranked {
    fn add(
        &mut self,
        id: String,
        text: &str,
        source: &str,
        score: f64,
        consumed: usize,
        hint: &str,
    ) {
        if self.0.get(text).is_none_or(|old| score > old.score) {
            self.0.insert(
                text.to_owned(),
                CandidateItem {
                    id: format!("{id}_{text}"),
                    text: text.to_owned(),
                    source: source.to_owned(),
                    score,
                    consumed_syllables: consumed as i32,
                    comment: hint.to_owned(),
                    ..Default::default()
                },
            );
        }
    }

    fn finish(self, cap: usize, bonus: impl Fn(&str) -> Option<f64>) -> Vec<CandidateItem> {
        let mut result: Vec<_> = self
            .0
            .into_values()
            .filter_map(|mut c| {
                c.score += bonus(&c.text)?;
                Some(c)
            })
            .collect();
        result.sort_by(|a, b| {
            b.score
                .total_cmp(&a.score)
                .then_with(|| a.text.cmp(&b.text))
        });
        result.truncate(cap);
        result
    }
}

fn source_for(word: &str, source: &str, count: usize) -> &'static str {
    if source == "moegirl" && count <= 2 && word.chars().count() >= 3 {
        "lexicon_acg"
    } else {
        "sqlite_lexicon"
    }
}

impl Lexicon {
    pub fn translate(
        &self,
        exp: &ExpandedInput,
        raw_input: &str,
        typo: bool,
        schemas: &Schemas,
    ) -> Vec<CandidateItem> {
        let key = if exp.clean_pinyin.is_empty() {
            clean(&exp.expanded_pinyin)
        } else {
            exp.clean_pinyin.to_ascii_lowercase()
        };
        if !lower_alpha(&key) {
            return Vec::new();
        }
        let fallback;
        let syllables = if exp.syllables.is_empty() {
            fallback = split(&exp.expanded_pinyin, '\'')
                .map(str::to_owned)
                .collect::<Vec<_>>();
            &fallback
        } else {
            &exp.syllables
        };
        let n = syllables.len();
        let schema = exp.schema_id;
        let sp = exp.is_shuangpin;
        let aux = exp
            .aux_filter
            .as_deref()
            .unwrap_or("")
            .trim_matches(ascii_whitespace)
            .to_ascii_lowercase();
        let mut ranked = Ranked::default();

        if exp.aux_filter.is_none() && matches!(schema, "microsoft" | "ziranma" | "sogou") {
            if let Some(phrases) = self.phrases.get(&clean(raw_input)) {
                for (i, phrase) in phrases.iter().enumerate() {
                    ranked.add(
                        format!("cp_{i}"),
                        phrase,
                        "custom_phrase",
                        202.0 - i as f64 * 4.0,
                        n,
                        "",
                    );
                }
            }
        }

        if n == 1 {
            let (chars, initial) = self.char_list(&key, sp, schemas);
            for (i, c) in chars
                .iter()
                .filter(|c| self.matches_aux(&c.text, &aux, schema))
                .take(120)
                .enumerate()
            {
                let (id, score) = if aux.is_empty() {
                    (if initial { "sc_init" } else { "sc" }, 192.0)
                } else {
                    ("sc_aux", 245.0)
                };
                ranked.add(
                    format!("{id}_{i}"),
                    &c.text,
                    "single_chars",
                    score - i as f64 * 0.5,
                    1,
                    self.primary_aux_hint(&c.text, schema),
                );
            }
            if !aux.is_empty() {
                return ranked.finish(120, |_| Some(0.0));
            }
        }

        if self.db.has_base() || self.db.has_extended() {
            let exact = if n >= 2 {
                if !sp && raw_input.contains('\'') {
                    self.exact(&key, 12, |syl| {
                        split(syl, ' ').count() >= 2 && check_boundaries(syl, &exp.expanded_pinyin)
                    })
                } else {
                    self.span(syllables, sp, 12)
                }
            } else {
                let mut words: Vec<_> = self
                    .db
                    .ext_exact(&key)
                    .into_iter()
                    .filter(|row| {
                        (!sp || split(&row.syllables, ' ').count() == n)
                            && check_boundaries(&row.syllables, &exp.expanded_pinyin)
                    })
                    .map(|row| SpanWord {
                        quality: self.quality(&row),
                        word: row.word,
                        source: row.source,
                    })
                    .collect();
                words.sort_by(|a, b| b.quality.total_cmp(&a.quality));
                words
            };
            let exact_count = exact.len();
            for (i, w) in exact.into_iter().enumerate() {
                ranked.add(
                    format!("lex_ex_{i}"),
                    &w.word,
                    source_for(&w.word, &w.source, exact_count),
                    132.0 + w.quality * 9.0 - i as f64 * 0.2,
                    n,
                    "",
                );
            }
            if n >= 2 {
                for (i, (word, _)) in self
                    .compose(syllables, sp, typo, &aux, schema, schemas)
                    .into_iter()
                    .enumerate()
                {
                    if !ranked.0.contains_key(&word) {
                        ranked.add(
                            format!("dag_{i}"),
                            &word,
                            "sentence_dag",
                            146.0 - i as f64 * 3.0,
                            n,
                            "",
                        );
                    }
                }
                let mut rank = 0;
                for k in (2..=(n - 1).min(4)).rev() {
                    let slice = &syllables[..k];
                    let mut words = self.span(slice, sp, if aux.is_empty() { 4 } else { 8 });
                    if words.is_empty() && k >= 3 && typo && aux.is_empty() {
                        words = self.fuzzy_span(slice, sp, 2, schemas);
                    }
                    for (i, w) in words.into_iter().enumerate() {
                        if !ranked.0.contains_key(&w.word) {
                            ranked.add(
                                format!("sub_{k}_{i}"),
                                &w.word,
                                "sqlite_lexicon",
                                92.0 - rank as f64 * 2.0,
                                k,
                                "",
                            );
                            rank += 1;
                        }
                    }
                }
            }
            if aux.is_empty()
                && (2..=10).contains(&key.len())
                && !key.contains(['i', 'u', 'v'])
                && !(sp && n == 1)
            {
                let base = if exact_count == 0 && n >= 2 && !sp {
                    96.0
                } else {
                    74.0
                };
                for (i, row) in self.db.ext_jianpin(&key).into_iter().enumerate() {
                    ranked.add(
                        format!("lex_jp_{i}"),
                        &row.word,
                        source_for(&row.word, &row.source, 0),
                        base + row.weight * 3.5 - i as f64 * 0.1,
                        n,
                        "",
                    );
                }
            }
            if aux.is_empty() && typo && key.len() >= 2 && ranked.0.len() < 8 {
                for (i, row) in self.db.ext_fuzzy(&fuzzy(&key)).into_iter().enumerate() {
                    if !ranked.0.contains_key(&row.word)
                        && (!sp || split(&row.syllables, ' ').count() == n)
                    {
                        ranked.add(
                            format!("lex_fz_{i}"),
                            &row.word,
                            "lexicon_fuzzy",
                            65.0 + row.weight * 3.0 - i as f64 * 0.1,
                            n,
                            "",
                        );
                    }
                }
            }
            if aux.is_empty() && ranked.0.is_empty() {
                let upper = prefix_end(&key);
                for (i, row) in self.db.ext_prefix(&key, &upper).into_iter().enumerate() {
                    ranked.add(
                        format!("lex_pf_{i}"),
                        &row.word,
                        "sqlite_lexicon",
                        55.0 + row.weight * 2.0 - i as f64 * 0.1,
                        n,
                        "",
                    );
                }
                if ranked.0.is_empty() {
                    for (i, row) in self.db.base_prefix(&key, &upper).into_iter().enumerate() {
                        ranked.add(
                            format!("base_pf_{i}"),
                            &row.word,
                            "sqlite_lexicon",
                            55.0 + row.weight.max(1.0).log10() * 2.0 - i as f64 * 0.1,
                            n,
                            "",
                        );
                    }
                }
            }
        }

        if n >= 2 {
            let (chars, _) = self.char_list(&syllables[0], sp, schemas);
            for (i, c) in chars
                .iter()
                .filter(|c| self.matches_aux(&c.text, &aux, schema))
                .take(12)
                .enumerate()
            {
                if !ranked.0.contains_key(&c.text) {
                    ranked.add(
                        format!("sc_head_{i}"),
                        &c.text,
                        "single_chars",
                        48.0 - i as f64 * 0.5,
                        1,
                        self.primary_aux_hint(&c.text, schema),
                    );
                }
            }
        }
        ranked.finish(if n == 1 { 120 } else { 36 }, |text| {
            if n >= 2 && !aux.is_empty() {
                let bonus = self.multi_aux(text, &aux, schema);
                (bonus > 0.0).then_some(bonus)
            } else {
                Some(0.0)
            }
        })
    }
}
