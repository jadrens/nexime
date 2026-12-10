use super::{Lexicon, Schemas};
use std::collections::HashMap;

impl Lexicon {
    pub(super) fn compose(
        &self,
        syllables: &[String],
        sp: bool,
        typo: bool,
        aux: &str,
        schema: &str,
        schemas: &Schemas,
    ) -> Vec<(String, f64)> {
        const K: usize = 4;
        const STEP: f64 = 2.8;
        let n = syllables.len();
        let mut beams = vec![Vec::new(); n + 1];
        beams[0].push((String::new(), 0.0));
        for end in 1..=n {
            let mut next: HashMap<String, f64> = HashMap::new();
            for len in 1..=end.min(6) {
                let start = end - len;
                if beams[start].is_empty() {
                    continue;
                }
                let slice = &syllables[start..end];
                let mut add = |word: &str, edge: f64| {
                    for (prefix, score) in &beams[start] {
                        let score = score + edge;
                        next.entry(format!("{prefix}{word}"))
                            .and_modify(|old| *old = old.max(score))
                            .or_insert(score);
                    }
                };
                if len == 1 {
                    let (entries, _) = self.char_list(&slice[0], sp, schemas);
                    let (matched, fallback): (Vec<_>, Vec<_>) = entries.iter().partition(|c| {
                        !aux.is_empty()
                            && (self.matches_aux(&c.text, aux, schema)
                                || aux
                                    .get(..1)
                                    .is_some_and(|a| self.matches_aux(&c.text, a, schema)))
                    });
                    let entries = matched
                        .into_iter()
                        .map(|c| (c, c.weight * 100.0))
                        .chain(fallback.into_iter().map(|c| (c, c.weight)));
                    for (i, (c, weight)) in entries.take(K).enumerate() {
                        let bonus = if !aux.is_empty() && self.matches_aux(&c.text, aux, schema) {
                            2.2
                        } else {
                            0.0
                        };
                        add(
                            &c.text,
                            1.15 + weight.max(0.5).log10().min(4.8) * 0.45 - STEP - i as f64 * 0.04
                                + bonus,
                        );
                    }
                } else {
                    let mut words = self.span(slice, sp, 12);
                    if words.is_empty()
                        && end == n
                        && len <= 3
                        && Self::incomplete(&slice[len - 1], sp, schemas)
                    {
                        words = self.trailing_span(slice, K);
                    }
                    if words.is_empty() && typo && aux.is_empty() {
                        words = self.fuzzy_span(slice, sp, 6, schemas);
                    }
                    let matches =
                        |word: &str| !aux.is_empty() && self.multi_aux(word, aux, schema) > 0.0;
                    if !aux.is_empty() {
                        let rank = |w: &super::SpanWord| {
                            w.quality + if matches(&w.word) { 2.5 } else { 0.0 }
                        };
                        words.sort_by(|a, b| rank(b).total_cmp(&rank(a)));
                    }
                    for (i, w) in words.into_iter().take(K).enumerate() {
                        let bonus = if matches(&w.word) { 2.4 } else { 0.0 };
                        add(
                            &w.word,
                            len as f64 * w.quality + bonus - STEP - i as f64 * 0.03,
                        );
                    }
                }
            }
            beams[end] = next.into_iter().collect();
            beams[end].sort_by(|a, b| b.1.total_cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
            beams[end].truncate(K);
        }
        beams.pop().unwrap_or_default()
    }
}
