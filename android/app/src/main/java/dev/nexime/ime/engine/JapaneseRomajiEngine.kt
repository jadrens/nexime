package dev.nexime.ime

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal data class RomajiConversionResult(
    val hiragana: String,
    val katakana: String,
    val preedit: String,
    val finalizedHiragana: String
)

/**
 * Pure-Kotlin Japanese Romaji -> Hiragana / Katakana / Kanji engine with 100% parity
 * with `@nexime/core/src/japanese_romaji.ts`.
 */
internal object JapaneseRomajiEngine {

    private val ROMAJI_TABLE: Map<String, String> = mapOf(
        // 4-char sequences
        "ltsu" to "っ", "xtsu" to "っ",
        // 3-char sequences
        "sha" to "しゃ", "shi" to "し", "shu" to "しゅ", "she" to "しぇ", "sho" to "しょ",
        "sya" to "しゃ", "syi" to "しぃ", "syu" to "しゅ", "sye" to "しぇ", "syo" to "しょ",
        "cha" to "ちゃ", "chi" to "ち", "chu" to "ちゅ", "che" to "ちぇ", "cho" to "ちょ",
        "tya" to "ちゃ", "tyi" to "ちぃ", "tyu" to "ちゅ", "tye" to "ちぇ", "tyo" to "ちょ",
        "cya" to "ちゃ", "cyi" to "ちぃ", "cyu" to "ちゅ", "cye" to "ちぇ", "cyo" to "ちょ",
        "tsa" to "つぁ", "tsi" to "つぃ", "tsu" to "つ", "tse" to "つぇ", "tso" to "つぉ",
        "tha" to "てゃ", "thi" to "てぃ", "thu" to "てゅ", "the" to "てぇ", "tho" to "てょ",
        "dha" to "でゃ", "dhi" to "でぃ", "dhu" to "でゅ", "dhe" to "でぇ", "dho" to "でょ",
        "twu" to "とぅ", "dwu" to "どぅ",
        "kya" to "きゃ", "kyi" to "きぃ", "kyu" to "きゅ", "kye" to "きぇ", "kyo" to "きょ",
        "gya" to "ぎゃ", "gyi" to "ぎぃ", "gyu" to "ぎゅ", "gye" to "ぎぇ", "gyo" to "ぎょ",
        "jya" to "じゃ", "jyi" to "じぃ", "jyu" to "じゅ", "jye" to "じぇ", "jyo" to "じょ",
        "zya" to "じゃ", "zyi" to "じぃ", "zyu" to "じゅ", "zye" to "じぇ", "zyo" to "じょ",
        "dya" to "ぢゃ", "dyi" to "ぢぃ", "dyu" to "ぢゅ", "dye" to "ぢぇ", "dyo" to "ぢょ",
        "nya" to "にゃ", "nyi" to "にぃ", "nyu" to "にゅ", "nye" to "にぇ", "nyo" to "にょ",
        "hya" to "ひゃ", "hyi" to "ひぃ", "hyu" to "ひゅ", "hye" to "ひぇ", "hyo" to "ひょ",
        "bya" to "びゃ", "byi" to "びぃ", "byu" to "びゅ", "bye" to "びぇ", "byo" to "びょ",
        "pya" to "ぴゃ", "pyi" to "ぴぃ", "pyu" to "ぴゅ", "pye" to "ぴぇ", "pyo" to "ぴょ",
        "mya" to "みゃ", "myi" to "みぃ", "myu" to "みゅ", "mye" to "みぇ", "myo" to "みょ",
        "rya" to "りゃ", "ryi" to "りぃ", "ryu" to "りゅ", "rye" to "りぇ", "ryo" to "りょ",
        "fya" to "ふゃ", "fyu" to "ふゅ", "fyo" to "ふょ",
        "vya" to "ゔゃ", "vyu" to "ゔゅ", "vyo" to "ゔょ",
        "lya" to "ゃ", "lyu" to "ゅ", "lyo" to "ょ", "ltu" to "っ", "lwa" to "ゎ",
        "xya" to "ゃ", "xyu" to "ゅ", "xyo" to "ょ", "xtu" to "っ", "xwa" to "ゎ",
        // 2-char sequences
        "ka" to "か", "ki" to "き", "ku" to "く", "ke" to "け", "ko" to "こ",
        "ga" to "が", "gi" to "ぎ", "gu" to "ぐ", "ge" to "げ", "go" to "ご",
        "sa" to "さ", "si" to "し", "su" to "す", "se" to "せ", "so" to "そ",
        "za" to "ざ", "zi" to "じ", "zu" to "ず", "ze" to "ぜ", "zo" to "ぞ",
        "ja" to "じゃ", "ji" to "じ", "ju" to "じゅ", "je" to "じぇ", "jo" to "じょ",
        "ta" to "た", "ti" to "ち", "tu" to "つ", "te" to "て", "to" to "と",
        "da" to "だ", "di" to "ぢ", "du" to "づ", "de" to "で", "do" to "ど",
        "na" to "な", "ni" to "に", "nu" to "ぬ", "ne" to "ね", "no" to "の",
        "ha" to "は", "hi" to "ひ", "hu" to "ふ", "he" to "へ", "ho" to "ほ",
        "fa" to "ふぁ", "fi" to "ふぃ", "fu" to "ふ", "fe" to "ふぇ", "fo" to "ふぉ",
        "ba" to "ば", "bi" to "び", "bu" to "ぶ", "be" to "べ", "bo" to "ぼ",
        "pa" to "ぱ", "pi" to "ぴ", "pu" to "ぷ", "pe" to "ぺ", "po" to "ぽ",
        "ma" to "ま", "mi" to "み", "mu" to "む", "me" to "め", "mo" to "も",
        "ya" to "や", "yi" to "い", "yu" to "ゆ", "ye" to "いぇ", "yo" to "よ",
        "ra" to "ら", "ri" to "り", "ru" to "る", "re" to "れ", "ro" to "ろ",
        "wa" to "わ", "wi" to "うぃ", "wu" to "う", "we" to "うぇ", "wo" to "を",
        "va" to "ゔぁ", "vi" to "ゔぃ", "vu" to "ゔ", "ve" to "ゔぇ", "vo" to "ゔぉ",
        "la" to "ぁ", "li" to "ぃ", "lu" to "ぅ", "le" to "ぇ", "lo" to "ぉ",
        "xa" to "ぁ", "xi" to "ぃ", "xu" to "ぅ", "xe" to "ぇ", "xo" to "ぉ",
        "nn" to "ん", "xn" to "ん", "n'" to "ん",
        // 1-char sequences
        "a" to "あ", "i" to "い", "u" to "う", "e" to "え", "o" to "お",
        "-" to "ー"
    )

    private val DOUBLE_CONSONANTS = setOf(
        'b', 'c', 'd', 'f', 'g', 'h', 'j', 'k', 'm', 'p', 'r', 's', 't', 'v', 'w', 'z'
    )

    private val VOWELS_AND_Y_N = setOf('a', 'i', 'u', 'e', 'o', 'y', 'n')

    private val LEXICON: Map<String, List<String>> = mapOf(
        // Greetings & common phrases
        "こんにちは" to listOf("こんにちは", "今日は"),
        "こんにちわ" to listOf("こんにちは", "今日は"),
        "こんいちは" to listOf("こんにちは", "今日は"),
        "こんいちわ" to listOf("こんにちは", "今日は"),
        "こんばんは" to listOf("こんばんは", "今晩は"),
        "こんばわ" to listOf("こんばんは"),
        "おはよう" to listOf("おはよう", "お早う"),
        "おはようございます" to listOf("おはようございます"),
        "ありがとう" to listOf("ありがとう", "有難う"),
        "ありがとうございます" to listOf("ありがとうございます"),
        "すみません" to listOf("すみません", "済みません"),
        "ごめんなさい" to listOf("ごめんなさい"),
        "おねがいします" to listOf("お願いします", "おねがいします"),
        "よろしく" to listOf("よろしく", "宜しく"),
        "よろしくお願いします" to listOf("よろしくお願いします"),
        "はじめまして" to listOf("はじめまして", "初めまして"),
        "さようなら" to listOf("さようなら"),
        "おやすみ" to listOf("おやすみ", "お休み"),
        "おやすみなさい" to listOf("おやすみなさい"),
        "おつかれさま" to listOf("お疲れ様", "おつかれさま"),
        "いただきます" to listOf("いただきます", "頂きます"),
        "ごちそうさま" to listOf("ごちそうさま", "ご馳走様"),
        "ただいま" to listOf("ただいま", "只今"),
        "おかえり" to listOf("おかえり", "お帰り"),
        "いってきます" to listOf("行ってきます", "いってきます"),
        "だいじょうぶ" to listOf("大丈夫", "だいじょうぶ"),
        "わかります" to listOf("分かります", "わかります"),
        "わかりました" to listOf("分かりました", "わかりました"),
        "しりません" to listOf("知りません"),
        "ほんとう" to listOf("本当", "ほんとう"),
        "ほんとうに" to listOf("本当に"),
        "もちろん" to listOf("もちろん", "勿論"),
        "たぶん" to listOf("たぶん", "多分"),
        "ちょっと" to listOf("ちょっと"),
        "とても" to listOf("とても"),
        "たくさん" to listOf("たくさん", "沢山"),
        "すこし" to listOf("少し", "すこし"),
        "もうすぐ" to listOf("もうすぐ"),
        "いつでも" to listOf("いつでも"),

        // Pronouns & people
        "わたし" to listOf("私", "わたし"),
        "ぼく" to listOf("僕", "ぼく"),
        "おれ" to listOf("俺", "おれ"),
        "あなた" to listOf("あなた", "貴方"),
        "かれ" to listOf("彼", "かれ"),
        "かのじょ" to listOf("彼女", "かのじょ"),
        "みんな" to listOf("みんな", "皆"),
        "みなさん" to listOf("皆さん", "みなさん"),
        "ひと" to listOf("人", "ひと"),
        "ともだち" to listOf("友達", "ともだち"),
        "かぞく" to listOf("家族"),
        "せんせい" to listOf("先生"),
        "がくせい" to listOf("学生"),
        "かいしゃ" to listOf("会社"),
        "しゃいん" to listOf("社員"),
        "こども" to listOf("子供", "子ども"),
        "おとな" to listOf("大人"),
        "おとこ" to listOf("男"),
        "おんな" to listOf("女"),
        "だれ" to listOf("誰", "だれ"),

        // Languages & places
        "にほん" to listOf("日本"),
        "にっぽん" to listOf("日本"),
        "にほんご" to listOf("日本語"),
        "ちゅうごく" to listOf("中国"),
        "ちゅうごくご" to listOf("中国語"),
        "えいご" to listOf("英語"),
        "かんこく" to listOf("韓国"),
        "かんこくご" to listOf("韓国語"),
        "とうきょう" to listOf("東京"),
        "おおさか" to listOf("大阪"),
        "きょうと" to listOf("京都"),
        "ほっかいどう" to listOf("北海道"),
        "おきなわ" to listOf("沖縄"),
        "よこはま" to listOf("横浜"),
        "なごや" to listOf("名古屋"),
        "ふくおか" to listOf("福岡"),
        "せかい" to listOf("世界"),
        "くに" to listOf("国"),
        "まち" to listOf("町", "街"),
        "いえ" to listOf("家"),
        "へや" to listOf("部屋"),
        "がっこう" to listOf("学校"),
        "だいがく" to listOf("大学"),
        "えき" to listOf("駅"),
        "くうこう" to listOf("空港"),
        "びょういん" to listOf("病院"),
        "みせ" to listOf("店"),
        "ばしょ" to listOf("場所"),

        // Time & dates
        "いま" to listOf("今"),
        "きょう" to listOf("今日"),
        "あした" to listOf("明日"),
        "あす" to listOf("明日"),
        "きのう" to listOf("昨日"),
        "おととい" to listOf("一昨日", "おととい"),
        "あさって" to listOf("明後日"),
        "あさ" to listOf("朝"),
        "ひる" to listOf("昼"),
        "よる" to listOf("夜"),
        "ばん" to listOf("晩"),
        "まいにち" to listOf("毎日"),
        "こんしゅう" to listOf("今週"),
        "らいしゅう" to listOf("来週"),
        "せんしゅう" to listOf("先週"),
        "こんげつ" to listOf("今月"),
        "らいげつ" to listOf("来月"),
        "ことし" to listOf("今年"),
        "らいねん" to listOf("来年"),
        "きょねん" to listOf("去年"),
        "じかん" to listOf("時間"),
        "ぶん" to listOf("分"),
        "びょう" to listOf("秒"),
        "ねん" to listOf("年"),
        "つき" to listOf("月"),
        "ひ" to listOf("日", "火"),
        "しゅうまつ" to listOf("週末"),
        "げつようび" to listOf("月曜日"),
        "かようび" to listOf("火曜日"),
        "すいようび" to listOf("水曜日"),
        "もくようび" to listOf("木曜日"),
        "きんようび" to listOf("金曜日"),
        "どようび" to listOf("土曜日"),
        "にちようび" to listOf("日曜日"),

        // Common nouns
        "こと" to listOf("事", "こと"),
        "もの" to listOf("物", "もの"),
        "とき" to listOf("時", "とき"),
        "ところ" to listOf("所", "ところ"),
        "なまえ" to listOf("名前"),
        "ことば" to listOf("言葉"),
        "かんじ" to listOf("漢字"),
        "ひらがな" to listOf("ひらがな", "平仮名"),
        "かたかな" to listOf("カタカナ", "片仮名"),
        "ろーまじ" to listOf("ローマ字"),
        "もじ" to listOf("文字"),
        "ぶんしょう" to listOf("文章"),
        "いみ" to listOf("意味"),
        "しつもん" to listOf("質問"),
        "こたえ" to listOf("答え"),
        "もんだい" to listOf("問題"),
        "りゆう" to listOf("理由"),
        "ほうほう" to listOf("方法"),
        "けっか" to listOf("結果"),
        "よてい" to listOf("予定"),
        "やくそく" to listOf("約束"),
        "しごと" to listOf("仕事"),
        "べんきょう" to listOf("勉強"),
        "れんしゅう" to listOf("練習"),
        "しけん" to listOf("試験"),
        "かいぎ" to listOf("会議"),
        "れんらく" to listOf("連絡"),
        "でんわ" to listOf("電話"),
        "でんしゃ" to listOf("電車"),
        "くるま" to listOf("車"),
        "じてんしゃ" to listOf("自転車"),
        "ひこうき" to listOf("飛行機"),
        "おかね" to listOf("お金"),
        "てんき" to listOf("天気"),
        "あめ" to listOf("雨"),
        "ゆき" to listOf("雪"),
        "かぜ" to listOf("風"),
        "そら" to listOf("空"),
        "うみ" to listOf("海"),
        "やま" to listOf("山"),
        "かわ" to listOf("川"),
        "はな" to listOf("花"),
        "き" to listOf("木", "気"),
        "みず" to listOf("水"),
        "おちゃ" to listOf("お茶"),
        "ごはん" to listOf("ご飯", "ごはん"),
        "たべもの" to listOf("食べ物"),
        "のみもの" to listOf("飲み物"),
        "りょうり" to listOf("料理"),
        "ほん" to listOf("本"),
        "えいが" to listOf("映画"),
        "おんがく" to listOf("音楽"),
        "しゃしん" to listOf("写真"),
        "どうが" to listOf("動画"),
        "こころ" to listOf("心"),
        "からだ" to listOf("体", "身体"),
        "め" to listOf("目"),
        "て" to listOf("手"),
        "あし" to listOf("足"),
        "あたま" to listOf("頭"),
        "こえ" to listOf("声"),
        "ゆめ" to listOf("夢"),
        "あい" to listOf("愛"),
        "しあわせ" to listOf("幸せ"),
        "きもち" to listOf("気持ち"),

        // Computing & IME terms
        "にゅうりょく" to listOf("入力"),
        "にゅうりょくほうほう" to listOf("入力方法"),
        "へんかん" to listOf("変換"),
        "こうほ" to listOf("候補"),
        "せってい" to listOf("設定"),
        "きのう" to listOf("機能", "昨日"),
        "もでる" to listOf("モデル"),
        "じしょ" to listOf("辞書"),
        "たんご" to listOf("単語"),
        "けんさく" to listOf("検索"),
        "ほぞん" to listOf("保存"),
        "さくじょ" to listOf("削除"),
        "へんしゅう" to listOf("編集"),
        "そうしん" to listOf("送信"),
        "じゅしん" to listOf("受信"),
        "かいはつ" to listOf("開発"),
        "ぷろぐらむ" to listOf("プログラム"),
        "こーど" to listOf("コード"),
        "ばぐ" to listOf("バグ"),
        "しゅうせい" to listOf("修正"),
        "こうしん" to listOf("更新"),
        "がめん" to listOf("画面"),
        "ぼたん" to listOf("ボタン"),

        // Katakana loanwords
        "ぱそこん" to listOf("パソコン"),
        "すまほ" to listOf("スマホ"),
        "あぷり" to listOf("アプリ"),
        "げーむ" to listOf("ゲーム"),
        "あにめ" to listOf("アニメ"),
        "まんが" to listOf("漫画", "マンガ"),
        "こーひー" to listOf("コーヒー"),
        "らーめん" to listOf("ラーメン"),
        "すし" to listOf("寿司", "すし"),
        "かれー" to listOf("カレー"),
        "ぱん" to listOf("パン"),
        "けーき" to listOf("ケーキ"),
        "ほてる" to listOf("ホテル"),
        "れすとらん" to listOf("レストラン"),
        "こんびに" to listOf("コンビニ"),
        "いんたーねっと" to listOf("インターネット"),
        "めーる" to listOf("メール"),
        "めっせーじ" to listOf("メッセージ"),
        "きーぼーど" to listOf("キーボード"),
        "てすと" to listOf("テスト"),
        "でーた" to listOf("データ"),
        "ふぁいる" to listOf("ファイル"),
        "しすてむ" to listOf("システム"),
        "さーばー" to listOf("サーバー"),
        "あんどろいど" to listOf("Android", "アンドロイド"),

        // Common verbs & adjectives
        "する" to listOf("する"),
        "します" to listOf("します"),
        "した" to listOf("した"),
        "できる" to listOf("できる", "出来る"),
        "できます" to listOf("できます", "出来ます"),
        "いく" to listOf("行く"),
        "いきます" to listOf("行きます"),
        "くる" to listOf("来る"),
        "きます" to listOf("来ます"),
        "かえる" to listOf("帰る"),
        "みる" to listOf("見る"),
        "みます" to listOf("見ます"),
        "きく" to listOf("聞く", "聴く"),
        "いう" to listOf("言う"),
        "はなす" to listOf("話す"),
        "よむ" to listOf("読む"),
        "かく" to listOf("書く"),
        "たべる" to listOf("食べる"),
        "のむ" to listOf("飲む"),
        "かう" to listOf("買う"),
        "つかう" to listOf("使う"),
        "つくる" to listOf("作る"),
        "しる" to listOf("知る"),
        "おもう" to listOf("思う"),
        "かんがえる" to listOf("考える"),
        "わかる" to listOf("分かる", "わかる"),
        "ある" to listOf("ある", "有る"),
        "いる" to listOf("いる", "居る"),
        "なる" to listOf("なる"),
        "もつ" to listOf("持つ"),
        "まつ" to listOf("待つ"),
        "あう" to listOf("会う"),
        "あそぶ" to listOf("遊ぶ"),
        "ねる" to listOf("寝る"),
        "おきる" to listOf("起きる"),
        "はたらく" to listOf("働く"),
        "やすむ" to listOf("休む"),
        "すき" to listOf("好き"),
        "だいすき" to listOf("大好き"),
        "きらい" to listOf("嫌い"),
        "いい" to listOf("いい", "良い"),
        "よい" to listOf("良い"),
        "わるい" to listOf("悪い"),
        "おおきい" to listOf("大きい"),
        "ちいさい" to listOf("小さい"),
        "あたらしい" to listOf("新しい"),
        "ふるい" to listOf("古い"),
        "たかい" to listOf("高い"),
        "やすい" to listOf("安い"),
        "はやい" to listOf("早い", "速い"),
        "おそい" to listOf("遅い"),
        "ながい" to listOf("長い"),
        "みじかい" to listOf("短い"),
        "おおい" to listOf("多い"),
        "すくない" to listOf("少ない"),
        "たのしい" to listOf("楽しい"),
        "うれしい" to listOf("嬉しい"),
        "かなしい" to listOf("悲しい"),
        "むずかしい" to listOf("難しい"),
        "やさしい" to listOf("優しい", "易しい"),
        "おいしい" to listOf("美味しい", "おいしい"),
        "きれい" to listOf("綺麗", "きれい"),
        "げんき" to listOf("元気"),
        "ひつよう" to listOf("必要"),
        "たいせつ" to listOf("大切"),
        "べんり" to listOf("便利"),
        "かんたん" to listOf("簡単"),
        "すごい" to listOf("すごい", "凄い"),
        "かわいい" to listOf("可愛い", "かわいい"),
        "かっこいい" to listOf("かっこいい", "格好いい"),
        "あつい" to listOf("暑い", "熱い"),
        "さむい" to listOf("寒い"),
        "すずしい" to listOf("涼しい"),
        "あたたかい" to listOf("暖かい", "温かい"),
        "いそがしい" to listOf("忙しい"),

        // Numbers
        "いち" to listOf("一", "1"),
        "に" to listOf("二", "2", "に"),
        "さん" to listOf("三", "3"),
        "よん" to listOf("四", "4"),
        "し" to listOf("四", "市", "死"),
        "ご" to listOf("五", "5", "語"),
        "ろく" to listOf("六", "6"),
        "なな" to listOf("七", "7"),
        "はち" to listOf("八", "8"),
        "きゅう" to listOf("九", "9"),
        "じゅう" to listOf("十", "10"),
        "ひゃく" to listOf("百", "100"),
        "せん" to listOf("千", "1000"),
        "まん" to listOf("万")
    )

    private val LEXICON_KEYS: List<String> = LEXICON.keys.toList()

    @Volatile
    private var mozcDict: Map<String, String> = emptyMap()

    @Volatile
    private var mozcSortedKeys: List<String> = emptyList()

    private val dictLoaded = AtomicBoolean(false)
    private val dictLoadLock = Any()

    /**
     * Loads the bundled 50,000-reading Mozc BSD-3-Clause Kana -> Kanji dictionary
     * from `assets/dict/ja_kanji_dict.tsv` once into memory (~20ms, O(1) lookup).
     */
    fun ensureDictionaryLoaded(context: Context) {
        if (dictLoaded.get()) return
        synchronized(dictLoadLock) {
            if (dictLoaded.get()) return
            runCatching {
                val map = HashMap<String, String>(65536)
                val keys = ArrayList<String>(52000)
                context.assets.open("dict/ja_kanji_dict.tsv").use { stream ->
                    BufferedReader(InputStreamReader(stream, Charsets.UTF_8), 32 * 1024).use { br ->
                        while (true) {
                            val line = br.readLine() ?: break
                            val tab = line.indexOf('\t')
                            if (tab <= 0 || tab >= line.length - 1) continue
                            val reading = line.substring(0, tab)
                            val cands = line.substring(tab + 1)
                            map[reading] = cands
                            keys.add(reading)
                        }
                    }
                }
                mozcDict = map
                mozcSortedKeys = keys
                dictLoaded.set(true)
            }
        }
    }

    internal fun loadDictionaryFromLinesForTest(lines: List<String>) {
        synchronized(dictLoadLock) {
            val map = HashMap<String, String>(lines.size * 2)
            val keys = ArrayList<String>(lines.size)
            for (line in lines) {
                val tab = line.indexOf('\t')
                if (tab <= 0 || tab >= line.length - 1) continue
                val reading = line.substring(0, tab)
                val cands = line.substring(tab + 1)
                map[reading] = cands
                keys.add(reading)
            }
            keys.sort()
            mozcDict = map
            mozcSortedKeys = keys
            dictLoaded.set(true)
        }
    }

    private fun lookupExactEntries(reading: String): List<String> {
        val core = LEXICON[reading]
        val mozcRaw = mozcDict[reading]
        if (core == null && mozcRaw == null) return emptyList()
        if (mozcRaw == null) return core!!
        val mozcList = mozcRaw.split('|')
        if (core == null) return mozcList
        val merged = ArrayList<String>(core.size + mozcList.size)
        val seen = HashSet<String>(core.size + mozcList.size)
        for (w in core) {
            if (seen.add(w)) merged.add(w)
        }
        for (w in mozcList) {
            if (w.isNotEmpty() && seen.add(w)) merged.add(w)
        }
        return merged
    }

    private fun lookupBestKanjiSurface(reading: String): String? {
        val core = LEXICON[reading]
        if (!core.isNullOrEmpty()) {
            return if (core[0] != reading) core[0] else null
        }
        val mozcRaw = mozcDict[reading] ?: return null
        val pipe = mozcRaw.indexOf('|')
        val first = if (pipe > 0) mozcRaw.substring(0, pipe) else mozcRaw
        return if (first.isNotEmpty() && first != reading) first else null
    }

    fun hiraganaToKatakana(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            val code = ch.code
            if (code in 0x3041..0x3096) {
                sb.append((code + 0x60).toChar())
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun convertRomajiToKana(rawInput: String): RomajiConversionResult {
        val s = rawInput.lowercase(Locale.ROOT)
        val sb = StringBuilder(s.length)
        var i = 0

        while (i < s.length) {
            val afterDoubleN = s.getOrNull(i + 2)
            if (s.startsWith("nn", i) && afterDoubleN != 'n' && afterDoubleN in VOWELS_AND_Y_N) {
                sb.append('ん')
                i += 1
                continue
            }
            if (i + 1 < s.length && s[i] == s[i + 1] && s[i] in DOUBLE_CONSONANTS) {
                sb.append('っ')
                i += 1
                continue
            }

            var matched = false
            for (len in 4 downTo 1) {
                if (i + len <= s.length) {
                    val sub = s.substring(i, i + len)
                    val mapped = ROMAJI_TABLE[sub]
                    if (mapped != null) {
                        sb.append(mapped)
                        i += len
                        matched = true
                        break
                    }
                }
            }
            if (matched) continue

            if (s[i] == 'n' && i + 1 < s.length && s[i + 1] !in VOWELS_AND_Y_N) {
                sb.append('ん')
                i += 1
                continue
            }

            sb.append(s[i])
            i += 1
        }

        val kana = sb.toString()
        val finalized = if (kana.endsWith("n")) "${kana.dropLast(1)}ん" else kana
        return RomajiConversionResult(
            hiragana = kana,
            katakana = hiraganaToKatakana(finalized),
            preedit = kana,
            finalizedHiragana = finalized
        )
    }

    private fun convertClauseLongestMatch(hiragana: String): String? {
        if (hiragana.length < 2) return null
        var pos = 0
        val out = StringBuilder(hiragana.length)
        var convertedAny = false

        while (pos < hiragana.length) {
            var bestLen = 0
            var bestWord = ""
            val maxLen = minOf(12, hiragana.length - pos)
            for (len in maxLen downTo 2) {
                val sub = hiragana.substring(pos, pos + len)
                val best = lookupBestKanjiSurface(sub)
                if (best != null) {
                    bestLen = len
                    bestWord = best
                    break
                }
            }
            if (bestLen > 0) {
                out.append(bestWord)
                pos += bestLen
                convertedAny = true
            } else {
                out.append(hiragana[pos])
                pos += 1
            }
        }
        val built = out.toString()
        return if (convertedAny && built != hiragana) built else null
    }

    fun queryCandidates(rawInput: String, limit: Int = 32): List<RichCandidate> {
        val clean = rawInput.trim()
        if (clean.isEmpty()) return emptyList()

        val conv = convertRomajiToKana(clean)
        val reading = conv.finalizedHiragana
        val katakana = conv.katakana

        val seen = HashSet<String>(limit * 2)
        val results = ArrayList<RichCandidate>(limit)
        fun push(text: String, comment: String, score: Double, source: String) {
            if (text.isEmpty() || !seen.add(text)) return
            results.add(
                RichCandidate(
                    id = "ja_${results.size}_$text",
                    text = text,
                    comment = comment,
                    score = score,
                    source = source,
                    consumedSyllables = 1
                )
            )
        }

        val exact = lookupExactEntries(reading)
        if (exact.isNotEmpty()) {
            exact.forEachIndexed { idx, word ->
                push(word, if (word == reading) "ひらがな" else reading, 200.0 - idx * 4.0, "japanese_lexicon")
            }
        } else {
            convertClauseLongestMatch(reading)?.let { clause ->
                push(clause, "漢字変換", 190.0, "japanese_clause")
            }
        }

        push(reading, "ひらがな", 160.0, "japanese_kana")
        if (katakana != reading) {
            push(katakana, "カタカナ", 150.0, "japanese_kana")
        }

        if (reading.length >= 2 && results.size < limit) {
            val corePrefixes = ArrayList<Pair<String, String>>()
            for (key in LEXICON_KEYS) {
                if (key.length > reading.length && key.startsWith(reading)) {
                    val first = LEXICON[key]?.firstOrNull()
                    if (first != null) {
                        corePrefixes.add(key to first)
                    }
                }
            }
            corePrefixes.sortBy { it.first.length }
            for ((idx, pair) in corePrefixes.withIndex()) {
                if (results.size >= limit - 1) break
                push(pair.second, pair.first, 130.0 - idx * 2.0, "japanese_prefix")
            }

            val sortedKeys = mozcSortedKeys
            if (sortedKeys.isNotEmpty() && results.size < limit - 1) {
                val rawIdx = sortedKeys.binarySearch(reading)
                var idx = if (rawIdx >= 0) rawIdx + 1 else -(rawIdx + 1)
                var added = 0
                while (idx < sortedKeys.size && results.size < limit - 1 && added < 16) {
                    val key = sortedKeys[idx]
                    if (!key.startsWith(reading)) break
                    val rawVal = mozcDict[key]
                    if (rawVal != null) {
                        val pipe = rawVal.indexOf('|')
                        val first = if (pipe > 0) rawVal.substring(0, pipe) else rawVal
                        if (first.isNotEmpty()) {
                            push(first, key, 110.0 - added * 2.0, "japanese_prefix")
                            added++
                        }
                    }
                    idx++
                }
            }
        }

        push(clean, "Romaji", 40.0, "japanese_raw")
        return results.take(limit)
    }
}
