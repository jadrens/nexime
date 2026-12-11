package dev.nexime.ime

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.Looper
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import org.json.JSONObject

/**
 * High-speed Phase-0 (< 2ms) synchronous lexicon engine backed by:
 * 1. `rime_base_words.sqlite` (`365,755` normative Rime words + `char_pinyin`)
 * 2. `single_chars.json` (`51,855` 8105/41448 single characters + Wubi/Moqi/Flypy/Zrm aux codes)
 * 3. `custom_phrases.json` (`u->是`, `v->这`, `w->我`, `d->的`, etc.)
 * 4. K-Best (`K=4`) Syllable-DAG Sentence Composer (`viyuruhe -> 至于如何`, `yij;xplmwjle -> 已经训练完了`)
 *    with odd-keystroke trailing-initial lookahead (`bzj -> 北京`, `viyuruh -> 至于如何`)
 * 5. Fuzzy Pinyin fallback (`z↔zh`, `c↔ch`, `s↔sh`, `an↔ang`, `en↔eng`, `in↔ing`, `l↔n`) &
 *    Rime-ice subtle typo reminder comments (`按步就班 -> → 按部就班`)
 * 6. Rime shortcuts (`date`/`rq`, `time`/`sj`, `week`/`xq`, `R1234.56` RMB, `U4e2d` Unicode)
 */
class AndroidPhaseZeroLexicon(
    internal val sqliteFile: File?,
    private val singleCharsFile: File? = null,
    private val customPhrasesFile: File? = null
) {

    private val dbLock = Any()
    private var db: SQLiteDatabase? = null
    @Volatile
    internal var closed: Boolean = false
    private var dbOpenedLength: Long = -1L
    private var dbOpenedMtime: Long = -1L
    private var lastStatCheckNano: Long = 0L

    @Volatile
    internal var hasBaseWordsTable: Boolean = false

    @Volatile
    internal var hasCharPinyinTable: Boolean = false

    @Volatile
    internal var hasCharStrokesTable: Boolean = false

    @Volatile
    internal var hasCharTonesTable: Boolean = false

    @Volatile
    internal var hasRadicalChaiziTable: Boolean = false

    @Volatile
    internal var exactTableName: String? = null

    @Volatile
    internal var singleCharsBySyl: Map<String, List<SingleCharEntry>> = emptyMap()

    @Volatile
    internal var charToSyllables: Map<String, Set<String>> = emptyMap()

    @Volatile
    internal var initialTopChars: Map<String, List<SingleCharEntry>> = emptyMap()

    @Volatile
    internal var bestAuxByChar: Map<String, SingleCharEntry> = emptyMap()

    @Volatile
    internal var customPhrases: Map<String, List<String>> = emptyMap()

    internal data class T9IndexEntry(
        val word: String,
        val weight: Double,
        val syls: List<String> = emptyList()
    )

    internal data class WordRow(val word: String, val weight: Long, val syls: String)
    @Volatile
    internal var jianpinIndex: Map<String, List<Pair<String, Double>>> = emptyMap()

    @Volatile
    internal var t9WordIndex: Map<String, List<T9IndexEntry>> = emptyMap()

    @Volatile
    internal var singleCharsLoaded: Boolean = false

    @Volatile
    internal var charPinyinLoaded: Boolean = false

    @Volatile
    private var customPhrasesLoaded: Boolean = false

    @Volatile
    internal var jianpinAndT9Loaded: Boolean = false

    @Volatile
    internal var toneAndStrokeLoaded: Boolean = false

    internal val toneReadingsCache = ConcurrentHashMap<String, String>()
    internal val strokeCountCache = ConcurrentHashMap<String, Int>()

    private val jsonReloadInFlight = AtomicBoolean(false)
    private val openDbInFlight = AtomicBoolean(false)

    internal val spanCache = object : LinkedHashMap<String, List<WordRow>>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<WordRow>>?): Boolean {
            return size > SPAN_CACHE_MAX
        }
    }

    private val loaderExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nexime-phase0-loader").apply { isDaemon = true }
    }

    internal val bootstrapDict: Map<String, List<Pair<String, String>>> = mapOf(
        "nihao" to listOf("你好" to "lexicon_exact", "拟好" to "lexicon_exact"),
        "beijing" to listOf("北京" to "lexicon_exact", "背景" to "lexicon_exact"),
        "yijingxunlianwanle" to listOf("已经训练完了" to "qwen_daemon"),
        "yijing" to listOf("已经" to "lexicon_exact", "意境" to "lexicon_exact", "一经" to "lexicon_exact"),
        "xunlian" to listOf("训练" to "lexicon_exact"),
        "wanle" to listOf("完了" to "lexicon_exact", "玩了" to "lexicon_exact"),
        "zhiyuruhe" to listOf("至于如何" to "lexicon_exact"),
        "zhiyu" to listOf("至于" to "lexicon_exact", "治愈" to "lexicon_exact"),
        "ruhe" to listOf("如何" to "lexicon_exact"),
        "xiangfengzhinai" to listOf("香风智乃" to "lexicon_acg"),
        "jintiantianqizhenhao" to listOf("今天天气真好" to "lexicon_exact"),
        "shuangpin" to listOf("双拼" to "lexicon_exact"),
        "ceshi" to listOf("测试" to "lexicon_exact", "侧室" to "lexicon_exact"),
        "xian" to listOf("西安" to "lexicon_exact")
    )

    companion object {
        private const val SPAN_CACHE_MAX = 256
        internal const val DAG_STEP_PENALTY = 2.8
        private const val FILE_CHECK_INTERVAL_NS = 1_500_000_000L
        private const val INITIAL_TOP_CHAR_CAP = 120
        private val JQXY_UMLAUT_REGEX = Regex("([jqxy])v")
        private val NON_LOWER_ALPHA_REGEX = Regex("[^a-z]")

        internal fun normalizeSyllableKey(raw: String): String {
            if (raw.isEmpty()) return ""
            return raw.trim()
                .lowercase(Locale.ROOT)
                .replace("u:", "v")
                .replace("ü", "v")
                .replace(JQXY_UMLAUT_REGEX, "$1u")
                .replace("lue", "lve")
                .replace("nue", "nve")
                .replace(NON_LOWER_ALPHA_REGEX, "")
        }

        internal fun hasBrokenSurrogate(s: String): Boolean {
            var i = 0
            while (i < s.length) {
                val ch = s[i]
                if (ch.isHighSurrogate()) {
                    if (i + 1 >= s.length || !s[i + 1].isLowSurrogate()) return true
                    i += 2
                } else if (ch.isLowSurrogate()) {
                    return true
                } else {
                    i++
                }
            }
            return false
        }

        internal fun isValidSingleCodePoint(s: String): Boolean {
            if (s.isEmpty() || s.length > 2) return false
            if (s.length == 1) {
                val ch = s[0]
                return !ch.isSurrogate() && ch.code >= 0x20 && ch != '\uFFFD'
            }
            return Character.isHighSurrogate(s[0]) && Character.isLowSurrogate(s[1])
        }

        internal val INCOMPLETE_INITIALS: Set<String> = setOf(
            "b", "p", "m", "f",
            "d", "t", "n", "l",
            "g", "k", "h",
            "j", "q", "x",
            "r", "z", "c", "s",
            "y", "w",
            "zh", "ch", "sh"
        )

        internal val JIANPIN_ZERO_INITIALS: Set<String> = setOf("a", "e", "o")

        /**
         * Classic Chinese misspelling variants -> normative form (`@nexime/core` `corrector.ts` parity).
         * Attaches a subtle `→ $normative` comment only when a candidate matches a known typo
         * and currently has an empty comment.
         */
        internal val TYPO_CORRECTIONS: Map<String, String> = mapOf(
            "曾今" to "曾经",
            "按步就班" to "按部就班",
            "迫不急待" to "迫不及待",
            "走头无路" to "走投无路",
            "默守成规" to "墨守成规",
            "再接再励" to "再接再厉",
            "穿流不息" to "川流不息",
            "甘败下风" to "甘拜下风",
            "世外桃园" to "世外桃源",
            "金榜提名" to "金榜题名",
            "按耐" to "按捺",
            "按耐不住" to "按捺不住",
            "魔蝎座" to "摩羯座",
            "血脉喷张" to "血脉偾张",
            "一愁莫展" to "一筹莫展",
            "一诺千斤" to "一诺千金",
            "不径而走" to "不胫而走",
            "不加思索" to "不假思索",
            "不可思义" to "不可思议",
            "出奇致胜" to "出奇制胜",
            "专心至志" to "专心致志",
            "滥芋充数" to "滥竽充数",
            "烩炙人口" to "脍炙人口",
            "既往不究" to "既往不咎",
            "变本加利" to "变本加厉",
            "名列前矛" to "名列前茅",
            "谈笑风声" to "谈笑风生",
            "欢渡春节" to "欢度春节",
            "渡假" to "度假",
            "渡假村" to "度假村",
            "针贬时弊" to "针砭时弊",
            "关怀倍至" to "关怀备至",
            "相形见拙" to "相形见绌",
            "草管人命" to "草菅人命",
            "直接了当" to "直截了当",
            "悬梁刺骨" to "悬梁刺股",
            "委屈求全" to "委曲求全",
            "试目以待" to "拭目以待",
            "松驰" to "松弛",
            "寒喧" to "寒暄",
            "渲泄" to "宣泄",
            "幅射" to "辐射",
            "震憾" to "震撼",
            "震憾人心" to "震撼人心",
            "遗撼" to "遗憾",
            "报歉" to "抱歉",
            "烦燥" to "烦躁",
            "急燥" to "急躁",
            "步署" to "部署",
            "峻工" to "竣工",
            "家俱" to "家具",
            "美仑美奂" to "美轮美奂",
            "水笼头" to "水龙头",
            "名信片" to "明信片",
            "坐右铭" to "座右铭"
        )

        /**
         * Dynamic English utility tools (`date`, `time`, `week`) usable in English or mixed mode.
         */
        fun queryEnglishUtilityTools(rawInput: String): List<RichCandidate> {
            val key = rawInput.trim().lowercase(Locale.ROOT)
            val now = Date()
            return when (key) {
                "date" -> listOf(
                    RichCandidate(
                        id = "en_util_d1",
                        text = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now),
                        caption = CandidateCaption(R.string.service_date),
                        score = 228.5,
                        source = "plugin"
                    ),
                    RichCandidate(
                        id = "en_util_d2",
                        text = SimpleDateFormat("MMM d, yyyy", Locale.US).format(now),
                        caption = CandidateCaption(R.string.service_date),
                        score = 226.5,
                        source = "plugin"
                    ),
                    RichCandidate(
                        id = "en_util_d3",
                        text = SimpleDateFormat("yyyy/MM/dd", Locale.US).format(now),
                        caption = CandidateCaption(R.string.service_date),
                        score = 224.5,
                        source = "plugin"
                    )
                )
                "time" -> listOf(
                    RichCandidate(
                        id = "en_util_t1",
                        text = SimpleDateFormat("HH:mm", Locale.US).format(now),
                        caption = CandidateCaption(R.string.service_time),
                        score = 228.5,
                        source = "plugin"
                    ),
                    RichCandidate(
                        id = "en_util_t2",
                        text = SimpleDateFormat("HH:mm:ss", Locale.US).format(now),
                        caption = CandidateCaption(R.string.service_time),
                        score = 226.5,
                        source = "plugin"
                    ),
                    RichCandidate(
                        id = "en_util_t3",
                        text = SimpleDateFormat("h:mm a", Locale.US).format(now),
                        caption = CandidateCaption(R.string.service_time),
                        score = 224.5,
                        source = "plugin"
                    )
                )
                "week" -> {
                    val cal = Calendar.getInstance()
                    val fullDay = SimpleDateFormat("EEEE", Locale.US).format(now)
                    val shortDay = SimpleDateFormat("EEE", Locale.US).format(now)
                    val weekOfYear = cal.get(Calendar.WEEK_OF_YEAR)
                    listOf(
                        RichCandidate(
                            id = "en_util_w1",
                            text = fullDay,
                            caption = CandidateCaption(R.string.service_weekday),
                            score = 228.5,
                            source = "plugin"
                        ),
                        RichCandidate(
                            id = "en_util_w2",
                            text = shortDay,
                            caption = CandidateCaption(R.string.service_weekday),
                            score = 226.5,
                            source = "plugin"
                        ),
                        RichCandidate(
                            id = "en_util_w3",
                            text = "Week $weekOfYear",
                            caption = CandidateCaption(R.string.service_iso_week),
                            score = 224.5,
                            source = "plugin"
                        )
                    )
                }
                else -> emptyList()
            }
        }

        // Instant cold-start Jianpin (简拼) fallback map before the 60k SQLite index finishes building
        internal val FALLBACK_JIANPIN_MAP: Map<String, List<Pair<String, Double>>> = mapOf(
            "zg" to listOf("中国" to 990_000.0, "这个" to 860_000.0, "自己" to 810_000.0, "照顾" to 420_000.0, "整个" to 500_000.0),
            "zhg" to listOf("中国" to 990_000.0, "这个" to 860_000.0, "整个" to 500_000.0, "照顾" to 420_000.0),
            "zgr" to listOf("中国人" to 920_000.0, "这个人" to 540_000.0, "自然人" to 210_000.0),
            "zhgr" to listOf("中国人" to 920_000.0, "这个人" to 540_000.0),
            "bj" to listOf("北京" to 950_000.0, "比较" to 820_000.0, "不见" to 480_000.0, "背景" to 460_000.0, "笔记" to 430_000.0),
            "nh" to listOf("你好" to 970_000.0, "女孩" to 620_000.0, "您好" to 580_000.0, "男孩" to 560_000.0, "内涵" to 380_000.0),
            "xx" to listOf("谢谢" to 960_000.0, "学习" to 940_000.0, "消息" to 780_000.0, "信息" to 760_000.0, "休息" to 720_000.0, "学校" to 700_000.0),
            "sh" to listOf("上海" to 920_000.0, "生活" to 880_000.0, "时候" to 860_000.0, "社会" to 820_000.0, "说话" to 640_000.0),
            "zh" to listOf("之后" to 920_000.0, "最后" to 910_000.0, "最好" to 880_000.0, "正好" to 840_000.0, "中华" to 820_000.0),
            "ch" to listOf("场合" to 840_000.0, "策划" to 780_000.0, "彩虹" to 760_000.0, "词汇" to 740_000.0, "吃喝" to 720_000.0),
            "sj" to listOf("时间" to 960_000.0, "手机" to 930_000.0, "世界" to 890_000.0, "设计" to 760_000.0, "数据" to 750_000.0),
            "shj" to listOf("时间" to 960_000.0, "手机" to 930_000.0, "世界" to 890_000.0, "数据" to 750_000.0),
            "rq" to listOf("日期" to 900_000.0, "热情" to 620_000.0, "人群" to 520_000.0, "日前" to 480_000.0),
            "xq" to listOf("星期" to 900_000.0, "心情" to 780_000.0, "需求" to 740_000.0, "兴趣" to 720_000.0, "小区" to 660_000.0),
            "wm" to listOf("我们" to 990_000.0, "外卖" to 680_000.0, "完美" to 640_000.0, "文明" to 540_000.0),
            "nm" to listOf("你们" to 940_000.0, "那么" to 880_000.0, "柠檬" to 420_000.0),
            "tm" to listOf("他们" to 940_000.0, "她们" to 820_000.0, "它们" to 760_000.0, "题目" to 620_000.0),
            "sm" to listOf("什么" to 970_000.0, "生命" to 720_000.0, "说明" to 680_000.0, "上面" to 650_000.0),
            "shm" to listOf("什么" to 970_000.0, "生命" to 720_000.0, "上面" to 650_000.0),
            "ky" to listOf("可以" to 970_000.0, "科研" to 540_000.0, "开业" to 460_000.0, "开源" to 510_000.0),
            "my" to listOf("没有" to 970_000.0, "满意" to 640_000.0, "美元" to 580_000.0, "每月" to 480_000.0),
            "zd" to listOf("知道" to 950_000.0, "找到" to 780_000.0, "值得" to 740_000.0, "重点" to 710_000.0, "自动" to 690_000.0),
            "zhd" to listOf("知道" to 950_000.0, "找到" to 780_000.0, "值得" to 740_000.0, "重点" to 710_000.0),
            "jt" to listOf("今天" to 960_000.0, "家庭" to 780_000.0, "具体" to 760_000.0, "交通" to 720_000.0, "集团" to 680_000.0),
            "mt" to listOf("明天" to 940_000.0, "每天" to 820_000.0, "媒体" to 700_000.0),
            "zt" to listOf("昨天" to 900_000.0, "状态" to 820_000.0, "主题" to 740_000.0, "整体" to 720_000.0),
            "gz" to listOf("工作" to 960_000.0, "广州" to 860_000.0, "关注" to 840_000.0, "工资" to 720_000.0),
            "wt" to listOf("问题" to 960_000.0, "舞台" to 620_000.0, "物体" to 540_000.0),
            "py" to listOf("朋友" to 950_000.0, "拼音" to 860_000.0, "培养" to 680_000.0, "便宜" to 640_000.0),
            "dn" to listOf("电脑" to 900_000.0, "当年" to 620_000.0, "大脑" to 600_000.0),
            "srf" to listOf("输入法" to 920_000.0),
            "shrf" to listOf("输入法" to 920_000.0),
            "sp" to listOf("视频" to 930_000.0, "双拼" to 840_000.0, "商品" to 780_000.0, "水平" to 760_000.0),
            "qp" to listOf("全拼" to 820_000.0, "全屏" to 740_000.0, "切片" to 580_000.0),
            "wx" to listOf("微信" to 950_000.0, "文学" to 640_000.0, "无限" to 620_000.0, "危险" to 600_000.0),
            "xh" to listOf("喜欢" to 940_000.0, "型号" to 620_000.0, "信号" to 610_000.0),
            "yw" to listOf("因为" to 940_000.0, "英文" to 820_000.0, "以为" to 780_000.0, "业务" to 740_000.0),
            "sy" to listOf("所以" to 950_000.0, "使用" to 880_000.0, "所有" to 860_000.0, "声音" to 720_000.0),
            "ds" to listOf("但是" to 950_000.0, "电视" to 780_000.0, "都是" to 840_000.0, "大事" to 620_000.0),
            "rg" to listOf("如果" to 950_000.0, "人工" to 760_000.0),
            "rgzn" to listOf("人工智能" to 920_000.0),
            "yj" to listOf("已经" to 950_000.0, "研究" to 820_000.0, "意见" to 760_000.0, "眼睛" to 720_000.0),
            "dj" to listOf("大家" to 940_000.0, "点击" to 760_000.0, "等级" to 660_000.0),
            "zj" to listOf("自己" to 950_000.0, "最近" to 880_000.0, "直接" to 840_000.0, "总结" to 760_000.0),
            "xz" to listOf("现在" to 950_000.0, "选择" to 860_000.0, "下载" to 840_000.0, "校长" to 640_000.0),
            "sz" to listOf("深圳" to 920_000.0, "设置" to 880_000.0, "数字" to 780_000.0, "苏州" to 760_000.0),
            "hz" to listOf("杭州" to 900_000.0, "合作" to 840_000.0, "孩子" to 820_000.0, "汉字" to 760_000.0),
            "zm" to listOf("怎么" to 950_000.0, "证明" to 720_000.0, "周末" to 780_000.0),
            "wsm" to listOf("为什么" to 940_000.0),
            "zmy" to listOf("怎么样" to 930_000.0),
            "dbq" to listOf("对不起" to 920_000.0),
            "mgx" to listOf("没关系" to 910_000.0),
            "bkq" to listOf("不客气" to 900_000.0),
            "srkl" to listOf("生日快乐" to 920_000.0),
            "xnkl" to listOf("新年快乐" to 920_000.0),
            "bhys" to listOf("不好意思" to 910_000.0),
            "fcgx" to listOf("非常感谢" to 900_000.0),
            "xxsc" to listOf("心想事成" to 920_000.0),
            "wsry" to listOf("万事如意" to 920_000.0),
            "yffs" to listOf("一帆风顺" to 900_000.0),
            "gs" to listOf("公司" to 920_000.0, "告诉" to 860_000.0, "故事" to 780_000.0),
            "ls" to listOf("老师" to 920_000.0, "历史" to 820_000.0, "临时" to 680_000.0),
            "tx" to listOf("同学" to 900_000.0, "提醒" to 780_000.0, "腾讯" to 760_000.0),
            "xt" to listOf("系统" to 920_000.0, "相同" to 760_000.0, "协调" to 660_000.0),
            "rj" to listOf("软件" to 910_000.0, "日记" to 680_000.0, "人均" to 620_000.0),
            "cs" to listOf("测试" to 900_000.0, "城市" to 860_000.0, "次数" to 740_000.0),
            "kx" to listOf("开心" to 910_000.0, "科学" to 860_000.0, "可行" to 720_000.0),
            "kl" to listOf("快乐" to 900_000.0, "考虑" to 820_000.0, "可能" to 740_000.0),
            "tq" to listOf("天气" to 910_000.0, "提前" to 820_000.0, "同期" to 620_000.0),
            "cf" to listOf("吃饭" to 910_000.0, "出发" to 820_000.0, "充分" to 740_000.0),
            "hj" to listOf("回家" to 900_000.0, "环境" to 860_000.0, "合计" to 680_000.0),
            "sb" to listOf("上班" to 880_000.0, "设备" to 860_000.0, "失败" to 820_000.0),
            "xb" to listOf("下班" to 880_000.0, "新版" to 760_000.0, "相比" to 740_000.0)
        )

        // Instant cold-start T9 digit -> words fallback before the 80k SQLite T9 index finishes building
        internal val FALLBACK_T9_WORDS: Map<String, List<T9IndexEntry>> = mapOf(
            "64426" to listOf(
                T9IndexEntry("你好", 980_000.0, listOf("ni", "hao")),
                T9IndexEntry("拟好", 120_000.0, listOf("ni", "hao"))
            ),
            "94664486" to listOf(T9IndexEntry("中国", 990_000.0, listOf("zhong", "guo"))),
            "2345464" to listOf(
                T9IndexEntry("北京", 960_000.0, listOf("bei", "jing")),
                T9IndexEntry("背景", 460_000.0, listOf("bei", "jing"))
            ),
            "943943" to listOf(T9IndexEntry("谢谢", 970_000.0, listOf("xie", "xie"))),
            "96636" to listOf(T9IndexEntry("我们", 980_000.0, listOf("wo", "men"))),
            "64636" to listOf(T9IndexEntry("你们", 940_000.0, listOf("ni", "men"))),
            "82636" to listOf(T9IndexEntry("他们", 940_000.0, listOf("ta", "men"))),
            "743663" to listOf(T9IndexEntry("什么", 970_000.0, listOf("shen", "me"))),
            "634968" to listOf(T9IndexEntry("没有", 970_000.0, listOf("mei", "you"))),
            "5394" to listOf(T9IndexEntry("可以", 970_000.0, listOf("ke", "yi"))),
            "94343" to listOf(T9IndexEntry("这个", 950_000.0, listOf("zhe", "ge"))),
            "944326" to listOf(T9IndexEntry("知道", 950_000.0, listOf("zhi", "dao"))),
            "74264424" to listOf(T9IndexEntry("上海", 930_000.0, listOf("shang", "hai"))),
            "5468426" to listOf(T9IndexEntry("今天", 950_000.0, listOf("jin", "tian"))),
            "64648426" to listOf(T9IndexEntry("明天", 930_000.0, listOf("ming", "tian"))),
            "7445426" to listOf(T9IndexEntry("时间", 960_000.0, listOf("shi", "jian"))),
            "746854" to listOf(T9IndexEntry("手机", 940_000.0, listOf("shou", "ji"))),
            "4664986" to listOf(T9IndexEntry("工作", 950_000.0, listOf("gong", "zuo"))),
            "98394" to listOf(T9IndexEntry("学习", 950_000.0, listOf("xue", "xi"))),
            "93684" to listOf(T9IndexEntry("问题", 950_000.0, listOf("wen", "ti"))),
            "7364968" to listOf(T9IndexEntry("朋友", 940_000.0, listOf("peng", "you"))),
            "94" to listOf(
                T9IndexEntry("一", 990_000.0, listOf("yi")),
                T9IndexEntry("中", 960_000.0, listOf("zh")),
                T9IndexEntry("在", 950_000.0, listOf("zh")),
                T9IndexEntry("这", 940_000.0, listOf("zh")),
                T9IndexEntry("着", 910_000.0, listOf("zh")),
                T9IndexEntry("西", 840_000.0, listOf("xi")),
                T9IndexEntry("字", 820_000.0, listOf("zi"))
            )
        )
    }

    init {
        loaderExecutor.execute {
            // Open SQLite (~1ms) ahead of parsing ~2.2MB single_chars.json so early keystrokes
            // never block on JSON parsing or perform cold SQLite open on the Main thread.
            acquireDbReference(triggerAsyncReload = false)?.let { opened ->
                runCatching { opened.releaseReference() }
            }
            loadCustomPhrases()
            loadSingleChars()
            loadJianpinAndT9Indices()
            loadToneAndStrokeCaches()
        }
    }

    internal fun isClosed(): Boolean = closed

    internal fun isOnMainThread(): Boolean {
        return runCatching {
            val main = Looper.getMainLooper()
            main != null && Looper.myLooper() === main
        }.getOrDefault(false)
    }

    private fun openDbAsync() {
        if (isClosed()) return
        if (!openDbInFlight.compareAndSet(false, true)) return
        val scheduled = runCatching {
            loaderExecutor.execute {
                try {
                    if (!isClosed()) {
                        acquireDbReference(triggerAsyncReload = true)?.let { opened ->
                            runCatching { opened.releaseReference() }
                        }
                    }
                } finally {
                    openDbInFlight.set(false)
                }
            }
            true
        }.getOrDefault(false)
        if (!scheduled) {
            openDbInFlight.set(false)
        }
    }

    private fun splitCsv(s: String): List<String> {
        if (s.isEmpty()) return emptyList()
        val out = ArrayList<String>(2)
        for (part in s.split(',')) {
            val trimmed = part.trim().lowercase(Locale.ROOT)
            if (trimmed.isNotEmpty() && trimmed !in out) {
                out.add(trimmed)
            }
        }
        return out
    }

    private fun mergeUniqueCodes(primary: List<String>, secondary: List<String>): List<String> {
        if (secondary.isEmpty()) return primary
        if (primary.isEmpty()) return secondary
        val merged = ArrayList<String>(primary.size + secondary.size)
        merged.addAll(primary)
        for (c in secondary) {
            if (c !in merged) merged.add(c)
        }
        return merged
    }

    private fun loadCustomPhrases() {
        if (isClosed() || Thread.currentThread().isInterrupted) return
        val f = customPhrasesFile ?: return
        val exists = runCatching { f.exists() && f.isFile && f.length() > 0L }.getOrDefault(false)
        if (!exists) return
        runCatching {
            val root = JSONObject(f.readText(Charsets.UTF_8))
            val map = HashMap<String, List<String>>(root.length())
            val keys = root.keys()
            while (keys.hasNext()) {
                if (isClosed() || Thread.currentThread().isInterrupted) return
                val k = keys.next()
                val arr = root.optJSONArray(k) ?: continue
                val list = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val w = arr.optString(i)
                    if (w.isNotEmpty()) list.add(w)
                }
                if (list.isNotEmpty()) map[k.lowercase(Locale.ROOT)] = list
            }
            customPhrases = map
            customPhrasesLoaded = true
        }
    }

    private fun initialBucketKey(syl: String): String {
        if (syl.isEmpty()) return ""
        return if (syl.startsWith("zh") || syl.startsWith("ch") || syl.startsWith("sh")) {
            syl.substring(0, 2)
        } else {
            syl.substring(0, 1)
        }
    }

    private fun appendCharPinyinRow(
        rawCh: String,
        readings: String,
        bySyl: HashMap<String, ArrayList<SingleCharEntry>>,
        bySylSeen: HashMap<String, HashSet<String>>,
        byChar: HashMap<String, SingleCharEntry>,
        byInitTmp: HashMap<String, ArrayList<SingleCharEntry>>
    ) {
        val ch = rawCh.trim()
        if (!isValidSingleCodePoint(ch) || readings.isEmpty()) return
        val existingAux = byChar[ch]
        val tokens = readings.trim().split(' ', ',', '/', '|', ';', '\t')
        var prevSyl = ""
        for (rawTok in tokens) {
            val syl = normalizeSyllableKey(rawTok)
            if (syl.isEmpty() || syl == prevSyl) continue
            prevSyl = syl
            val seen = bySylSeen.getOrPut(syl) { HashSet() }
            if (!seen.add(ch)) continue
            val entry = SingleCharEntry(
                ch = ch,
                weight = 0.1,
                wb = existingAux?.wb.orEmpty(),
                moqi = existingAux?.moqi.orEmpty(),
                flypy = existingAux?.flypy.orEmpty(),
                zrm = existingAux?.zrm.orEmpty()
            )
            bySyl.getOrPut(syl) { ArrayList() }.add(entry)
            if (existingAux == null && !byChar.containsKey(ch)) {
                byChar[ch] = entry
            }
            val initKey = initialBucketKey(syl)
            if (initKey.isNotEmpty()) {
                byInitTmp.getOrPut(initKey) { ArrayList() }.add(entry)
            }
        }
    }

    private fun buildInitialTopMap(
        byInitTmp: HashMap<String, ArrayList<SingleCharEntry>>
    ): HashMap<String, List<SingleCharEntry>> {
        val byInit = HashMap<String, List<SingleCharEntry>>(byInitTmp.size)
        for ((initKey, list) in byInitTmp) {
            list.sortByDescending { it.weight }
            val dedup = ArrayList<SingleCharEntry>(min(INITIAL_TOP_CHAR_CAP, list.size))
            val seenCh = HashSet<String>(min(INITIAL_TOP_CHAR_CAP * 2, list.size * 2))
            for (e in list) {
                if (seenCh.add(e.ch)) {
                    dedup.add(e)
                    if (dedup.size >= INITIAL_TOP_CHAR_CAP) break
                }
            }
            byInit[initKey] = dedup
        }
        return byInit
    }

    private fun loadSingleChars() {
        if (isClosed() || Thread.currentThread().isInterrupted) return
        val f = singleCharsFile
        val jsonExists = f != null && runCatching { f.exists() && f.isFile && f.length() > 0L }.getOrDefault(false)
        val sqlite = acquireDbReference(triggerAsyncReload = false)
        try {
            val canReadCharPinyin = sqlite != null && hasCharPinyinTable
            if (!jsonExists && !canReadCharPinyin) return

            val bySyl = HashMap<String, ArrayList<SingleCharEntry>>(460)
            val bySylSeen = HashMap<String, HashSet<String>>(460)
            val byChar = HashMap<String, SingleCharEntry>(48_000)
            val byInitTmp = HashMap<String, ArrayList<SingleCharEntry>>(32)

            var parsedJson = false
            if (jsonExists && f != null) {
                runCatching {
                    val root = JSONObject(f.readText(Charsets.UTF_8))
                    val keys = root.keys()
                    while (keys.hasNext()) {
                        if (isClosed() || Thread.currentThread().isInterrupted) return
                        val rawSyl = keys.next()
                        val syl = normalizeSyllableKey(rawSyl)
                        if (syl.isEmpty()) continue
                        val arr = root.optJSONArray(rawSyl) ?: continue
                        val entries = bySyl.getOrPut(syl) { ArrayList(arr.length()) }
                        val seen = bySylSeen.getOrPut(syl) { HashSet(arr.length() * 2) }
                        val initKey = initialBucketKey(syl)
                        for (i in 0 until arr.length()) {
                            val tuple = arr.optJSONArray(i) ?: continue
                            val ch = tuple.optString(0)
                            if (ch.isEmpty() || hasBrokenSurrogate(ch)) continue
                            val weight = tuple.optDouble(1, 0.5)
                            val wb = splitCsv(tuple.optString(2))
                            val moqi = splitCsv(tuple.optString(3))
                            val flypy = splitCsv(tuple.optString(4))
                            val zrm = splitCsv(tuple.optString(5))
                            val entry = SingleCharEntry(ch, weight, wb, moqi, flypy, zrm)

                            if (seen.add(ch)) {
                                entries.add(entry)
                                if (initKey.isNotEmpty()) {
                                    byInitTmp.getOrPut(initKey) { ArrayList() }.add(entry)
                                }
                            }

                            val prev = byChar[ch]
                            if (prev == null) {
                                byChar[ch] = entry
                            } else if (weight > prev.weight) {
                                byChar[ch] = SingleCharEntry(
                                    ch = ch,
                                    weight = weight,
                                    wb = mergeUniqueCodes(wb, prev.wb),
                                    moqi = mergeUniqueCodes(moqi, prev.moqi),
                                    flypy = mergeUniqueCodes(flypy, prev.flypy),
                                    zrm = mergeUniqueCodes(zrm, prev.zrm)
                                )
                            } else {
                                byChar[ch] = SingleCharEntry(
                                    ch = ch,
                                    weight = prev.weight,
                                    wb = mergeUniqueCodes(prev.wb, wb),
                                    moqi = mergeUniqueCodes(prev.moqi, moqi),
                                    flypy = mergeUniqueCodes(prev.flypy, flypy),
                                    zrm = mergeUniqueCodes(prev.zrm, zrm)
                                )
                            }
                        }
                    }
                    parsedJson = true
                }
            }

            // Supplement with SQLite `char_pinyin` (41,923 rows, including CJK Ext B-H chars like `𰻞`
            // and 1,376+ rare characters / 4,792+ readings missing from `single_chars.json`).
            var mergedCharPy = false
            if (canReadCharPinyin && sqlite != null) {
                runCatching {
                    sqlite.rawQuery("SELECT ch, readings FROM char_pinyin", null).use { c ->
                        while (c.moveToNext()) {
                            if (isClosed() || Thread.currentThread().isInterrupted) return
                            val ch = c.getString(0) ?: continue
                            val readings = c.getString(1) ?: continue
                            appendCharPinyinRow(ch, readings, bySyl, bySylSeen, byChar, byInitTmp)
                        }
                    }
                    mergedCharPy = true
                }
            }

            if (parsedJson || mergedCharPy) {
                val byInit = buildInitialTopMap(byInitTmp)
                val chToSyls = HashMap<String, MutableSet<String>>(byChar.size)
                for ((syl, entries) in bySyl) {
                    for (entry in entries) {
                        chToSyls.getOrPut(entry.ch) { LinkedHashSet(2) }.add(syl)
                    }
                }
                singleCharsBySyl = bySyl
                charToSyllables = chToSyls
                bestAuxByChar = byChar
                initialTopChars = byInit
                if (parsedJson) singleCharsLoaded = true
                if (mergedCharPy) charPinyinLoaded = true
            }
            if (sqlite != null && !hasCharPinyinTable) {
                charPinyinLoaded = true
            }
        } finally {
            if (sqlite != null) {
                runCatching { sqlite.releaseReference() }
            }
        }
    }

    internal fun awaitBackgroundLoadForTest(timeoutMs: Long = 5000L) {
        runCatching {
            loaderExecutor.submit { }.get(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    internal fun setT9WordIndexForTest(index: Map<String, List<T9IndexEntry>>) {
        t9WordIndex = index
        jianpinAndT9Loaded = true
    }

    internal fun putToneAndStrokeForTest(ch: String, readings: String, strokes: Int) {
        if (readings.isNotEmpty()) {
            toneReadingsCache[ch] = readings
        }
        if (strokes > 0) {
            strokeCountCache[ch] = strokes
        }
    }

    internal fun mergeExtraCharPinyinForTest(rows: Iterable<Pair<String, String>>) {
        val bySyl = HashMap<String, ArrayList<SingleCharEntry>>(singleCharsBySyl.size + 32)
        val bySylSeen = HashMap<String, HashSet<String>>(singleCharsBySyl.size + 32)
        val byChar = HashMap<String, SingleCharEntry>(bestAuxByChar.size + 128)
        byChar.putAll(bestAuxByChar)
        val byInitTmp = HashMap<String, ArrayList<SingleCharEntry>>(32)

        for ((syl, entries) in singleCharsBySyl) {
            val copy = ArrayList(entries)
            bySyl[syl] = copy
            val seen = HashSet<String>(copy.size * 2)
            val initKey = initialBucketKey(syl)
            for (e in copy) {
                seen.add(e.ch)
                if (initKey.isNotEmpty()) {
                    byInitTmp.getOrPut(initKey) { ArrayList() }.add(e)
                }
            }
            bySylSeen[syl] = seen
        }

        for ((ch, readings) in rows) {
            appendCharPinyinRow(ch, readings, bySyl, bySylSeen, byChar, byInitTmp)
        }

        val chToSyls = HashMap<String, MutableSet<String>>(byChar.size)
        for ((syl, entries) in bySyl) {
            for (entry in entries) {
                chToSyls.getOrPut(entry.ch) { LinkedHashSet(2) }.add(syl)
            }
        }
        singleCharsBySyl = bySyl
        charToSyllables = chToSyls
        bestAuxByChar = byChar
        initialTopChars = buildInitialTopMap(byInitTmp)
        charPinyinLoaded = true
    }


    internal fun lookupJianpin(abbr: String): List<Pair<String, Double>> {
        if (abbr.length !in 2..8) return emptyList()
        val live = jianpinIndex[abbr]
        if (!live.isNullOrEmpty()) return live
        return FALLBACK_JIANPIN_MAP[abbr].orEmpty()
    }

    internal fun lookupT9Words(digits: String): List<T9IndexEntry> {
        if (digits.isEmpty()) return emptyList()
        val live = t9WordIndex[digits]
        if (!live.isNullOrEmpty()) return live
        return FALLBACK_T9_WORDS[digits].orEmpty()
    }

    internal fun lookupSingleCharPool(rawSyl: String): List<SingleCharEntry> {
        if (rawSyl.isEmpty()) return emptyList()
        singleCharsBySyl[rawSyl]?.let { if (it.isNotEmpty()) return it }
        val norm = normalizeSyllableKey(rawSyl)
        if (norm.isNotEmpty() && norm != rawSyl) {
            singleCharsBySyl[norm]?.let { if (it.isNotEmpty()) return it }
        }
        return initialTopChars[rawSyl] ?: initialTopChars[norm].orEmpty()
    }

    private fun maybeScheduleMissingJsonReload() {
        val cf = customPhrasesFile
        val sf = singleCharsFile
        val dbFile = sqliteFile
        val onMain = isOnMainThread()
        val needCustom = !customPhrasesLoaded && cf != null &&
            (onMain || runCatching { cf.exists() && cf.length() > 0L }.getOrDefault(false))
        val needSingleJson = !singleCharsLoaded && sf != null &&
            (onMain || runCatching { sf.exists() && sf.length() > 0L }.getOrDefault(false))
        val needCharPy = !charPinyinLoaded && dbFile != null &&
            (onMain || runCatching { dbFile.exists() && dbFile.length() > 0L }.getOrDefault(false))
        val needJianpinT9 = !jianpinAndT9Loaded && dbFile != null &&
            (onMain || runCatching { dbFile.exists() && dbFile.length() > 0L }.getOrDefault(false))
        val needToneStroke = !toneAndStrokeLoaded && dbFile != null &&
            (onMain || runCatching { dbFile.exists() && dbFile.length() > 0L }.getOrDefault(false))
        if (!needCustom && !needSingleJson && !needCharPy && !needJianpinT9 && !needToneStroke) return
        if (!jsonReloadInFlight.compareAndSet(false, true)) return
        val scheduled = runCatching {
            loaderExecutor.execute {
                try {
                    if (isClosed()) return@execute
                    if (needCustom && !customPhrasesLoaded) loadCustomPhrases()
                    if ((needSingleJson && !singleCharsLoaded) || (needCharPy && !charPinyinLoaded)) {
                        loadSingleChars()
                    }
                    if (needJianpinT9 && !jianpinAndT9Loaded) {
                        loadJianpinAndT9Indices()
                    }
                    if (needToneStroke && !toneAndStrokeLoaded) {
                        loadToneAndStrokeCaches()
                    }
                } finally {
                    jsonReloadInFlight.set(false)
                }
            }
            true
        }.getOrDefault(false)
        if (!scheduled) {
            jsonReloadInFlight.set(false)
        }
    }

    /**
     * Atomically opens or validates `rime_base_words.sqlite` and acquires a `SQLiteClosable`
     * reference so `querySync()` never races with `close()` or atomic `.tmp` replacement.
     * Caller MUST invoke `sqlite.releaseReference()` in a `finally` block.
     *
     * Never performs filesystem `stat()`, `openDatabase()`, `PRAGMA`, `sqlite_master`, or
     * `SQLiteDatabase.close()` on the Main thread; if not yet open on Main, schedules
     * [openDbAsync] and returns `null` so callers cleanly serve cold-start fallback maps.
     */
    internal fun acquireDbReference(triggerAsyncReload: Boolean = true): SQLiteDatabase? {
        val nowNano = System.nanoTime()
        val onMain = isOnMainThread()
        synchronized(dbLock) {
            if (closed) return null

            val shouldStat = db == null || (nowNano - lastStatCheckNano >= FILE_CHECK_INTERVAL_NS)
            if (shouldStat) {
                lastStatCheckNano = nowNano
                if (triggerAsyncReload && (!singleCharsLoaded || !charPinyinLoaded || !customPhrasesLoaded || !jianpinAndT9Loaded || !toneAndStrokeLoaded)) {
                    maybeScheduleMissingJsonReload()
                }
                if (!onMain) {
                    val file = sqliteFile
                    if (file != null && db != null) {
                        val curLen = runCatching { file.length() }.getOrDefault(-1L)
                        val curMtime = runCatching { file.lastModified() }.getOrDefault(-1L)
                        if (curLen > 0L && (curLen != dbOpenedLength || curMtime != dbOpenedMtime)) {
                            val stale = db
                            db = null
                            hasBaseWordsTable = false
                            hasCharPinyinTable = false
                            hasCharStrokesTable = false
                            hasCharTonesTable = false
                            hasRadicalChaiziTable = false
                            charPinyinLoaded = false
                            jianpinAndT9Loaded = false
                            toneAndStrokeLoaded = false
                            toneReadingsCache.clear()
                            strokeCountCache.clear()
                            exactTableName = null
                            synchronized(spanCache) { spanCache.clear() }
                            runCatching { stale?.close() }
                        }
                    }
                }
            }

            db?.let { existing ->
                if (!existing.isOpen) {
                    db = null
                    hasBaseWordsTable = false
                    hasCharPinyinTable = false
                    hasCharStrokesTable = false
                    hasCharTonesTable = false
                    hasRadicalChaiziTable = false
                    exactTableName = null
                    if (onMain) {
                        runCatching { loaderExecutor.execute { runCatching { existing.close() } } }
                    } else {
                        runCatching { existing.close() }
                    }
                }
            }

            var current = db
            if (current == null) {
                if (onMain) {
                    openDbAsync()
                    return null
                }
                val file = sqliteFile ?: return null
                val existsNonEmpty = runCatching {
                    file.exists() && file.isFile && file.length() > 0L
                }.getOrDefault(false)
                if (!existsNonEmpty) return null

                val curLen = runCatching { file.length() }.getOrDefault(-1L)
                val curMtime = runCatching { file.lastModified() }.getOrDefault(-1L)

                val opened = try {
                    SQLiteDatabase.openDatabase(
                        file.absolutePath,
                        null,
                        SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                    )
                } catch (_: SQLiteException) {
                    null
                } catch (_: SecurityException) {
                    null
                } catch (_: Throwable) {
                    null
                } ?: return null

                try {
                    runCatching {
                        opened.rawQuery("PRAGMA busy_timeout=3000;", null).use { it.moveToFirst() }
                    }
                    val baseTbl = tableExists(opened, "base_words")
                    val charPyTbl = tableExists(opened, "char_pinyin")
                    val charStrokesTbl = tableExists(opened, "char_strokes")
                    val charTonesTbl = tableExists(opened, "char_tones")
                    val radicalChaiziTbl = tableExists(opened, "radical_chaizi")
                    val exactTbl = when {
                        tableExists(opened, "exact_entries") -> "exact_entries"
                        tableExists(opened, "exact_words") -> "exact_words"
                        else -> null
                    }
                    // Publish volatile schema flags strictly before publishing `db`
                    hasBaseWordsTable = baseTbl
                    hasCharPinyinTable = charPyTbl
                    hasCharStrokesTable = charStrokesTbl
                    hasCharTonesTable = charTonesTbl
                    hasRadicalChaiziTable = radicalChaiziTbl
                    exactTableName = exactTbl
                    dbOpenedLength = curLen
                    dbOpenedMtime = curMtime
                    db = opened
                    current = opened
                    if (triggerAsyncReload && ((charPyTbl && !charPinyinLoaded) || ((charTonesTbl || charStrokesTbl) && !toneAndStrokeLoaded))) {
                        maybeScheduleMissingJsonReload()
                    }
                } catch (_: Throwable) {
                    runCatching { opened.close() }
                    return null
                }
            }

            return try {
                current.acquireReference()
                current
            } catch (_: Throwable) {
                runCatching { current.close() }
                if (db === current) {
                    db = null
                    hasBaseWordsTable = false
                    hasCharPinyinTable = false
                    hasCharStrokesTable = false
                    hasCharTonesTable = false
                    hasRadicalChaiziTable = false
                    exactTableName = null
                }
                null
            }
        }
    }

    private fun tableExists(sqlite: SQLiteDatabase, name: String): Boolean {
        return runCatching {
            sqlite.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1",
                arrayOf(name)
            ).use { it.moveToFirst() }
        }.getOrDefault(false)
    }

    fun queryEnglishUtilityTools(rawInput: String): List<RichCandidate> =
        Companion.queryEnglishUtilityTools(rawInput)

    fun close() {
        val toClose: SQLiteDatabase?
        synchronized(dbLock) {
            if (closed) return
            closed = true
            toClose = db
            db = null
            hasBaseWordsTable = false
            hasCharPinyinTable = false
            hasCharStrokesTable = false
            hasCharTonesTable = false
            hasRadicalChaiziTable = false
            exactTableName = null
        }
        synchronized(spanCache) {
            spanCache.clear()
        }
        toneReadingsCache.clear()
        strokeCountCache.clear()
        if (toClose != null) {
            val offloaded = runCatching {
                loaderExecutor.execute {
                    runCatching { toClose.close() }
                }
                true
            }.getOrDefault(false)
            if (!offloaded && !isOnMainThread()) {
                runCatching { toClose.close() }
            }
        }
        runCatching { loaderExecutor.shutdown() }
    }
}
