use std::collections::{BTreeSet, HashMap};

pub type TypoMap = HashMap<String, Vec<(String, f64)>>;

const ADJACENT: [&str; 26] = [
    "qwsz", "vghn", "xdfv", "wersfcx", "wrsd", "ertdgcv", "rtyfhvb", "tyugjbn", "uojk", "yuihknm",
    "uiojlm", "iopk", "njk", "bhjm", "ipkl", "ol", "wa", "etdf", "qwedxza", "ryfg", "yihj", "cfgb",
    "qesa", "zsdc", "tugh", "asx",
];
const MICROSOFT: [&str; 27] = [
    "a",
    "ou",
    "iao",
    "iang uang",
    "e",
    "en",
    "eng",
    "ang",
    "i",
    "an",
    "ao",
    "ai",
    "ian",
    "in",
    "uo o",
    "un",
    "iu",
    "uan er",
    "iong ong",
    "ve ue",
    "u",
    "ui ve ue",
    "ia ua",
    "ie",
    "v uai",
    "ei",
    "ing",
];
const XIAOHE: [&str; 26] = [
    "a",
    "in",
    "ao",
    "ai",
    "e",
    "en",
    "eng",
    "ang",
    "i",
    "an",
    "ing uai",
    "iang uang",
    "ian",
    "iao",
    "uo o",
    "ie",
    "iu",
    "uan",
    "iong ong",
    "ve ue",
    "u",
    "v ui",
    "ei",
    "ia ua",
    "un",
    "ou",
];
const ZIRANMA: [&str; 26] = [
    "a",
    "ou",
    "iao",
    "iang uang",
    "e",
    "en",
    "eng",
    "ang",
    "i",
    "an",
    "ao",
    "ai",
    "ian",
    "in",
    "uo o",
    "un",
    "iu",
    "uan er",
    "iong ong",
    "ve ue",
    "u",
    "v ui",
    "ia ua",
    "ie",
    "ing uai",
    "ei",
];
const MS_ZERO: &str = "oa:a aa:a ol:ai al:ai ai:ai oj:an aj:an an:an oh:ang ah:ang ok:ao ak:ao ao:ao oe:e ee:e oz:ei ez:ei ei:ei of:en ef:en en:en og:eng eg:eng or:er er:er oo:o ob:ou ou:ou";
const XH_ZERO: &str = "aa:a oa:a ah:ang oh:ang ai:ai od:ai an:an oj:an ao:ao oc:ao ee:e oe:e eg:eng og:eng ei:ei ow:ei en:en of:en er:er or:er oo:o ou:ou oz:ou";
const ZRM_ZERO: &str = "aa:a oa:a ah:ang oh:ang ai:ai ol:ai an:an oj:an ao:ao ok:ao ee:e oe:e eg:eng og:eng ei:ei oz:ei en:en of:en er:er or:er oo:o ou:ou ob:ou";

pub fn typo_maps(syllables: &BTreeSet<String>) -> [TypoMap; 3] {
    [
        (MICROSOFT.as_slice(), MS_ZERO),
        (&XIAOHE, XH_ZERO),
        (&ZIRANMA, ZRM_ZERO),
    ]
    .map(|(finals, zeros)| build(syllables, finals, zeros))
}

fn build(syllables: &BTreeSet<String>, finals: &[&str], zeros: &str) -> TypoMap {
    let microsoft = finals.len() == 27;
    let zeros: HashMap<_, _> = zeros
        .split_whitespace()
        .filter_map(|s| s.split_once(':'))
        .collect();
    let decode = |a: u8, b: u8| -> Option<&str> {
        let pair = [a, b];
        if let Some(syl) = zeros.get(std::str::from_utf8(&pair).unwrap()) {
            if let Some(value) = syllables.get(*syl) {
                return Some(value);
            }
        }
        let c = char::from(a);
        if "jqxy".contains(c) && b == if microsoft { b'y' } else { b'v' } {
            if let Some(value) = syllables.get(&format!("{c}u")) {
                return Some(value);
            }
        }
        let initial = match c {
            'v' => "zh",
            'i' => "ch",
            'u' => "sh",
            c if "bpmfdtnlgkhjqxrzcsyw".contains(c) => std::str::from_utf8(&pair[..1]).unwrap(),
            _ => return None,
        };
        let idx = if b == b';' { 26 } else { usize::from(b - b'a') };
        finals.get(idx)?.split_whitespace().find_map(|fin| {
            syllables
                .get(&format!("{initial}{fin}"))
                .map(String::as_str)
        })
    };
    let adjacent = |key| match (key, microsoft) {
        (b';', true) => "pl",
        (b'l', true) => "iopk;",
        (b'p', true) => "ol;",
        (b'a'..=b'z', _) => ADJACENT[usize::from(key - b'a')],
        _ => "",
    };
    let keys = if microsoft {
        "abcdefghijklmnopqrstuvwxyz;"
    } else {
        "abcdefghijklmnopqrstuvwxyz"
    };
    let mut map: HashMap<String, HashMap<String, f64>> = HashMap::new();
    for a in b'a'..=b'z' {
        for b in keys.bytes() {
            let Some(syl) = decode(a, b) else { continue };
            let neighbors = map.entry(syl.to_owned()).or_default();
            let mut record = |a: u8, b: u8, penalty: f64| {
                let (token, cost) = match decode(a, b) {
                    Some(other) if other != syl => (other.to_owned(), penalty),
                    None if a.is_ascii_lowercase() && b.is_ascii_lowercase() => {
                        (String::from_utf8(vec![a, b]).unwrap(), penalty - 0.10)
                    }
                    _ => return,
                };
                neighbors
                    .entry(token)
                    .and_modify(|old| *old = old.min(cost))
                    .or_insert(cost);
            };
            for other in adjacent(a).bytes().filter(|&key| key != b';') {
                record(other, b, 1.55);
            }
            for other in adjacent(b).bytes() {
                record(a, other, 1.55);
            }
            if a != b && b != b';' {
                record(b, a, 1.65);
            }
        }
    }
    map.into_iter()
        .map(|(syl, neighbors)| (syl, neighbors.into_iter().collect()))
        .collect()
}
