import { existsSync, readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import type { RichCandidate } from "@nexime/sdk";

export interface RomajiConversionResult {
  hiragana: string;
  katakana: string;
  /** Live preedit: converted hiragana plus any incomplete trailing romaji */
  preedit: string;
  /** Completed hiragana with trailing lone 'n' finalized as 'ん' for lookup */
  finalizedHiragana: string;
}

const ROMAJI_TABLE: Record<string, string> = {
  // 4-char sequences
  ltsu: "っ", xtsu: "っ",
  // 3-char sequences
  sha: "しゃ", shi: "し", shu: "しゅ", she: "しぇ", sho: "しょ",
  sya: "しゃ", syi: "しぃ", syu: "しゅ", sye: "しぇ", syo: "しょ",
  cha: "ちゃ", chi: "ち", chu: "ちゅ", che: "ちぇ", cho: "ちょ",
  tya: "ちゃ", tyi: "ちぃ", tyu: "ちゅ", tye: "ちぇ", tyo: "ちょ",
  cya: "ちゃ", cyi: "ちぃ", cyu: "ちゅ", cye: "ちぇ", cyo: "ちょ",
  tsa: "つぁ", tsi: "つぃ", tsu: "つ", tse: "つぇ", tso: "つぉ",
  tha: "てゃ", thi: "てぃ", thu: "てゅ", the: "てぇ", tho: "てょ",
  dha: "でゃ", dhi: "でぃ", dhu: "でゅ", dhe: "でぇ", dho: "でょ",
  twu: "とぅ", dwu: "どぅ",
  kya: "きゃ", kyi: "きぃ", kyu: "きゅ", kye: "きぇ", kyo: "きょ",
  gya: "ぎゃ", gyi: "ぎぃ", gyu: "ぎゅ", gye: "ぎぇ", gyo: "ぎょ",
  jya: "じゃ", jyi: "じぃ", jyu: "じゅ", jye: "じぇ", jyo: "じょ",
  zya: "じゃ", zyi: "じぃ", zyu: "じゅ", zye: "じぇ", zyo: "じょ",
  dya: "ぢゃ", dyi: "ぢぃ", dyu: "ぢゅ", dye: "ぢぇ", dyo: "ぢょ",
  nya: "にゃ", nyi: "にぃ", nyu: "にゅ", nye: "にぇ", nyo: "にょ",
  hya: "ひゃ", hyi: "ひぃ", hyu: "ひゅ", hye: "ひぇ", hyo: "ひょ",
  bya: "びゃ", byi: "びぃ", byu: "びゅ", bye: "びぇ", byo: "びょ",
  pya: "ぴゃ", pyi: "ぴぃ", pyu: "ぴゅ", pye: "ぴぇ", pyo: "ぴょ",
  mya: "みゃ", myi: "みぃ", myu: "みゅ", mye: "みぇ", myo: "みょ",
  rya: "りゃ", ryi: "りぃ", ryu: "りゅ", rye: "りぇ", ryo: "りょ",
  fya: "ふゃ", fyu: "ふゅ", fyo: "ふょ",
  vya: "ゔゃ", vyu: "ゔゅ", vyo: "ゔょ",
  lya: "ゃ", lyu: "ゅ", lyo: "ょ", ltu: "っ", lwa: "ゎ",
  xya: "ゃ", xyu: "ゅ", xyo: "ょ", xtu: "っ", xwa: "ゎ",
  // 2-char sequences
  ka: "か", ki: "き", ku: "く", ke: "け", ko: "こ",
  ga: "が", gi: "ぎ", gu: "ぐ", ge: "げ", go: "ご",
  sa: "さ", si: "し", su: "す", se: "せ", so: "そ",
  za: "ざ", zi: "じ", zu: "ず", ze: "ぜ", zo: "ぞ",
  ja: "じゃ", ji: "じ", ju: "じゅ", je: "じぇ", jo: "じょ",
  ta: "た", ti: "ち", tu: "つ", te: "て", to: "と",
  da: "だ", di: "ぢ", du: "づ", de: "で", do: "ど",
  na: "な", ni: "に", nu: "ぬ", ne: "ね", no: "の",
  ha: "は", hi: "ひ", hu: "ふ", he: "へ", ho: "ほ",
  fa: "ふぁ", fi: "ふぃ", fu: "ふ", fe: "ふぇ", fo: "ふぉ",
  ba: "ば", bi: "び", bu: "ぶ", be: "べ", bo: "ぼ",
  pa: "ぱ", pi: "ぴ", pu: "ぷ", pe: "ぺ", po: "ぽ",
  ma: "ま", mi: "み", mu: "む", me: "め", mo: "も",
  ya: "や", yi: "い", yu: "ゆ", ye: "いぇ", yo: "よ",
  ra: "ら", ri: "り", ru: "る", re: "れ", ro: "ろ",
  wa: "わ", wi: "うぃ", wu: "う", we: "うぇ", wo: "を",
  va: "ゔぁ", vi: "ゔぃ", vu: "ゔ", ve: "ゔぇ", vo: "ゔぉ",
  la: "ぁ", li: "ぃ", lu: "ぅ", le: "ぇ", lo: "ぉ",
  xa: "ぁ", xi: "ぃ", xu: "ぅ", xe: "ぇ", xo: "ぉ",
  nn: "ん", xn: "ん", "n'": "ん",
  // 1-char sequences
  a: "あ", i: "い", u: "う", e: "え", o: "お",
  "-": "ー",
};

const DOUBLE_CONSONANTS = new Set([
  "b", "c", "d", "f", "g", "h", "j", "k", "m", "p", "r", "s", "t", "v", "w", "z",
]);

const VOWELS_AND_Y_N = new Set(["a", "i", "u", "e", "o", "y", "n"]);

export function hiraganaToKatakana(input: string): string {
  let out = "";
  for (let i = 0; i < input.length; i++) {
    const code = input.charCodeAt(i);
    if (code >= 0x3041 && code <= 0x3096) {
      out += String.fromCharCode(code + 0x60);
    } else {
      out += input[i];
    }
  }
  return out;
}

export function convertRomajiToKana(rawInput: string): RomajiConversionResult {
  const s = rawInput.toLowerCase();
  let kana = "";
  let i = 0;

  while (i < s.length) {
    // 1. Check doubled consonant -> sokuon 'っ' (e.g. "kk", "tt", "ss", "pp")
    if (i + 1 < s.length && s[i] === s[i + 1] && DOUBLE_CONSONANTS.has(s[i]!)) {
      kana += "っ";
      i += 1;
      continue;
    }

    // 2. Check 4, 3, 2, 1 char matches in ROMAJI_TABLE
    let matched = false;
    for (let len = 4; len >= 1; len--) {
      if (i + len <= s.length) {
        const sub = s.slice(i, i + len);
        const mapped = ROMAJI_TABLE[sub];
        if (mapped) {
          kana += mapped;
          i += len;
          matched = true;
          break;
        }
      }
    }
    if (matched) continue;

    // 3. 'n' before non-vowel / non-y / non-n consonant -> 'ん'
    if (s[i] === "n" && i + 1 < s.length && !VOWELS_AND_Y_N.has(s[i + 1]!)) {
      kana += "ん";
      i += 1;
      continue;
    }

    // 4. Keep pending incomplete romaji (or non-romaji char) as-is
    kana += s[i];
    i += 1;
  }

  const finalizedHiragana = kana.endsWith("n") ? `${kana.slice(0, -1)}ん` : kana;
  return {
    hiragana: kana,
    katakana: hiraganaToKatakana(finalizedHiragana),
    preedit: kana,
    finalizedHiragana,
  };
}

/**
 * Curated high-frequency Japanese Kana -> Kanji / Katakana lexicon.
 * Covers everyday greetings, pronouns, verbs, adjectives, time/places, tech, and loanwords.
 */
const JAPANESE_LEXICON: Record<string, string[]> = {
  // Greetings & common phrases
  こんにちは: ["こんにちは", "今日は"],
  こんいちは: ["こんにちは", "今日は"],
  こんいちわ: ["こんにちは", "今日は"],
  こんばわ: ["こんばんは"],
  こんばんは: ["こんばんは", "今晩は"],
  おはよう: ["おはよう", "お早う"],
  おはようございます: ["おはようございます"],
  ありがとう: ["ありがとう", "有難う"],
  ありがとうございます: ["ありがとうございます"],
  すみません: ["すみません", "済みません"],
  ごめんなさい: ["ごめんなさい"],
  おねがいします: ["お願いします", "おねがいします"],
  よろしく: ["よろしく", "宜しく"],
  よろしくお願いします: ["よろしくお願いします"],
  はじめまして: ["はじめまして", "初めまして"],
  さようなら: ["さようなら"],
  おやすみ: ["おやすみ", "お休み"],
  おやすみなさい: ["おやすみなさい"],
  おつかれさま: ["お疲れ様", "おつかれさま"],
  いただきます: ["いただきます", "頂きます"],
  ごちそうさま: ["ごちそうさま", "ご馳走様"],
  ただいま: ["ただいま", "只今"],
  おかえり: ["おかえり", "お帰り"],
  いってきます: ["行ってきます", "いってきます"],
  だいじょうぶ: ["大丈夫", "だいじょうぶ"],
  わかります: ["分かります", "わかります"],
  わかりました: ["分かりました", "わかりました"],
  しりません: ["知りません"],
  ほんとう: ["本当", "ほんとう"],
  ほんとうに: ["本当に"],
  もちろん: ["もちろん", "勿論"],
  たぶん: ["たぶん", "多分"],
  ちょっと: ["ちょっと"],
  とても: ["とても"],
  たくさん: ["たくさん", "沢山"],
  すこし: ["少し", "すこし"],
  もうすぐ: ["もうすぐ"],
  いつでも: ["いつでも"],

  // Pronouns & people
  わたし: ["私", "わたし"],
  ぼく: ["僕", "ぼく"],
  おれ: ["俺", "おれ"],
  あなた: ["あなた", "貴方"],
  かれ: ["彼", "かれ"],
  かのじょ: ["彼女", "かのじょ"],
  みんな: ["みんな", "皆"],
  みなさん: ["皆さん", "みなさん"],
  ひと: ["人", "ひと"],
  ともだち: ["友達", "ともだち"],
  かぞく: ["家族"],
  せんせい: ["先生"],
  がくせい: ["学生"],
  かいしゃ: ["会社"],
  しゃいん: ["社員"],
  こども: ["子供", "子ども"],
  おとな: ["大人"],
  おとこ: ["男"],
  おんな: ["女"],
  だれ: ["誰", "だれ"],

  // Languages & places
  にほん: ["日本"],
  にっぽん: ["日本"],
  にほんご: ["日本語"],
  ちゅうごく: ["中国"],
  ちゅうごくご: ["中国語"],
  えいご: ["英語"],
  かんこく: ["韓国"],
  かんこくご: ["韓国語"],
  とうきょう: ["東京"],
  おおさか: ["大阪"],
  きょうと: ["京都"],
  ほっかいどう: ["北海道"],
  おきなわ: ["沖縄"],
  よこはま: ["横浜"],
  なごや: ["名古屋"],
  ふくおか: ["福岡"],
  せかい: ["世界"],
  くに: ["国"],
  まち: ["町", "街"],
  いえ: ["家"],
  へや: ["部屋"],
  がっこう: ["学校"],
  だいがく: ["大学"],
  えき: ["駅"],
  くうこう: ["空港"],
  びょういん: ["病院"],
  みせ: ["店"],
  ばしょ: ["場所"],

  // Time & dates
  いま: ["今"],
  きょう: ["今日"],
  あした: ["明日"],
  あす: ["明日"],
  きのう: ["昨日"],
  おととい: ["一昨日", "おととい"],
  あさって: ["明後日"],
  あさ: ["朝"],
  ひる: ["昼"],
  よる: ["夜"],
  ばん: ["晩"],
  まいにち: ["毎日"],
  こんしゅう: ["今週"],
  らいしゅう: ["来週"],
  せんしゅう: ["先週"],
  こんげつ: ["今月"],
  らいげつ: ["来月"],
  ことし: ["今年"],
  らいねん: ["来年"],
  きょねん: ["去年"],
  じかん: ["時間"],
  ぶん: ["分"],
  びょう: ["秒"],
  ねん: ["年"],
  つき: ["月"],
  ひ: ["日", "火"],
  しゅうまつ: ["週末"],
  げつようび: ["月曜日"],
  かようび: ["火曜日"],
  すいようび: ["水曜日"],
  もくようび: ["木曜日"],
  きんようび: ["金曜日"],
  どようび: ["土曜日"],
  にちようび: ["日曜日"],

  // Common nouns
  こと: ["事", "こと"],
  もの: ["物", "もの"],
  とき: ["時", "とき"],
  ところ: ["所", "ところ"],
  なまえ: ["名前"],
  ことば: ["言葉"],
  かんじ: ["漢字"],
  ひらがな: ["ひらがな", "平仮名"],
  かたかな: ["カタカナ", "片仮名"],
  ろーまじ: ["ローマ字"],
  もじ: ["文字"],
  ぶんしょう: ["文章"],
  いみ: ["意味"],
  しつもん: ["質問"],
  こたえ: ["答え"],
  もんだい: ["問題"],
  りゆう: ["理由"],
  ほうほう: ["方法"],
  けっか: ["結果"],
  よてい: ["予定"],
  やくそく: ["約束"],
  しごと: ["仕事"],
  べんきょう: ["勉強"],
  れんしゅう: ["練習"],
  しけん: ["試験"],
  かいぎ: ["会議"],
  れんらく: ["連絡"],
  でんわ: ["電話"],
  でんしゃ: ["電車"],
  くるま: ["車"],
  じてんしゃ: ["自転車"],
  ひこうき: ["飛行機"],
  おかね: ["お金"],
  てんき: ["天気"],
  あめ: ["雨"],
  ゆき: ["雪"],
  かぜ: ["風"],
  そら: ["空"],
  うみ: ["海"],
  やま: ["山"],
  かわ: ["川"],
  はな: ["花"],
  き: ["木", "気"],
  みず: ["水"],
  おちゃ: ["お茶"],
  ごはん: ["ご飯", "ごはん"],
  たべもの: ["食べ物"],
  のみもの: ["飲み物"],
  りょうり: ["料理"],
  ほん: ["本"],
  えいが: ["映画"],
  おんがく: ["音楽"],
  しゃしん: ["写真"],
  どうが: ["動画"],
  こころ: ["心"],
  からだ: ["体", "身体"],
  め: ["目"],
  て: ["手"],
  あし: ["足"],
  あたま: ["頭"],
  こえ: ["声"],
  ゆめ: ["夢"],
  あい: ["愛"],
  しあわせ: ["幸せ"],
  きもち: ["気持ち"],

  // Computing & IME terms
  にゅうりょく: ["入力"],
  にゅうりょくほうほう: ["入力方法"],
  へんかん: ["変換"],
  こうほ: ["候補"],
  せってい: ["設定"],
  きのう: ["機能", "昨日"],
  もでる: ["モデル"],
  じしょ: ["辞書"],
  たんご: ["単語"],
  けんさく: ["検索"],
  ほぞん: ["保存"],
  さくじょ: ["削除"],
  へんしゅう: ["編集"],
  そうしん: ["送信"],
  じゅしん: ["受信"],
  かいはつ: ["開発"],
  ぷろぐらむ: ["プログラム"],
  こーど: ["コード"],
  ばぐ: ["バグ"],
  しゅうせい: ["修正"],
  こうしん: ["更新"],
  がめん: ["画面"],
  ぼたん: ["ボタン"],

  // Katakana loanwords
  ぱそこん: ["パソコン"],
  すまほ: ["スマホ"],
  あぷり: ["アプリ"],
  げーむ: ["ゲーム"],
  あにめ: ["アニメ"],
  まんが: ["漫画", "マンガ"],
  こーひー: ["コーヒー"],
  らーめん: ["ラーメン"],
  すし: ["寿司", "すし"],
  かれー: ["カレー"],
  ぱん: ["パン"],
  けーき: ["ケーキ"],
  ほてる: ["ホテル"],
  れすとらん: ["レストラン"],
  こんびに: ["コンビニ"],
  いんたーねっと: ["インターネット"],
  めーる: ["メール"],
  めっせーじ: ["メッセージ"],
  きーぼーど: ["キーボード"],
  てすと: ["テスト"],
  でーた: ["データ"],
  ふぁいる: ["ファイル"],
  しすてむ: ["システム"],
  さーばー: ["サーバー"],
  あんどろいど: ["Android", "アンドロイド"],

  // Common verbs & adjectives
  する: ["する"],
  します: ["します"],
  した: ["した"],
  できる: ["できる", "出来る"],
  できます: ["できます", "出来ます"],
  いく: ["行く"],
  いきます: ["行きます"],
  くる: ["来る"],
  きます: ["来ます"],
  かえる: ["帰る"],
  みる: ["見る"],
  みます: ["見ます"],
  きく: ["聞く", "聴く"],
  いう: ["言う"],
  はなす: ["話す"],
  よむ: ["読む"],
  かく: ["書く"],
  たべる: ["食べる"],
  のむ: ["飲む"],
  かう: ["買う"],
  つかう: ["使う"],
  つくる: ["作る"],
  しる: ["知る"],
  おもう: ["思う"],
  かんがえる: ["考える"],
  わかる: ["分かる", "わかる"],
  ある: ["ある", "有る"],
  いる: ["いる", "居る"],
  なる: ["なる"],
  もつ: ["持つ"],
  まつ: ["待つ"],
  あう: ["会う"],
  あそぶ: ["遊ぶ"],
  ねる: ["寝る"],
  おきる: ["起きる"],
  はたらく: ["働く"],
  やすむ: ["休む"],
  すき: ["好き"],
  だいすき: ["大好き"],
  きらい: ["嫌い"],
  いい: ["いい", "良い"],
  よい: ["良い"],
  わるい: ["悪い"],
  おおきい: ["大きい"],
  ちいさい: ["小さい"],
  あたらしい: ["新しい"],
  ふるい: ["古い"],
  たかい: ["高い"],
  やすい: ["安い"],
  はやい: ["早い", "速い"],
  おそい: ["遅い"],
  ながい: ["長い"],
  みじかい: ["短い"],
  おおい: ["多い"],
  すくない: ["少ない"],
  たのしい: ["楽しい"],
  うれしい: ["嬉しい"],
  かなしい: ["悲しい"],
  むずかしい: ["難しい"],
  やさしい: ["優しい", "易しい"],
  おいしい: ["美味しい", "おいしい"],
  きれい: ["綺麗", "きれい"],
  げんき: ["元気"],
  ひつよう: ["必要"],
  たいせつ: ["大切"],
  べんり: ["便利"],
  かんたん: ["簡単"],
  すごい: ["すごい", "凄い"],
  かわいい: ["可愛い", "かわいい"],
  かっこいい: ["かっこいい", "格好いい"],
  あつい: ["暑い", "熱い"],
  さむい: ["寒い"],
  すずしい: ["涼しい"],
  あたたかい: ["暖かい", "温かい"],
  いそがしい: ["忙しい"],

  // Numbers
  いち: ["一", "1"],
  に: ["二", "2", "に"],
  さん: ["三", "3"],
  よん: ["四", "4"],
  し: ["四", "市", "死"],
  ご: ["五", "5", "語"],
  ろく: ["六", "6"],
  なな: ["七", "7"],
  はち: ["八", "8"],
  きゅう: ["九", "9"],
  じゅう: ["十", "10"],
  ひゃく: ["百", "100"],
  せん: ["千", "1000"],
  まん: ["万"],
};

const LEXICON_KEYS = Object.keys(JAPANESE_LEXICON);

let mozcLoaded = false;
const mozcDict = new Map<string, string>();
let mozcSortedKeys: string[] = [];

function ensureMozcLoaded(): void {
  if (mozcLoaded) return;
  mozcLoaded = true;
  try {
    const here = dirname(fileURLToPath(import.meta.url));
    const dictPath = resolve(here, "../data/ja_kanji_dict.tsv");
    if (!existsSync(dictPath)) return;
    const raw = readFileSync(dictPath, "utf8");
    const lines = raw.split("\n");
    const keys: string[] = [];
    for (const line of lines) {
      const tab = line.indexOf("\t");
      if (tab <= 0 || tab >= line.length - 1) continue;
      const reading = line.slice(0, tab);
      mozcDict.set(reading, line.slice(tab + 1));
      keys.push(reading);
    }
    mozcSortedKeys = keys;
  } catch {
    // Fallback to built-in core lexicon
  }
}

function lookupExactEntries(reading: string): string[] {
  ensureMozcLoaded();
  const core = JAPANESE_LEXICON[reading];
  const mozcRaw = mozcDict.get(reading);
  if (!core && !mozcRaw) return [];
  if (!mozcRaw) return core!;
  const mozcList = mozcRaw.split("|").filter(Boolean);
  if (!core) return mozcList;
  const seen = new Set<string>(core);
  const merged = [...core];
  for (const w of mozcList) {
    if (!seen.has(w)) {
      seen.add(w);
      merged.push(w);
    }
  }
  return merged;
}

function lookupBestKanjiSurface(reading: string): string | null {
  const core = JAPANESE_LEXICON[reading];
  if (core && core.length > 0) {
    return core[0] !== reading ? core[0]! : null;
  }
  const mozcRaw = mozcDict.get(reading);
  if (!mozcRaw) return null;
  const first = mozcRaw.split("|")[0];
  return first && first !== reading ? first : null;
}

/**
 * Greedy longest-match conversion of a hiragana clause into Kanji+Kana.
 * Returns null if no segment matched a Kanji/Katakana entry.
 */
function convertClauseLongestMatch(hiragana: string): string | null {
  ensureMozcLoaded();
  if (hiragana.length < 2) return null;
  let pos = 0;
  let out = "";
  let convertedAny = false;

  while (pos < hiragana.length) {
    let bestLen = 0;
    let bestWord = "";
    const maxLen = Math.min(12, hiragana.length - pos);
    for (let len = maxLen; len >= 2; len--) {
      const sub = hiragana.slice(pos, pos + len);
      const best = lookupBestKanjiSurface(sub);
      if (best) {
        bestLen = len;
        bestWord = best;
        break;
      }
    }
    if (bestLen > 0) {
      out += bestWord;
      pos += bestLen;
      convertedAny = true;
    } else {
      out += hiragana[pos];
      pos += 1;
    }
  }
  return convertedAny && out !== hiragana ? out : null;
}

export function translateJapaneseRomaji(rawInput: string, limit = 32): RichCandidate[] {
  ensureMozcLoaded();
  const clean = rawInput.trim();
  if (!clean) return [];

  const conv = convertRomajiToKana(clean);
  const reading = conv.finalizedHiragana;
  const katakana = conv.katakana;

  const seen = new Set<string>();
  const results: RichCandidate[] = [];
  const push = (text: string, comment: string, score: number, source: string) => {
    if (!text || seen.has(text)) return;
    seen.add(text);
    results.push({
      id: `ja_${results.length}_${text}`,
      text,
      comment,
      score,
      source,
      consumedSyllables: 1,
    });
  };

  // 1. Exact lexicon matches (Core + 50,000-entry Mozc Kanji dict)
  const exact = lookupExactEntries(reading);
  if (exact.length > 0) {
    exact.forEach((word, idx) => {
      push(word, word === reading ? "ひらがな" : reading, 200 - idx * 4, "japanese_lexicon");
    });
  } else {
    // 2. Clause longest-match conversion for multi-word input
    const clause = convertClauseLongestMatch(reading);
    if (clause) {
      push(clause, "漢字変換", 190, "japanese_clause");
    }
  }

  // 3. Exact Hiragana & Katakana readings
  push(reading, "ひらがな", 160, "japanese_kana");
  if (katakana !== reading) {
    push(katakana, "カタカナ", 150, "japanese_kana");
  }

  // 4. Prefix completions for partial readings (length >= 2): core high-frequency first, then Mozc
  if (reading.length >= 2 && results.length < limit) {
    const corePrefixes: Array<{ key: string; word: string }> = [];
    for (const key of LEXICON_KEYS) {
      if (key.length > reading.length && key.startsWith(reading)) {
        const first = JAPANESE_LEXICON[key]?.[0];
        if (first) {
          corePrefixes.push({ key, word: first });
        }
      }
    }
    corePrefixes.sort((a, b) => a.key.length - b.key.length);
    for (let i = 0; i < corePrefixes.length && results.length < limit - 1; i++) {
      const m = corePrefixes[i]!;
      push(m.word, m.key, 130 - i * 2, "japanese_prefix");
    }

    if (mozcSortedKeys.length > 0 && results.length < limit - 1) {
      let lo = 0;
      let hi = mozcSortedKeys.length;
      while (lo < hi) {
        const mid = (lo + hi) >>> 1;
        if (mozcSortedKeys[mid]! < reading) lo = mid + 1;
        else hi = mid;
      }
      let added = 0;
      for (let i = lo; i < mozcSortedKeys.length && results.length < limit - 1 && added < 16; i++) {
        const key = mozcSortedKeys[i]!;
        if (key === reading) continue;
        if (!key.startsWith(reading)) break;
        const first = mozcDict.get(key)?.split("|")[0];
        if (first) {
          push(first, key, 110 - added * 2, "japanese_prefix");
          added++;
        }
      }
    }
  }

  // 5. Raw Romaji fallback
  push(clean, "Romaji", 40, "japanese_raw");

  return results.slice(0, limit);
}
