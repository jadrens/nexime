use std::collections::{HashMap, HashSet};

use super::{mismatch_count, rich, Lexicon, RecallItem, Row, FUZZY};
use crate::pinyin::fuzzy_canonical_str;

const BEAM: usize = 6;
const STEP: f64 = 1.8;

#[derive(Default)]
struct Node {
    text: String,
    score: f64,
    fuzzy: f64,
    multi: usize,
}

struct Edge {
    word: String,
    score: f64,
    fuzzy: f64,
}

fn quality(row: &Row) -> f64 {
    let b = row.boost;
    match row.src.as_str() {
        "rime_ice" => 1.6 + ((b - 0.85) / 0.75).max(0.0) * 1.4,
        "zhwiki" if b >= 1.99 => 2.7,
        "zhwiki" => 1.3 + ((b - 1.50) / 0.50).max(0.0) * 1.1,
        "thuocl" => 1.4 + ((b - 2.00) / 0.25).max(0.0) * 1.1,
        "moegirl" if b >= 2.70 => 2.8,
        "moegirl" => 1.3 + ((b - 2.25) / 0.45).max(0.0) * 0.9,
        _ => 1.8,
    }
}

fn span_edge(row: Row, len: usize, bonus: f64, fuzzy: f64) -> Edge {
    let proper = len.saturating_sub(2) as f64 * 1.4
        + if len >= 3 && rich(&row.src) {
            bonus
        } else {
            0.0
        };
    Edge {
        score: len as f64 * quality(&row) + proper - STEP - fuzzy,
        word: row.word,
        fuzzy,
    }
}

fn fuzzy_edges(
    rows: Vec<Row>,
    span: &[&str],
    seen: &mut HashSet<String>,
    allow_ln: bool,
    penalty: f64,
) -> Vec<Edge> {
    rows.into_iter()
        .filter_map(|row| {
            if seen.contains(&row.word) {
                return None;
            }
            let count = mismatch_count(&row.syllables, span, allow_ln)?;
            if !(1..=2).contains(&count) {
                return None;
            }
            seen.insert(row.word.clone());
            Some(span_edge(row, span.len(), 0.8, penalty * count as f64))
        })
        .collect()
}

impl Lexicon {
    fn span_edges(&self, span: &[&str]) -> Vec<Edge> {
        let len = span.len();
        let mut seen = HashSet::new();
        if len == 1 {
            let syl = span[0];
            return self
                .query(self.exact, syl, None)
                .into_iter()
                .filter(|row| row.syllables == span)
                .map(|row| row.word)
                .chain(self.single.get(syl).into_iter().flatten().cloned())
                .chain(common(syl).iter().map(|c| (*c).to_owned()))
                .filter(|w| !w.is_empty() && seen.insert(w.clone()))
                .take(3)
                .enumerate()
                .map(|(idx, word)| Edge {
                    word,
                    score: 0.45 - 0.12 * idx as f64 - STEP,
                    fuzzy: 0.0,
                })
                .collect();
        }
        let py = span.concat();
        let exact: Vec<_> = self
            .query(self.exact, &py, None)
            .into_iter()
            .filter(|r| {
                if r.syllables.is_empty() {
                    r.word.chars().count() == len
                } else {
                    r.syllables == span
                }
            })
            .collect();
        let bonus = if exact.len() <= 3 { 1.0 } else { 0.0 };
        let mut edges: Vec<_> = exact
            .into_iter()
            .filter(|r| seen.insert(r.word.clone()))
            .map(|r| span_edge(r, len, bonus, 0.0))
            .collect();
        if self.full && (edges.is_empty() || (len >= 3 && edges.len() < 2)) {
            edges.extend(fuzzy_edges(
                self.query(Some(FUZZY), &fuzzy_canonical_str(&py), None),
                span,
                &mut seen,
                false,
                1.8,
            ));
        }
        if edges.is_empty() && len <= 4 {
            for (idx, &syl) in span.iter().enumerate() {
                let mut alt = syl.to_owned();
                let replacement = match alt.as_bytes().first() {
                    Some(b'l') => "n",
                    Some(b'n') => "l",
                    _ => continue,
                };
                alt.replace_range(..1, replacement);
                if !self.syllables().is_empty() && !self.syllables().contains(&alt) {
                    continue;
                }
                let mut slice = span.to_vec();
                slice[idx] = &alt;
                let py = slice.concat();
                edges.extend(fuzzy_edges(
                    self.query(self.exact, &py, None),
                    span,
                    &mut seen,
                    true,
                    1.9,
                ));
                if edges.is_empty() && self.full {
                    edges.extend(fuzzy_edges(
                        self.query(Some(FUZZY), &fuzzy_canonical_str(&py), None),
                        span,
                        &mut seen,
                        true,
                        2.1,
                    ));
                }
            }
        }
        edges.sort_by(|a, b| b.score.total_cmp(&a.score));
        edges.truncate(BEAM);
        edges
    }

    pub(super) fn compose_long_text_dag(
        &self,
        syls: &[&str],
        tokens: &[String],
    ) -> Vec<RecallItem> {
        let n = syls.len();
        if !(4..=24).contains(&n) {
            return Vec::new();
        }
        let mut dp = vec![vec![Node::default()]];
        for j in 1..=n {
            let mut next = HashMap::<String, Node>::new();
            for len in 1..=j.min(6) {
                let i = j - len;
                if dp[i].is_empty() {
                    continue;
                }
                for edge in self.span_edges(&syls[i..j]) {
                    for prev in &dp[i] {
                        let text = format!("{}{}", prev.text, edge.word);
                        let score = prev.score + edge.score;
                        if next.get(&text).is_none_or(|old| score > old.score) {
                            next.insert(
                                text.clone(),
                                Node {
                                    text,
                                    score,
                                    fuzzy: prev.fuzzy + edge.fuzzy,
                                    multi: prev.multi + usize::from(len > 1),
                                },
                            );
                        }
                    }
                }
            }
            let mut beam: Vec<_> = next.into_values().collect();
            beam.sort_by(|a, b| {
                b.score
                    .total_cmp(&a.score)
                    .then_with(|| a.text.cmp(&b.text))
            });
            beam.truncate(BEAM);
            dp.push(beam);
        }
        dp.pop()
            .unwrap()
            .into_iter()
            .filter(|node| node.multi > 0 && !node.text.is_empty())
            .take(5)
            .map(|node| RecallItem {
                boost: self.lookup_subspan_boost(&node.text, tokens),
                word: node.text,
                fuzzy_penalty: node.fuzzy.min(4.5),
                n_abbrevs: 0,
                source: if node.fuzzy > 0.0 {
                    "dag_fuzzy"
                } else {
                    "dag_lexicon"
                }
                .to_owned(),
            })
            .collect()
    }
}

fn common(syllable: &str) -> &'static [&'static str] {
    match syllable {
        "de" => &["的", "得", "地"],
        "le" => &["了", "乐"],
        "shi" => &["是", "时", "事"],
        "zai" => &["在", "再"],
        "wo" => &["我", "握"],
        "ni" => &["你", "拟"],
        "ta" => &["他", "她", "它"],
        "men" => &["们", "门"],
        "bu" => &["不", "步", "部"],
        "he" => &["和", "合", "河"],
        "ye" => &["也", "夜", "业"],
        "jiu" => &["就", "旧", "九"],
        "dou" => &["都", "斗"],
        "er" => &["而", "二", "儿"],
        "yu" => &["与", "于", "语"],
        "zhe" => &["这", "着", "者"],
        "na" => &["那", "拿", "哪"],
        "ge" => &["个", "各", "歌"],
        "ren" => &["人", "任", "认"],
        "you" => &["有", "又", "由"],
        "wei" => &["为", "位", "未"],
        "zhong" => &["中", "重", "种"],
        "da" => &["大", "打", "达"],
        "shang" => &["上", "商"],
        "xia" => &["下", "夏"],
        "lai" => &["来", "赖"],
        "qu" => &["去", "区", "取"],
        "dao" => &["到", "道", "倒"],
        "shuo" => &["说", "硕"],
        "yao" => &["要", "药"],
        "hui" => &["会", "回", "灰"],
        "ke" => &["可", "科", "克"],
        "yi" => &["一", "以", "已"],
        "dui" => &["对", "队"],
        "ba" => &["把", "吧", "八"],
        "bei" => &["被", "北", "备"],
        "gei" => &["给"],
        "rang" => &["让"],
        "cong" => &["从", "聪"],
        "hen" => &["很", "恨"],
        "zui" => &["最", "嘴", "罪"],
        "geng" => &["更", "耕"],
        "tai" => &["太", "台", "态"],
        "zhen" => &["真", "针", "阵"],
        "hao" => &["好", "号", "耗"],
        "ma" => &["吗", "妈", "马"],
        "ne" => &["呢"],
        "a" => &["啊", "阿"],
        "guo" => &["过", "国", "果"],
        "mei" => &["没", "美", "每"],
        "hai" => &["还", "海", "害"],
        "zhi" => &["只", "之", "知"],
        "dan" => &["但", "单", "蛋"],
        "que" => &["却", "确"],
        "cai" => &["才", "猜", "菜"],
        "neng" => &["能"],
        "xiang" => &["想", "向", "像"],
        "kan" => &["看", "刊"],
        "zuo" => &["做", "作", "坐"],
        "yong" => &["用", "永"],
        "li" => &["里", "理", "力", "黎"],
        "man" => &["满", "慢", "曼"],
        "xue" => &["学", "雪", "血"],
        "si" => &["四", "思", "死"],
        _ => &[],
    }
}
