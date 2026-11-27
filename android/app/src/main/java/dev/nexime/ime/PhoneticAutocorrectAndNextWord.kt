package dev.nexime.ime

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/**
 * LLM-free Gboard-style Quanpin & Shuangpin autocorrect (`Spatial QWERTY + Thumb-Transposition +
 * Dual-Stage Shuangpin Lattice`) and Chinese Next-Word / Classical Poetry Next-Clause Prediction
 * (`next_words` + `user_bigrams`).
 */
class PhoneticAutocorrectAndNextWordEngine(
    private val baseSqliteFile: File,
    private val userSqliteFile: File
) : Closeable {

    private val baseLock = Any()
    private val userLock = Any()

    private var baseDb: SQLiteDatabase? = null
    private var baseOpenedLength: Long = -1L
    private var baseOpenedMtime: Long = -1L
    private var userDb: SQLiteDatabase? = null

    @Volatile
    private var hasBaseWordsTable: Boolean = false

    @Volatile
    private var hasNextWordsTable: Boolean = false

    @Volatile
    private var closed: Boolean = false

    // In-memory mirror so unit tests / pre-SQLite environments work identically.
    private val memoryUserBigrams = ConcurrentHashMap<String, ConcurrentHashMap<String, BigramStat>>()

    private data class BigramStat(val hits: Int, val updatedAt: Long)

    private data class WordHit(
        val word: String,
        val weight: Long,
        val syls: String
    )

    private data class NextWordHit(
        val rank: Int,
        val word: String,
        val weight: Long
    )

    private data class VariantProbe(
        val altRaw: String,
        val penalty: Double
    )

    companion object {
        private const val MAX_SHUANGPIN_SQLITE_PROBES = 36
        private const val MAX_QUANPIN_SQLITE_PROBES = 32
        private const val MAX_BIGRAM_WORD_CODEPOINTS = 16

        private val PURE_QUANPIN_REGEX = Regex("^[a-z]+$")
        private val PURE_SHUANGPIN_REGEX = Regex("^[a-z;]+$")

        private val INCOMPLETE_INITIALS: Set<String> = setOf(
            "b", "p", "m", "f",
            "d", "t", "n", "l",
            "g", "k", "h",
            "j", "q", "x",
            "r", "z", "c", "s",
            "y", "w",
            "zh", "ch", "sh"
        )

        // Includes Shuangpin zero-initial lead keys ('o', 'a', 'e') on odd keystrokes (e.g. `fho` -> `fhoj` 方案).
        private val SHUANGPIN_ODD_LEADS: Set<String> = INCOMPLETE_INITIALS + setOf("a", "e", "o")

        private val INTERJECTION_ONLY_SYLLABLES: Set<String> = setOf(
            "m", "n", "hm", "hng", "ng"
        )

        /**
         * Exact 2D QWERTY key coordinates:
         * - Row 0: q(0,0) .. p(9,0)
         * - Row 1: a(0.5,1) .. l(8.5,1) ;(9.5,1)
         * - Row 2: z(1.5,2) .. m(7.5,2)
         */
        private val KEY_COORDS: Map<Char, Pair<Double, Double>> = linkedMapOf(
            'q' to (0.0 to 0.0), 'w' to (1.0 to 0.0), 'e' to (2.0 to 0.0), 'r' to (3.0 to 0.0), 't' to (4.0 to 0.0),
            'y' to (5.0 to 0.0), 'u' to (6.0 to 0.0), 'i' to (7.0 to 0.0), 'o' to (8.0 to 0.0), 'p' to (9.0 to 0.0),
            'a' to (0.5 to 1.0), 's' to (1.5 to 1.0), 'd' to (2.5 to 1.0), 'f' to (3.5 to 1.0), 'g' to (4.5 to 1.0),
            'h' to (5.5 to 1.0), 'j' to (6.5 to 1.0), 'k' to (7.5 to 1.0), 'l' to (8.5 to 1.0), ';' to (9.5 to 1.0),
            'z' to (1.5 to 2.0), 'x' to (2.5 to 2.0), 'c' to (3.5 to 2.0), 'v' to (4.5 to 2.0), 'b' to (5.5 to 2.0),
            'n' to (6.5 to 2.0), 'm' to (7.5 to 2.0)
        )

        private val NEIGHBORS_ALPHA_ONLY: Map<Char, List<Char>> = buildKeyNeighbors(includeSemicolon = false)
        private val NEIGHBORS_WITH_SEMICOLON: Map<Char, List<Char>> = buildKeyNeighbors(includeSemicolon = true)

        private val HORIZONTAL_LEFT_ALPHA: Map<Char, Char> = buildHorizontalShiftMap(dxTarget = -1.0, includeSemicolon = false)
        private val HORIZONTAL_RIGHT_ALPHA: Map<Char, Char> = buildHorizontalShiftMap(dxTarget = 1.0, includeSemicolon = false)
        private val HORIZONTAL_LEFT_SEMI: Map<Char, Char> = buildHorizontalShiftMap(dxTarget = -1.0, includeSemicolon = true)
        private val HORIZONTAL_RIGHT_SEMI: Map<Char, Char> = buildHorizontalShiftMap(dxTarget = 1.0, includeSemicolon = true)

        private fun buildKeyNeighbors(includeSemicolon: Boolean): Map<Char, List<Char>> {
            val keys = if (includeSemicolon) KEY_COORDS.keys else KEY_COORDS.keys.filter { it != ';' }
            val result = LinkedHashMap<Char, List<Char>>(keys.size + 1)

            for (ch in keys) {
                if (ch == ';' && includeSemicolon) {
                    // Gboard Microsoft/Sogou Shuangpin places `;` at Row 2 left (0.2, 2) next to z/a/s
                    // while desktop muscle memory maps `;` right of l/k/p.
                    result[';'] = listOf('l', 'k', 'p', 'z', 'a', 's')
                    continue
                }
                val (x0, y0) = KEY_COORDS.getValue(ch)
                data class NeighborEntry(val key: Char, val rowDelta: Double, val dist: Double)
                val candidates = ArrayList<NeighborEntry>(8)
                for (other in keys) {
                    if (other == ch) continue
                    val (x1, y1) = KEY_COORDS.getValue(other)
                    val d = hypot(x1 - x0, y1 - y0)
                    if (d <= 1.45) {
                        candidates.add(NeighborEntry(other, abs(y1 - y0), d))
                    }
                }
                // Horizontal same-row neighbors (rowDelta == 0.0) strictly precede cross-row neighbors.
                candidates.sortWith(compareBy<NeighborEntry> { it.rowDelta }.thenBy { it.dist })
                val ordered = LinkedHashSet<Char>(candidates.size + 2)
                for (entry in candidates) {
                    ordered.add(entry.key)
                }
                if (includeSemicolon && (ch == 'l' || ch == 'z' || ch == 'a')) {
                    ordered.add(';')
                }
                result[ch] = ordered.toList()
            }

            if (!includeSemicolon) {
                // Allow repairing an accidental `;` tap back to adjacent alpha keys even in non-; schemas.
                result[';'] = listOf('l', 'p', 'k', 'z', 'a')
            }
            return result
        }

        private fun buildHorizontalShiftMap(dxTarget: Double, includeSemicolon: Boolean): Map<Char, Char> {
            val keys = if (includeSemicolon) KEY_COORDS.keys else KEY_COORDS.keys.filter { it != ';' }
            val out = HashMap<Char, Char>(keys.size)
            for (ch in keys) {
                val (x0, y0) = KEY_COORDS[ch] ?: continue
                for (other in keys) {
                    val (x1, y1) = KEY_COORDS[other] ?: continue
                    if (abs(y1 - y0) < 1e-6 && abs((x1 - x0) - dxTarget) < 1e-6) {
                        out[ch] = other
                        break
                    }
                }
            }
            return out
        }

        /**
         * Emergency in-memory lexicon fallback so unit tests or cold startup prior to asset extraction
         * still resolve canonical words instantaneously.
         */
        private val BOOTSTRAP_BASE_WORDS: Map<String, List<WordHit>> = mapOf(
            "nihao" to listOf(
                WordHit("你好", 5328L, "ni hao"),
                WordHit("拟好", 64L, "ni hao")
            ),
            "beijing" to listOf(
                WordHit("背景", 31293L, "bei jing"),
                WordHit("北京", 22789L, "bei jing")
            ),
            "zhiyuruhe" to listOf(
                WordHit("至于如何", 65808L, "zhi yu ru he")
            ),
            "zhiyu" to listOf(
                WordHit("至于", 65808L, "zhi yu"),
                WordHit("治愈", 4879L, "zhi yu")
            ),
            "ruhe" to listOf(
                WordHit("如何", 105429L, "ru he")
            ),
            "chuangqian" to listOf(
                WordHit("窗前", 320L, "chuang qian"),
                WordHit("床前", 285L, "chuang qian")
            ),
            "shuangpin" to listOf(
                WordHit("双拼", 210L, "shuang pin"),
                WordHit("双频", 31L, "shuang pin")
            ),
            "zhongguo" to listOf(
                WordHit("中国", 139769L, "zhong guo")
            ),
            "shanghai" to listOf(
                WordHit("伤害", 18327L, "shang hai"),
                WordHit("上海", 2061L, "shang hai")
            ),
            "yijing" to listOf(
                WordHit("已经", 88420L, "yi jing"),
                WordHit("意境", 3120L, "yi jing")
            ),
            "xunlian" to listOf(
                WordHit("训练", 24600L, "xun lian")
            ),
            "women" to listOf(
                WordHit("我们", 195000L, "wo men")
            ),
            "jintian" to listOf(
                WordHit("今天", 64200L, "jin tian")
            ),
            "xianzai" to listOf(
                WordHit("现在", 92100L, "xian zai")
            ),
            "shenme" to listOf(
                WordHit("什么", 148000L, "shen me")
            ),
            "zenme" to listOf(
                WordHit("怎么", 78500L, "zen me")
            ),
            "keyi" to listOf(
                WordHit("可以", 162000L, "ke yi")
            ),
            "zhege" to listOf(
                WordHit("这个", 118000L, "zhe ge")
            ),
            "yinwei" to listOf(
                WordHit("因为", 86400L, "yin wei")
            ),
            "suoyi" to listOf(
                WordHit("所以", 74200L, "suo yi")
            ),
            "ruguo" to listOf(
                WordHit("如果", 91300L, "ru guo")
            ),
            "feichang" to listOf(
                WordHit("非常", 58900L, "fei chang")
            ),
            "xiexie" to listOf(
                WordHit("谢谢", 32400L, "xie xie")
            )
        )

        /**
         * Single-syllable high-frequency characters for 1-syllable Quanpin g/h repairs
         * (e.g. `shuan -> shuang`, `chuan -> chuang`, `zhon -> zhong`) since `base_words`
         * stores multi-character words.
         */
        private val SINGLE_SYLLABLE_TOP_CHARS: Map<String, List<WordHit>> = mapOf(
            "shuang" to listOf(WordHit("双", 2600L, "shuang"), WordHit("爽", 1800L, "shuang")),
            "chuang" to listOf(WordHit("床", 2400L, "chuang"), WordHit("窗", 2100L, "chuang")),
            "zhuang" to listOf(WordHit("装", 3200L, "zhuang"), WordHit("状", 2100L, "zhuang")),
            "zhong" to listOf(WordHit("中", 9500L, "zhong"), WordHit("重", 4200L, "zhong")),
            "shang" to listOf(WordHit("上", 9200L, "shang"), WordHit("商", 2800L, "shang")),
            "zhang" to listOf(WordHit("张", 5400L, "zhang"), WordHit("长", 4800L, "zhang")),
            "chang" to listOf(WordHit("长", 5200L, "chang"), WordHit("常", 4600L, "chang")),
            "cheng" to listOf(WordHit("成", 6200L, "cheng"), WordHit("城", 3400L, "cheng")),
            "sheng" to listOf(WordHit("生", 6800L, "sheng"), WordHit("声", 3500L, "sheng")),
            "zheng" to listOf(WordHit("正", 5800L, "zheng"), WordHit("整", 2900L, "zheng")),
            "huang" to listOf(WordHit("黄", 3400L, "huang"), WordHit("皇", 1900L, "huang")),
            "guang" to listOf(WordHit("光", 4600L, "guang"), WordHit("广", 3100L, "guang")),
            "xiang" to listOf(WordHit("想", 7400L, "xiang"), WordHit("向", 5600L, "xiang")),
            "jiang" to listOf(WordHit("将", 5800L, "jiang"), WordHit("讲", 3300L, "jiang")),
            "qiang" to listOf(WordHit("强", 4500L, "qiang"), WordHit("抢", 1900L, "qiang")),
            "liang" to listOf(WordHit("两", 6400L, "liang"), WordHit("亮", 2700L, "liang"))
        )

        /**
         * Curated emergency Classical Chinese Poetry next-clause map (48 famous verses).
         */
        private val CURATED_POETRY_COUPLETS: Map<String, List<String>> = mapOf(
            "床前明月光" to listOf("疑是地上霜"),
            "疑是地上霜" to listOf("举头望明月"),
            "举头望明月" to listOf("低头思故乡"),
            "落霞与孤鹜齐飞" to listOf("秋水共长天一色"),
            "人生若只如初见" to listOf("何事秋风悲画扇"),
            "何事秋风悲画扇" to listOf("等闲变却故人心"),
            "春眠不觉晓" to listOf("处处闻啼鸟"),
            "处处闻啼鸟" to listOf("夜来风雨声"),
            "夜来风雨声" to listOf("花落知多少"),
            "白日依山尽" to listOf("黄河入海流"),
            "欲穷千里目" to listOf("更上一层楼"),
            "海内存知己" to listOf("天涯若比邻"),
            "山重水复疑无路" to listOf("柳暗花明又一村"),
            "但愿人长久" to listOf("千里共婵娟"),
            "明月几时有" to listOf("把酒问青天"),
            "人有悲欢离合" to listOf("月有阴晴圆缺"),
            "红豆生南国" to listOf("春来发几枝"),
            "春来发几枝" to listOf("愿君多采撷"),
            "慈母手中线" to listOf("游子身上衣"),
            "谁言寸草心" to listOf("报得三春晖"),
            "野火烧不尽" to listOf("春风吹又生"),
            "两个黄鹂鸣翠柳" to listOf("一行白鹭上青天"),
            "飞流直下三千尺" to listOf("疑是银河落九天"),
            "两岸猿声啼不住" to listOf("轻舟已过万重山"),
            "桃花潭水深千尺" to listOf("不及汪伦送我情"),
            "孤帆远影碧空尽" to listOf("唯见长江天际流"),
            "大漠孤烟直" to listOf("长河落日圆"),
            "独在异乡为异客" to listOf("每逢佳节倍思亲"),
            "国破山河在" to listOf("城春草木深"),
            "感时花溅泪" to listOf("恨别鸟惊心"),
            "会当凌绝顶" to listOf("一览众山小"),
            "随风潜入夜" to listOf("润物细无声"),
            "不识庐山真面目" to listOf("只缘身在此山中"),
            "横看成岭侧成峰" to listOf("远近高低各不同"),
            "欲把西湖比西子" to listOf("淡妆浓抹总相宜"),
            "春风又绿江南岸" to listOf("明月何时照我还"),
            "小荷才露尖尖角" to listOf("早有蜻蜓立上头"),
            "接天莲叶无穷碧" to listOf("映日荷花别样红"),
            "春蚕到死丝方尽" to listOf("蜡炬成灰泪始干"),
            "身无彩凤双飞翼" to listOf("心有灵犀一点通"),
            "沧海月明珠有泪" to listOf("蓝田日暖玉生烟"),
            "曾经沧海难为水" to listOf("除却巫山不是云"),
            "同是天涯沦落人" to listOf("相逢何必曾相识"),
            "在天愿作比翼鸟" to listOf("在地愿为连理枝"),
            "天长地久有时尽" to listOf("此恨绵绵无绝期"),
            "无可奈何花落去" to listOf("似曾相识燕归来"),
            "衣带渐宽终不悔" to listOf("为伊消得人憔悴"),
            "采菊东篱下" to listOf("悠然见南山"),
            "先天下之忧而忧" to listOf("后天下之乐而乐"),
            "醉翁之意不在酒" to listOf("在乎山水之间也")
        )

        /**
         * Curated emergency conversational Mandarin next-word bigrams (~48 top starters).
         */
        private val CURATED_CONVERSATIONAL_BIGRAMS: Map<String, List<String>> = mapOf(
            "你好" to listOf("吗", "啊", "世界", "请问", "呀"),
            "已经" to listOf("训练", "完成", "开始", "可以", "没有"),
            "我们" to listOf("可以", "一起", "现在", "应该", "需要"),
            "因为" to listOf("所以", "这个", "我们", "没有", "自己"),
            "今天" to listOf("天气", "晚上", "下午", "已经", "我们"),
            "可以" to listOf("试试", "使用", "看看", "直接", "通过"),
            "这个" to listOf("问题", "东西", "时候", "模型", "输入法"),
            "至于" to listOf("如何", "为什么", "其他", "什么", "说"),
            "如果" to listOf("你", "有", "没有", "可以", "是"),
            "所以" to listOf("我们", "就", "可以", "需要", "说"),
            "非常" to listOf("好", "感谢", "喜欢", "方便", "不错"),
            "谢谢" to listOf("你", "大家", "支持", "老板", "邀请"),
            "现在" to listOf("已经", "可以", "开始", "正在", "还没有"),
            "没有" to listOf("问题", "办法", "什么", "关系", "时间"),
            "觉得" to listOf("这个", "很", "非常", "还是", "可以"),
            "需要" to listOf("注意", "重新", "继续", "我们", "时间"),
            "应该" to listOf("可以", "是", "怎么", "没有", "会"),
            "什么" to listOf("时候", "意思", "情况", "样", "问题"),
            "怎么" to listOf("样", "办", "回事", "做", "弄"),
            "为什么" to listOf("会", "没有", "不", "要", "这样"),
            "但是" to listOf("我", "现在", "还是", "没有", "可以"),
            "不过" to listOf("还是", "现在", "这个", "可以", "我"),
            "虽然" to listOf("但是", "没有", "有些", "现在", "很"),
            "希望" to listOf("大家", "能够", "可以", "你", "未来"),
            "大家" to listOf("好", "一起", "可以", "都", "看看"),
            "其实" to listOf("就是", "我", "这个", "也", "没有"),
            "可能" to listOf("是", "会", "需要", "没有", "要"),
            "就是" to listOf("说", "这个", "因为", "想", "这样"),
            "还是" to listOf("可以", "要", "比较", "先", "很"),
            "正在" to listOf("训练", "加载", "运行", "输入", "处理"),
            "准备" to listOf("开始", "好", "一下", "出发", "工作"),
            "开始" to listOf("训练", "使用", "工作", "运行", "吧"),
            "完成" to listOf("了", "任务", "训练", "部署", "测试"),
            "训练" to listOf("完了", "模型", "数据", "完成", "效果"),
            "请问" to listOf("一下", "这个", "怎么", "有", "在哪里"),
            "麻烦" to listOf("你", "一下", "大家", "帮我", "看一下"),
            "明天" to listOf("见", "早上", "下午", "天气", "再说"),
            "昨天" to listOf("晚上", "已经", "刚", "下午", "说的"),
            "一起" to listOf("去", "看看", "努力", "讨论", "吃饭"),
            "知道" to listOf("了", "吗", "怎么", "什么", "这个"),
            "喜欢" to listOf("你", "这个", "吃", "看", "什么"),
            "我" to listOf("们", "已经", "觉得", "可以", "现在"),
            "你" to listOf("好", "们", "可以", "觉得", "现在"),
            "他" to listOf("们", "说", "已经", "现在", "觉得"),
            "她" to listOf("们", "说", "已经", "现在", "觉得"),
            "这" to listOf("个", "是", "里", "样", "次"),
            "那" to listOf("个", "么", "里", "就", "样"),
            "在" to listOf("哪里", "这里", "一起", "线", "家"),
            "有" to listOf("没有", "什么", "点", "一些", "可能"),
            "是" to listOf("不是", "的", "因为", "什么", "我"),
            "不" to listOf("是", "好", "知道", "要", "可以"),
            "请" to listOf("问", "稍等", "看", "注意", "放心"),
            "祝" to listOf("你", "大家", "好", "生日快乐", "一切顺利")
        )
    }

    init {
        ensureBaseDbOpen()
        ensureUserDbOpen()
    }

    private fun ensureBaseDbOpen(): SQLiteDatabase? {
        synchronized(baseLock) {
            return ensureBaseDbOpenLocked()
        }
    }

    private fun ensureBaseDbOpenLocked(): SQLiteDatabase? {
        if (closed) return null
        val existsAndNonEmpty = baseSqliteFile.exists() && baseSqliteFile.isFile && baseSqliteFile.length() > 0L
        val curLen = if (existsAndNonEmpty) baseSqliteFile.length() else -1L
        val curMtime = if (existsAndNonEmpty) baseSqliteFile.lastModified() else -1L

        baseDb?.let { existing ->
            if (existsAndNonEmpty && existing.isOpen && baseOpenedLength == curLen && baseOpenedMtime == curMtime) {
                return existing
            }
            runCatching { existing.close() }
            baseDb = null
            baseOpenedLength = -1L
            baseOpenedMtime = -1L
            hasBaseWordsTable = false
            hasNextWordsTable = false
        }

        if (!existsAndNonEmpty) return null

        return runCatching {
            val opened: SQLiteDatabase = SQLiteDatabase.openDatabase(
                baseSqliteFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            ) ?: return null
            try {
                val baseExists = tableExists(opened, "base_words")
                val nextExists = tableExists(opened, "next_words")
                hasBaseWordsTable = baseExists
                hasNextWordsTable = nextExists
                baseOpenedLength = curLen
                baseOpenedMtime = curMtime
                baseDb = opened
                opened
            } catch (t: Throwable) {
                runCatching { opened.close() }
                throw t
            }
        }.getOrNull()
    }

    private inline fun <T> withBaseDb(block: (SQLiteDatabase?) -> T): T {
        val dbRef: SQLiteDatabase? = synchronized(baseLock) {
            if (closed) {
                null
            } else {
                val opened = ensureBaseDbOpenLocked()
                if (opened != null) {
                    val acquired = runCatching {
                        opened.acquireReference()
                        true
                    }.getOrDefault(false)
                    if (acquired) opened else null
                } else {
                    null
                }
            }
        }
        return try {
            block(dbRef)
        } finally {
            if (dbRef != null) {
                runCatching { dbRef.releaseReference() }
            }
        }
    }

    private fun ensureUserDbOpen(): SQLiteDatabase? {
        synchronized(userLock) {
            return ensureUserDbOpenLocked()
        }
    }

    private fun ensureUserDbOpenLocked(): SQLiteDatabase? {
        if (closed) return null
        userDb?.let { existing ->
            if (existing.isOpen) return existing
            runCatching { existing.close() }
            userDb = null
        }
        return runCatching {
            userSqliteFile.parentFile?.mkdirs()
            val opened: SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(userSqliteFile, null)
                ?: return null
            try {
                // Enable WAL BEFORE connection-local PRAGMAs so pooled connections inherit WAL configuration.
                runCatching { opened.enableWriteAheadLogging() }
                runCatching {
                    opened.rawQuery("PRAGMA synchronous=NORMAL;", null).use { it.moveToFirst() }
                }
                runCatching {
                    opened.rawQuery("PRAGMA busy_timeout=5000;", null).use { it.moveToFirst() }
                }
                if (!tableExists(opened, "user_bigrams") || !indexExists(opened, "idx_user_bigrams_prev")) {
                    execSqlWithBusyRetry {
                        opened.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS user_bigrams (
                                prev_word TEXT NOT NULL,
                                next_word TEXT NOT NULL,
                                hits INTEGER NOT NULL,
                                updated_at INTEGER NOT NULL,
                                PRIMARY KEY (prev_word, next_word)
                            ) WITHOUT ROWID;
                            """.trimIndent()
                        )
                        opened.execSQL(
                            "CREATE INDEX IF NOT EXISTS idx_user_bigrams_prev ON user_bigrams (prev_word, hits DESC, updated_at DESC);"
                        )
                    }
                }
                userDb = opened
                opened
            } catch (t: Throwable) {
                runCatching { opened.close() }
                throw t
            }
        }.getOrNull()
    }

    private fun tableExists(sqlite: SQLiteDatabase, tableName: String): Boolean {
        return runCatching {
            sqlite.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1",
                arrayOf(tableName)
            ).use { it.moveToFirst() }
        }.getOrDefault(false)
    }

    private fun indexExists(sqlite: SQLiteDatabase, indexName: String): Boolean {
        return runCatching {
            sqlite.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='index' AND name=? LIMIT 1",
                arrayOf(indexName)
            ).use { it.moveToFirst() }
        }.getOrDefault(false)
    }

    private inline fun execSqlWithBusyRetry(maxAttempts: Int = 3, block: () -> Unit) {
        var attempt = 0
        while (true) {
            try {
                block()
                return
            } catch (e: SQLiteException) {
                attempt++
                val isBusy = e is SQLiteDatabaseLockedException ||
                    e.message?.contains("locked", ignoreCase = true) == true ||
                    e.message?.contains("busy", ignoreCase = true) == true
                if (!isBusy || attempt >= maxAttempts) {
                    throw e
                }
                try {
                    Thread.sleep(15L * attempt)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw e
                }
            }
        }
    }

    private fun lowercasePreservingLength(text: String, umlautReplacement: Char = 'v'): String {
        if (text.isEmpty()) return text
        val out = CharArray(text.length)
        for (i in text.indices) {
            val ch = text[i]
            out[i] = when {
                ch in 'A'..'Z' -> (ch.code + 32).toChar()
                ch == 'ü' || ch == 'Ü' -> umlautReplacement
                else -> ch.lowercaseChar()
            }
        }
        return String(out)
    }

    private fun isValidMandarinSyllable(syl: String, multiSyllable: Boolean = true): Boolean {
        if (syl !in ShuangpinDecoder.validSyllables) return false
        if (multiSyllable && syl in INTERJECTION_ONLY_SYLLABLES) return false
        return true
    }

    /**
     * LLM-free Gboard-style Pinyin & Shuangpin autocorrect (< 2.5ms budget).
     * Handles both Quanpin (spatial fat-finger neighbor substitution, adjacent key transposition,
     * missing g/h) AND Shuangpin (Stage A: invalid 2-key pair neighbor repair e.g. `bzk;` -> `bzj;` 北京;
     * Stage B: valid-pair low-prior rescue & thumb-swap e.g. `nihl` -> `nihk` 你好, `inhk` -> `nihk` 你好,
     * `viyurugw` -> `viyuruhe` 至于如何).
     */
    fun queryAutocorrect(
        rawInput: String,
        schemaId: String,
        expanded: ExpandedInput,
        existingTopRawWeight: Long = 0L,
        limit: Int = 6
    ): List<RichCandidate> {
        if (closed || limit <= 0 || rawInput.isEmpty() || expanded.syllables.isEmpty()) {
            return emptyList()
        }
        val schema = ShuangpinDecoder.getSchema(schemaId)
        return when (schema.type) {
            SchemaType.SHUANGPIN -> queryShuangpinAutocorrect(
                rawInput = rawInput,
                schema = schema,
                expanded = expanded,
                existingTopRawWeight = existingTopRawWeight,
                limit = limit
            )
            SchemaType.QUANPIN -> queryQuanpinAutocorrect(
                rawInput = rawInput,
                expanded = expanded,
                existingTopRawWeight = existingTopRawWeight,
                limit = limit
            )
            SchemaType.WUBI -> emptyList()
        }
    }

    private fun queryShuangpinAutocorrect(
        rawInput: String,
        schema: SchemaDefinition,
        expanded: ExpandedInput,
        existingTopRawWeight: Long,
        limit: Int
    ): List<RichCandidate> {
        if (
            rawInput.length !in 2..12 ||
            rawInput.contains('/') ||
            rawInput.contains('=') ||
            rawInput.contains('[') ||
            rawInput.contains('`') ||
            rawInput.contains('\'')
        ) {
            return emptyList()
        }
        val umlautChar = if (schema.id == "microsoft" || schema.id == "sogou") 'y' else 'v'
        val raw = lowercasePreservingLength(rawInput, umlautChar)
        if (!PURE_SHUANGPIN_REGEX.matches(raw)) return emptyList()

        val rawSpanCount = if (expanded.spans.isNotEmpty()) expanded.spans.size else expanded.syllables.size
        if (rawSpanCount == 0) return emptyList()

        val expectedSyls = (raw.length + 1) / 2
        val hasOddTrailing = raw.length % 2 == 1
        val multiSyl = expectedSyls > 1

        var hasInvalidRawSyllable = false
        val invalidIndices = LinkedHashSet<Int>()

        if (!schema.usesSemicolon && raw.contains(';')) {
            // Accidental `;` in non-semicolon schemas (`xiaohe`, `moqi`, `ziranma`) collapses
            // `expanded.spans` into a single raw token; pinpoint `;` and any invalid 2-key pairs.
            hasInvalidRawSyllable = true
            for (pos in raw.indices) {
                if (raw[pos] == ';') {
                    invalidIndices.add(pos)
                }
            }
            val pairCount = raw.length / 2
            for (p in 0 until pairCount) {
                val idx0 = p * 2
                val idx1 = idx0 + 1
                if (raw[idx0] == ';' || raw[idx1] == ';') continue
                val pairSyl = ShuangpinDecoder.expandInputBySchema(raw.substring(idx0, idx1 + 1), schema.id)
                    .syllables.firstOrNull()
                if (pairSyl == null || !isValidMandarinSyllable(pairSyl, multiSyllable = multiSyl)) {
                    invalidIndices.add(idx0)
                    invalidIndices.add(idx1)
                }
            }
            if (hasOddTrailing && raw.last() != ';') {
                val tailSyl = ShuangpinDecoder.expandInputBySchema(raw.last().toString(), schema.id)
                    .syllables.firstOrNull()
                if (tailSyl == null || tailSyl !in SHUANGPIN_ODD_LEADS) {
                    invalidIndices.add(raw.lastIndex)
                }
            }
        } else {
            val rawMultiSyl = expanded.syllables.size > 1
            for (idx in expanded.syllables.indices) {
                val syl = expanded.syllables[idx]
                val isTrailingOddLead = hasOddTrailing &&
                    idx == expanded.syllables.lastIndex &&
                    syl in SHUANGPIN_ODD_LEADS
                if (!isTrailingOddLead && !isValidMandarinSyllable(syl, multiSyllable = rawMultiSyl)) {
                    hasInvalidRawSyllable = true
                    val span = expanded.spans.getOrNull(idx)
                    if (span != null) {
                        for (pos in span.rawStart.coerceAtLeast(0) until min(raw.length, span.rawEnd)) {
                            invalidIndices.add(pos)
                        }
                    }
                }
            }
            // In semicolon schemas (`microsoft`, `sogou`), an odd trailing `;` (e.g. `nihk;`) is
            // absorbed into the preceding span's `rawEnd` by `ShuangpinDecoder`; flag it as invalid.
            if (schema.usesSemicolon && hasOddTrailing && raw.endsWith(';')) {
                hasInvalidRawSyllable = true
                invalidIndices.add(raw.lastIndex)
            }
        }

        // Never hijack unfinished odd-keystroke inputs (e.g. `nit`, `fho`, `fha`), valid 1-syllable
        // 2-key Shuangpin inputs, or valid Xiaohe shorthand phrases (`xhfzvn`, `jttqvhhc`).
        if (!hasInvalidRawSyllable && (hasOddTrailing || expectedSyls < 2 || expanded.syllables.size != expectedSyls)) {
            return emptyList()
        }
        if (!hasInvalidRawSyllable && existingTopRawWeight >= 1500L) {
            return emptyList()
        }

        val neighborsMap = if (schema.usesSemicolon) NEIGHBORS_WITH_SEMICOLON else NEIGHBORS_ALPHA_ONLY
        val bestVariantPenalty = LinkedHashMap<String, Double>(64)

        fun registerVariant(candidate: String, penalty: Double) {
            if (candidate == raw) return
            val prev = bestVariantPenalty[candidate]
            if (prev == null || penalty < prev) {
                bestVariantPenalty[candidate] = penalty
            }
        }

        // 1a. Priority Stage A: 1-key spatial neighbor inside invalid 2-key pairs (penalty 1.2)
        if (invalidIndices.isNotEmpty()) {
            for (pos in invalidIndices) {
                val orig = raw[pos]
                val neighbors = neighborsMap[orig].orEmpty()
                for (nb in neighbors) {
                    registerVariant(replaceCharAt(raw, pos, nb), 1.2)
                }
            }
        }

        // 1b. Adjacent key transpositions swap(i, i + 1) (penalty 1.8)
        for (i in 0 until raw.length - 1) {
            if (raw[i] != raw[i + 1]) {
                registerVariant(swapAdjacent(raw, i), 1.8)
            }
        }

        // 1c. Stage B: Horizontal same-row neighbor substitutions across all positions first,
        // followed by close cross-row neighbors (penalty 2.4).
        for (pass in 0..1) {
            for (pos in raw.indices) {
                if (pos in invalidIndices) continue
                val orig = raw[pos]
                val origCoord = KEY_COORDS[orig]
                val neighbors = neighborsMap[orig].orEmpty()
                for (nb in neighbors) {
                    val nbCoord = KEY_COORDS[nb]
                    val isSameRow = origCoord != null && nbCoord != null && abs(origCoord.second - nbCoord.second) < 1e-6 && nb != ';'
                    val isPrioritySemi = schema.usesSemicolon && (orig == ';' || nb == ';')
                    val inFirstPass = isSameRow || isPrioritySemi
                    if ((pass == 0 && inFirstPass) || (pass == 1 && !inFirstPass)) {
                        registerVariant(replaceCharAt(raw, pos, nb), 2.4)
                    }
                }
            }
        }

        // 1d. Coherent 2-key pair horizontal hand-shift (e.g. `viyurugw` -> `viyuruhe` where `gw` shifted left of `he`, penalty 2.4)
        val leftMap = if (schema.usesSemicolon) HORIZONTAL_LEFT_SEMI else HORIZONTAL_LEFT_ALPHA
        val rightMap = if (schema.usesSemicolon) HORIZONTAL_RIGHT_SEMI else HORIZONTAL_RIGHT_ALPHA
        val pairCount = raw.length / 2
        for (p in pairCount - 1 downTo 0) {
            val idx0 = p * 2
            val idx1 = idx0 + 1
            val c0 = raw[idx0]
            val c1 = raw[idx1]
            val r0 = rightMap[c0]
            val r1 = rightMap[c1]
            if (r0 != null && r1 != null) {
                val chars = raw.toCharArray()
                chars[idx0] = r0
                chars[idx1] = r1
                registerVariant(String(chars), 2.4)
            }
            val l0 = leftMap[c0]
            val l1 = leftMap[c1]
            if (l0 != null && l1 != null) {
                val chars = raw.toCharArray()
                chars[idx0] = l0
                chars[idx1] = l1
                registerVariant(String(chars), 2.4)
            }
        }

        val orderedVariants = bestVariantPenalty.entries
            .sortedBy { it.value }
            .map { VariantProbe(it.key, it.value) }

        return withBaseDb { sqlite ->
            val rawExactWeight = if (!hasInvalidRawSyllable) {
                queryExactBaseWords(
                    sqlite = sqlite,
                    pyClean = expanded.syllables.joinToString(""),
                    expectedSylStr = expanded.syllables.joinToString(" "),
                    limit = 1
                ).firstOrNull()?.weight ?: 0L
            } else {
                0L
            }
            val rawCompoundWeight = if (!hasInvalidRawSyllable && expanded.syllables.size == 4 && !hasOddTrailing) {
                queryTwoByTwoCompound(sqlite, expanded.syllables)?.weight ?: 0L
            } else {
                0L
            }
            val effectiveRawWeight = maxOf(
                existingTopRawWeight.coerceAtLeast(0L),
                rawExactWeight,
                rawCompoundWeight
            )
            if (!hasInvalidRawSyllable && effectiveRawWeight >= 1500L) {
                return@withBaseDb emptyList()
            }

            val resultsByText = LinkedHashMap<String, RichCandidate>()
            var sqliteProbes = 0

            for ((altRaw, editPenalty) in orderedVariants) {
                if (sqliteProbes >= MAX_SHUANGPIN_SQLITE_PROBES) break

                val altExp = ShuangpinDecoder.expandInputBySchema(altRaw, schema.id)
                if (altExp.syllables.size != expectedSyls) continue
                if (!hasInvalidRawSyllable && altExp.syllables == expanded.syllables) continue

                var allValid = true
                for (idx in altExp.syllables.indices) {
                    val syl = altExp.syllables[idx]
                    val allowOddInit = hasOddTrailing && idx == expectedSyls - 1 && syl in SHUANGPIN_ODD_LEADS
                    if (!allowOddInit && !isValidMandarinSyllable(syl, multiSyllable = multiSyl)) {
                        allValid = false
                        break
                    }
                }
                if (!allValid) continue

                sqliteProbes++
                val hits = queryCandidateWordsForSyllables(
                    sqlite = sqlite,
                    syllables = altExp.syllables,
                    hasOddTrailingInitial = hasOddTrailing && expectedSyls >= 2 && altExp.syllables.last() in SHUANGPIN_ODD_LEADS,
                    schemaId = schema.id,
                    rawCompoundWeight = rawCompoundWeight,
                    allowSingleSyllableFallback = false,
                    limit = 2
                )
                if (hits.isEmpty()) continue

                val commentText = "纠 ${altExp.inlinePreedit}"
                for ((rankIdx, hit) in hits.withIndex()) {
                    val w = hit.weight
                    val score = if (hasInvalidRawSyllable) {
                        if (w < 50L) continue
                        192.0 + log10(w.toDouble()) * 2.5 - editPenalty * 3.0 - rankIdx * 0.2
                    } else {
                        if (effectiveRawWeight >= 1500L || w < 1200L) continue
                        val margin = log10(w.toDouble()) - log10((effectiveRawWeight + 1L).toDouble())
                        if (margin < 1.6) continue
                        val base = if (effectiveRawWeight == 0L) 189.0 else 174.0
                        base + log10(w.toDouble()) * 2.2 - editPenalty * 2.5 - rankIdx * 0.2
                    }

                    val cand = RichCandidate(
                        id = "ac_sp_${altRaw}_${rankIdx}_${hit.word}",
                        text = hit.word,
                        comment = commentText,
                        score = score,
                        source = "lexicon_autocorrect",
                        consumedSyllables = rawSpanCount
                    )
                    val prev = resultsByText[cand.text]
                    if (prev == null || cand.score > prev.score) {
                        resultsByText[cand.text] = cand
                    }
                }
            }

            resultsByText.values
                .sortedByDescending { it.score }
                .take(limit)
        }
    }

    private fun queryQuanpinAutocorrect(
        rawInput: String,
        expanded: ExpandedInput,
        existingTopRawWeight: Long,
        limit: Int
    ): List<RichCandidate> {
        if (rawInput.length !in 3..16) return emptyList()
        val raw = lowercasePreservingLength(rawInput, 'v')
        if (!PURE_QUANPIN_REGEX.matches(raw)) return emptyList()

        val rawSpanCount = if (expanded.spans.isNotEmpty()) expanded.spans.size else expanded.syllables.size
        if (rawSpanCount == 0) return emptyList()

        val rawMultiSyl = expanded.syllables.size > 1
        var hasInvalidRawSyllable = false
        val priorityPositions = LinkedHashSet<Int>()

        for (span in expanded.spans) {
            val syl = span.syllable
            val suspiciousSingleConsonant = syl.length == 1 && syl != "a" && syl != "e" && syl != "o"
            if (suspiciousSingleConsonant || !isValidMandarinSyllable(syl, multiSyllable = rawMultiSyl)) {
                hasInvalidRawSyllable = true
                val start = (span.rawStart - 1).coerceAtLeast(0)
                val end = min(raw.lastIndex, span.rawEnd)
                for (pos in start..end) {
                    priorityPositions.add(pos)
                }
            }
        }

        val bestVariantPenalty = LinkedHashMap<String, Double>(64)

        fun registerVariant(candidate: String, penalty: Double) {
            if (candidate == raw || candidate.length !in 2..18) return
            val prev = bestVariantPenalty[candidate]
            if (prev == null || penalty < prev) {
                bestVariantPenalty[candidate] = penalty
            }
        }

        // 1. Missing / extra `g` or `h` (penalty 1.4)
        for (i in raw.indices) {
            val c = raw[i]
            if (c == 'n' && (i == raw.lastIndex || raw[i + 1] != 'g')) {
                // Missing `g` after `n` (e.g. `chuanqian` -> `chuangqian`, `shuan` -> `shuang`, `beijin` -> `beijing`)
                registerVariant(raw.substring(0, i + 1) + "g" + raw.substring(i + 1), 1.4)
            }
            if (c == 'g' && i > 0 && raw[i - 1] == 'n') {
                // Extra `g` after `n` (e.g. `xingwen` -> `xinwen`, `chuangqian` -> `chuanqian`)
                registerVariant(raw.removeRange(i, i + 1), 1.4)
            }
            if ((c == 'z' || c == 'c' || c == 's') && (i == raw.lastIndex || raw[i + 1] != 'h')) {
                // Missing `h` after `z`/`c`/`s` (e.g. `zongguo` -> `zhongguo`, `sanghai` -> `shanghai`)
                registerVariant(raw.substring(0, i + 1) + "h" + raw.substring(i + 1), 1.4)
            }
            if (c == 'h' && i > 0 && (raw[i - 1] == 'z' || raw[i - 1] == 'c' || raw[i - 1] == 's')) {
                // Extra `h` after `z`/`c`/`s` (e.g. `zhaijian` -> `zaijian`)
                registerVariant(raw.removeRange(i, i + 1), 1.4)
            }
        }

        // 2. Adjacent transpositions swap(i, i + 1) (penalty 1.5)
        for (i in 0 until raw.length - 1) {
            if (raw[i] != raw[i + 1]) {
                registerVariant(swapAdjacent(raw, i), 1.5)
            }
        }

        // 3. 1-character spatial neighbor substitutions (prioritizing invalid syllable boundaries, penalty 2.0)
        for (pos in priorityPositions) {
            val orig = raw[pos]
            for (nb in NEIGHBORS_ALPHA_ONLY[orig].orEmpty()) {
                registerVariant(replaceCharAt(raw, pos, nb), 2.0)
            }
        }
        for (pass in 0..1) {
            for (pos in raw.indices) {
                if (pos in priorityPositions) continue
                val orig = raw[pos]
                val origCoord = KEY_COORDS[orig]
                for (nb in NEIGHBORS_ALPHA_ONLY[orig].orEmpty()) {
                    val nbCoord = KEY_COORDS[nb]
                    val sameRow = origCoord != null && nbCoord != null && abs(origCoord.second - nbCoord.second) < 1e-6
                    if ((pass == 0 && sameRow) || (pass == 1 && !sameRow)) {
                        registerVariant(replaceCharAt(raw, pos, nb), 2.0)
                    }
                }
            }
        }

        val orderedVariants = bestVariantPenalty.entries
            .sortedBy { it.value }
            .map { VariantProbe(it.key, it.value) }

        return withBaseDb { sqlite ->
            val rawExactWeight = if (!hasInvalidRawSyllable) {
                if (expanded.syllables.size >= 2) {
                    queryExactBaseWords(
                        sqlite = sqlite,
                        pyClean = expanded.syllables.joinToString(""),
                        expectedSylStr = expanded.syllables.joinToString(" "),
                        limit = 1
                    ).firstOrNull()?.weight ?: 0L
                } else {
                    SINGLE_SYLLABLE_TOP_CHARS[expanded.syllables[0]]?.firstOrNull()?.weight ?: 0L
                }
            } else {
                0L
            }
            val rawCompoundWeight = if (!hasInvalidRawSyllable && expanded.syllables.size == 4) {
                queryTwoByTwoCompound(sqlite, expanded.syllables)?.weight ?: 0L
            } else {
                0L
            }
            val effectiveRawWeight = maxOf(
                existingTopRawWeight.coerceAtLeast(0L),
                rawExactWeight,
                rawCompoundWeight
            )

            val resultsByText = LinkedHashMap<String, RichCandidate>()
            var sqliteProbes = 0

            for ((altRaw, editPenalty) in orderedVariants) {
                if (sqliteProbes >= MAX_QUANPIN_SQLITE_PROBES) break

                val altExp = ShuangpinDecoder.expandInputBySchema(altRaw, "quanpin")
                if (altExp.syllables.isEmpty()) continue
                if (!hasInvalidRawSyllable && altExp.syllables == expanded.syllables) continue

                val altMultiSyl = altExp.syllables.size > 1
                val allValid = altExp.syllables.all { syl ->
                    val validSingleVowel = syl.length > 1 || syl == "a" || syl == "e" || syl == "o"
                    validSingleVowel && isValidMandarinSyllable(syl, multiSyllable = altMultiSyl)
                }
                if (!allValid) continue

                sqliteProbes++
                val hits = queryCandidateWordsForSyllables(
                    sqlite = sqlite,
                    syllables = altExp.syllables,
                    hasOddTrailingInitial = false,
                    schemaId = "quanpin",
                    rawCompoundWeight = rawCompoundWeight,
                    allowSingleSyllableFallback = altExp.syllables.size == 1 &&
                        (hasInvalidRawSyllable || effectiveRawWeight < 1500L),
                    limit = 2
                )
                if (hits.isEmpty()) continue

                val commentText = "纠 ${altExp.displayPreedit}"

                for ((rankIdx, hit) in hits.withIndex()) {
                    val w = hit.weight
                    val score = when {
                        effectiveRawWeight == 0L || hasInvalidRawSyllable -> {
                            if (w < 50L) continue
                            191.0 + min(8.0, log10(w.toDouble()) * 1.8) - editPenalty * 2.0 - rankIdx * 0.3
                        }
                        effectiveRawWeight >= 3000L -> {
                            // Strong exact word already exists: only keep high-frequency low-edit alternatives ranked below exact words.
                            if (editPenalty > 1.6 || w < max(3000L, effectiveRawWeight / 2L)) continue
                            166.0 + min(3.5, log10(w.toDouble()) * 0.7) - editPenalty * 1.5 - rankIdx * 0.3
                        }
                        else -> {
                            if (w < 600L) continue
                            val margin = log10(w.toDouble()) - log10((effectiveRawWeight + 1L).toDouble())
                            if (margin < 1.2) continue
                            178.0 + min(6.0, log10(w.toDouble()) * 1.6) - editPenalty * 2.0 - rankIdx * 0.3
                        }
                    }

                    val cand = RichCandidate(
                        id = "ac_qp_${altRaw}_${rankIdx}_${hit.word}",
                        text = hit.word,
                        comment = commentText,
                        score = score,
                        source = "lexicon_autocorrect",
                        consumedSyllables = rawSpanCount
                    )
                    val prev = resultsByText[cand.text]
                    if (prev == null || cand.score > prev.score) {
                        resultsByText[cand.text] = cand
                    }
                }
            }

            resultsByText.values
                .sortedByDescending { it.score }
                .take(limit)
        }
    }

    private fun queryCandidateWordsForSyllables(
        sqlite: SQLiteDatabase?,
        syllables: List<String>,
        hasOddTrailingInitial: Boolean,
        schemaId: String,
        rawCompoundWeight: Long,
        allowSingleSyllableFallback: Boolean,
        limit: Int
    ): List<WordHit> {
        if (syllables.isEmpty()) return emptyList()

        if (hasOddTrailingInitial && syllables.size >= 2) {
            return queryTrailingInitialWords(
                sqlite = sqlite,
                prefixSyllables = syllables.dropLast(1),
                tailInitial = syllables.last(),
                schemaId = schemaId,
                limit = limit
            )
        }

        val pyClean = syllables.joinToString("")
        val expectedSylStr = syllables.joinToString(" ")
        val exactHits = queryExactBaseWords(sqlite, pyClean, expectedSylStr, limit)
        if (exactHits.isNotEmpty()) {
            return exactHits
        }

        // Fast 2+2 compound rescue for 4-syllable phrases not stored monolithically in base_words (e.g. `至于如何`)
        if (syllables.size == 4) {
            val compound = queryTwoByTwoCompound(sqlite, syllables)
            if (compound != null && compound.weight > rawCompoundWeight * 10L) {
                return listOf(compound)
            }
        }

        if (allowSingleSyllableFallback && syllables.size == 1) {
            return SINGLE_SYLLABLE_TOP_CHARS[pyClean].orEmpty().take(limit)
        }

        return emptyList()
    }

    private fun queryExactBaseWords(
        sqlite: SQLiteDatabase?,
        pyClean: String,
        expectedSylStr: String,
        limit: Int
    ): List<WordHit> {
        if (pyClean.isEmpty()) return emptyList()
        if (sqlite != null && hasBaseWordsTable) {
            val rows = ArrayList<WordHit>(limit)
            val fetchLimit = max(limit * 2, 4)
            runCatching {
                sqlite.rawQuery(
                    "SELECT word, weight, syls FROM base_words WHERE py = ? ORDER BY rank ASC LIMIT ?",
                    arrayOf(pyClean, fetchLimit.toString())
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val word = cursor.getString(0) ?: continue
                        val weight = cursor.getLong(1)
                        val syls = cursor.getString(2).orEmpty()
                        if (syls.isNotEmpty() && expectedSylStr.isNotEmpty() && syls != expectedSylStr) {
                            continue
                        }
                        rows.add(WordHit(word, weight, syls))
                        if (rows.size >= limit) break
                    }
                }
            }
            return rows
        }

        return BOOTSTRAP_BASE_WORDS[pyClean]
            .orEmpty()
            .filter { it.syls.isEmpty() || expectedSylStr.isEmpty() || it.syls == expectedSylStr }
            .take(limit)
    }

    private fun queryTwoByTwoCompound(
        sqlite: SQLiteDatabase?,
        syllables: List<String>
    ): WordHit? {
        if (syllables.size != 4) return null
        val leftSyls = syllables.subList(0, 2)
        val rightSyls = syllables.subList(2, 4)
        val leftHit = queryExactBaseWords(
            sqlite = sqlite,
            pyClean = leftSyls.joinToString(""),
            expectedSylStr = leftSyls.joinToString(" "),
            limit = 1
        ).firstOrNull() ?: return null
        if (leftHit.weight < 1500L) return null

        val rightHit = queryExactBaseWords(
            sqlite = sqlite,
            pyClean = rightSyls.joinToString(""),
            expectedSylStr = rightSyls.joinToString(" "),
            limit = 1
        ).firstOrNull() ?: return null
        if (rightHit.weight < 1500L) return null

        return WordHit(
            word = leftHit.word + rightHit.word,
            weight = min(leftHit.weight, rightHit.weight),
            syls = syllables.joinToString(" ")
        )
    }

    private fun queryTrailingInitialWords(
        sqlite: SQLiteDatabase?,
        prefixSyllables: List<String>,
        tailInitial: String,
        schemaId: String,
        limit: Int
    ): List<WordHit> {
        val prefixKey = prefixSyllables.joinToString("") + tailInitial
        val expectedSylCount = prefixSyllables.size + 1
        val skipRetroflex = schemaId != "quanpin" &&
            (tailInitial == "z" || tailInitial == "c" || tailInitial == "s")

        if (sqlite != null && hasBaseWordsTable) {
            val upperBound = prefixKey + "\uffff"
            val maxPyLen = prefixKey.length + 5
            val out = ArrayList<WordHit>(limit)
            runCatching {
                val sql = if (skipRetroflex) {
                    """
                    SELECT word, weight, syls
                    FROM base_words
                    WHERE py >= ? AND py < ? AND (py < ? OR py >= ?) AND length(py) <= CAST(? AS INTEGER) AND rank < 4
                    ORDER BY weight DESC
                    LIMIT 24
                    """.trimIndent()
                } else {
                    """
                    SELECT word, weight, syls
                    FROM base_words
                    WHERE py >= ? AND py < ? AND length(py) <= CAST(? AS INTEGER) AND rank < 4
                    ORDER BY weight DESC
                    LIMIT 24
                    """.trimIndent()
                }
                val args = if (skipRetroflex) {
                    arrayOf(prefixKey, upperBound, "${prefixKey}h", "${prefixKey}i", maxPyLen.toString())
                } else {
                    arrayOf(prefixKey, upperBound, maxPyLen.toString())
                }
                sqlite.rawQuery(sql, args).use { cursor ->
                    while (cursor.moveToNext()) {
                        val word = cursor.getString(0) ?: continue
                        val weight = cursor.getLong(1)
                        val syls = cursor.getString(2).orEmpty()
                        if (syls.isEmpty()) continue
                        val parts = syls.split(' ')
                        if (parts.size != expectedSylCount) continue
                        var ok = true
                        for (i in prefixSyllables.indices) {
                            if (parts[i] != prefixSyllables[i]) {
                                ok = false
                                break
                            }
                        }
                        if (!ok) continue
                        val lastPart = parts.last()
                        if (!lastPart.startsWith(tailInitial)) continue
                        if (skipRetroflex && lastPart.startsWith("${tailInitial}h")) {
                            continue
                        }
                        out.add(WordHit(word, weight, syls))
                        if (out.size >= limit) break
                    }
                }
            }
            return out
        }

        val out = ArrayList<WordHit>(limit)
        for ((py, hits) in BOOTSTRAP_BASE_WORDS) {
            if (py.startsWith(prefixKey) && py.length <= prefixKey.length + 5) {
                for (hit in hits) {
                    val parts = hit.syls.split(' ')
                    if (parts.size == expectedSylCount &&
                        parts.dropLast(1) == prefixSyllables &&
                        parts.last().startsWith(tailInitial) &&
                        !(skipRetroflex && parts.last().startsWith("${tailInitial}h"))
                    ) {
                        out.add(hit)
                        if (out.size >= limit) return out
                    }
                }
            }
        }
        return out
    }

    /**
     * Records user bigram transition `(prevWord -> currentWord)` when two Chinese commits occur sequentially.
     */
    fun recordUserBigram(prevWord: String, currentWord: String) {
        if (closed) return
        val cleanPrev = sanitizeChineseWord(prevWord)
        val cleanCurr = sanitizeChineseWord(currentWord)
        if (cleanPrev.isEmpty() || cleanCurr.isEmpty()) return

        val prevCount = cleanPrev.codePointCount(0, cleanPrev.length)
        val currCount = cleanCurr.codePointCount(0, cleanCurr.length)
        if (prevCount !in 1..MAX_BIGRAM_WORD_CODEPOINTS || currCount !in 1..MAX_BIGRAM_WORD_CODEPOINTS) {
            return
        }

        val now = System.currentTimeMillis()
        memoryUserBigrams
            .computeIfAbsent(cleanPrev) { ConcurrentHashMap() }
            .compute(cleanCurr) { _, existing ->
                BigramStat(hits = (existing?.hits ?: 0) + 1, updatedAt = now)
            }

        synchronized(userLock) {
            if (closed) return
            val sqlite = ensureUserDbOpenLocked() ?: return
            runCatching {
                execSqlWithBusyRetry {
                    sqlite.execSQL(
                        """
                        INSERT OR REPLACE INTO user_bigrams (prev_word, next_word, hits, updated_at)
                        VALUES (
                            ?,
                            ?,
                            COALESCE((SELECT hits FROM user_bigrams WHERE prev_word = ? AND next_word = ?), 0) + 1,
                            ?
                        )
                        """.trimIndent(),
                        arrayOf<Any>(cleanPrev, cleanCurr, cleanPrev, cleanCurr, now)
                    )
                }
            }
        }
    }

    /**
     * Predicts next Chinese words / Classical Poetry next clause immediately after committing text
     * (e.g. `床前明月光` -> `疑是地上霜`, `落霞与孤鹜齐飞` -> `秋水共长天一色`, `已经` -> `训练`, `完成`, `开始`).
     */
    fun predictNextWords(
        recentContext: String,
        lastCommittedWord: String = "",
        limit: Int = 10
    ): List<RichCandidate> {
        if (closed || limit <= 0) return emptyList()

        val tailFromContext = extractCleanHanziTail(recentContext)
        val cleanLastCommitted = sanitizeChineseWord(lastCommittedWord)
        val cleanTail = tailFromContext.ifEmpty { extractCleanHanziTail(lastCommittedWord) }
        if (cleanTail.isEmpty() && cleanLastCommitted.isEmpty()) {
            return emptyList()
        }

        val out = LinkedHashMap<String, RichCandidate>()

        fun upsert(cand: RichCandidate) {
            if (cand.text.isEmpty()) return
            val prev = out[cand.text]
            if (prev == null || cand.score > prev.score) {
                out[cand.text] = cand
            }
        }

        val tailCodePoints = toCodePointStrings(cleanTail)
        val tailLen = tailCodePoints.size

        // 1. User bigrams (`user_bigrams WHERE prev_word = ? ORDER BY hits DESC, updated_at DESC LIMIT 4`)
        val userLookupKeys = LinkedHashSet<String>(6)
        if (cleanLastCommitted.isNotEmpty()) {
            userLookupKeys.add(cleanLastCommitted)
        }
        if (tailLen > 0) {
            for (len in min(4, tailLen) downTo 1) {
                userLookupKeys.add(tailCodePoints.subList(tailLen - len, tailLen).joinToString(""))
            }
        }

        for ((keyOrder, prevKey) in userLookupKeys.withIndex()) {
            val userWords = queryUserBigrams(prevKey, limit = 4)
            for ((idx, nextWord) in userWords.withIndex()) {
                upsert(
                    RichCandidate(
                        id = "ub_${keyOrder}_${idx}_$nextWord",
                        text = nextWord,
                        score = 235.0 - idx * 3.0 - keyOrder * 2.0,
                        source = "user_dict"
                    )
                )
            }
            if (keyOrder == 0 && userWords.isNotEmpty() && cleanLastCommitted.isNotEmpty()) break
        }

        // 2 & 3. SQLite `next_words` + built-in Classical Poetry Couplets & Conversational Bigrams fallback
        // Try longest suffixes of `cleanTail` first: Classical Poetry lines (10/9 downTo 5), then 4, 3, 2, 1.
        if (tailLen > 0) {
            withBaseDb { sqlite ->
                var firstShortSuffixLen = -1
                val maxSuffixLen = min(10, tailLen)

                for (len in maxSuffixLen downTo 1) {
                    val suffix = tailCodePoints.subList(tailLen - len, tailLen).joinToString("")
                    val dbHits = queryNextWordsFromDb(sqlite, suffix, limit = 8)

                    if (len >= 5) {
                        if (dbHits.isNotEmpty()) {
                            for (hit in dbHits) {
                                upsert(
                                    RichCandidate(
                                        id = "nw_poem_${len}_${hit.rank}_${hit.word}",
                                        text = hit.word,
                                        comment = "诗句",
                                        score = 245.0 - hit.rank * 2.0,
                                        source = "lexicon_exact"
                                    )
                                )
                            }
                        }
                        CURATED_POETRY_COUPLETS[suffix]?.forEachIndexed { idx, clause ->
                            upsert(
                                RichCandidate(
                                    id = "fb_poem_${len}_${idx}_$clause",
                                    text = clause,
                                    comment = "诗句",
                                    score = 245.0 - idx * 2.0,
                                    source = "lexicon_exact"
                                )
                            )
                        }
                    } else {
                        val fallbackWords = if (dbHits.isEmpty()) {
                            CURATED_POETRY_COUPLETS[suffix]?.let { poemList ->
                                poemList.forEachIndexed { idx, clause ->
                                    upsert(
                                        RichCandidate(
                                            id = "fb_poem4_${idx}_$clause",
                                            text = clause,
                                            comment = "诗句",
                                            score = 242.0 - idx * 2.0,
                                            source = "lexicon_exact"
                                        )
                                    )
                                }
                            }
                            CURATED_CONVERSATIONAL_BIGRAMS[suffix].orEmpty()
                        } else {
                            emptyList()
                        }

                        if (dbHits.isNotEmpty() || fallbackWords.isNotEmpty()) {
                            if (firstShortSuffixLen == -1) {
                                firstShortSuffixLen = len
                            }
                            val suffixBackoff = (firstShortSuffixLen - len).coerceAtLeast(0) * 12.0

                            for (hit in dbHits) {
                                upsert(
                                    RichCandidate(
                                        id = "nw_${len}_${hit.rank}_${hit.word}",
                                        text = hit.word,
                                        score = 210.0 - hit.rank * 3.0 - suffixBackoff,
                                        source = "lexicon_exact"
                                    )
                                )
                            }
                            for ((idx, word) in fallbackWords.withIndex()) {
                                upsert(
                                    RichCandidate(
                                        id = "fb_nw_${len}_${idx}_$word",
                                        text = word,
                                        score = 210.0 - idx * 3.0 - suffixBackoff,
                                        source = "lexicon_exact"
                                    )
                                )
                            }
                        }
                    }

                    if (out.size >= limit + 4 && firstShortSuffixLen != -1) {
                        break
                    }
                }
            }
        }

        return out.values
            .sortedByDescending { it.score }
            .take(limit)
    }

    /**
     * Returns contextual personalization & bigram score boosts (`word -> deltaScore`)
     * while actively typing Pinyin/Shuangpin, combining:
     * 1. Learned `user_bigrams` (`prev_word -> next_word`, +24..34 pts) so personal phrasing
     *    habits (e.g. `属于` -> `极其` over `及其`) adapt immediately on the next occurrence.
     * 2. Bundled `next_words` & classical couplet continuations (+8..12 pts).
     */
    fun queryContextualCandidateBoosts(
        lastWord: String,
        surroundingTail: String = ""
    ): Map<String, Double> {
        if (closed) return emptyMap()
        val boosts = HashMap<String, Double>(24)

        fun mergeBoost(word: String, delta: Double) {
            if (word.isEmpty() || delta <= 0.0) return
            val prev = boosts[word]
            if (prev == null || delta > prev) {
                boosts[word] = delta
            }
        }

        val cleanPrev = sanitizeChineseWord(lastWord)
        if (cleanPrev.isNotEmpty()) {
            synchronized(userLock) {
                if (!closed) {
                    val sqlite = ensureUserDbOpenLocked()
                    var dbOk = false
                    if (sqlite != null) {
                        dbOk = runCatching {
                            sqlite.rawQuery(
                                """
                                SELECT next_word, hits
                                FROM user_bigrams
                                WHERE prev_word = ?
                                ORDER BY hits DESC, updated_at DESC
                                LIMIT 16
                                """.trimIndent(),
                                arrayOf(cleanPrev)
                            ).use { cursor ->
                                var idx = 0
                                while (cursor.moveToNext()) {
                                    val w = cursor.getString(0) ?: continue
                                    val hits = cursor.getLong(1).coerceAtLeast(1L)
                                    val b = 24.0 + min(10.0, kotlin.math.ln(hits + 1.0) * 4.5) - idx * 1.2
                                    mergeBoost(w, b)
                                    idx++
                                }
                            }
                            true
                        }.getOrDefault(false)
                    }
                    if (!dbOk) {
                        memoryUserBigrams[cleanPrev]?.entries
                            ?.sortedByDescending { it.value.hits }
                            ?.take(12)
                            ?.forEachIndexed { idx, (w, stat) ->
                                val b = 24.0 + min(10.0, kotlin.math.ln(stat.hits + 1.0) * 4.5) - idx * 1.2
                                mergeBoost(w, b)
                            }
                    }
                }
            }
        }

        val rawTail = if (surroundingTail.isNotEmpty()) surroundingTail else cleanPrev
        val cleanTail = extractCleanHanziTail(rawTail)
        if (cleanTail.isNotEmpty()) {
            val tailCps = toCodePointStrings(cleanTail)
            val tailLen = tailCps.size
            val maxSuffix = min(7, tailLen)
            withBaseDb { sqlite ->
                var matchedAny = false
                for (len in maxSuffix downTo 1) {
                    val suffix = tailCps.subList(tailLen - len, tailLen).joinToString("")
                    CURATED_POETRY_COUPLETS[suffix]?.forEachIndexed { idx, clause ->
                        mergeBoost(clause, 16.0 - idx * 2.0)
                        matchedAny = true
                    }
                    val dbHits = queryNextWordsFromDb(sqlite, suffix, limit = 8)
                    if (dbHits.isNotEmpty()) {
                        for (hit in dbHits) {
                            mergeBoost(hit.word, (11.5 - hit.rank * 1.1).coerceAtLeast(3.0))
                        }
                        matchedAny = true
                    } else {
                        CURATED_CONVERSATIONAL_BIGRAMS[suffix]?.forEachIndexed { idx, w ->
                            mergeBoost(w, (10.5 - idx * 1.2).coerceAtLeast(3.0))
                            matchedAny = true
                        }
                    }
                    if (matchedAny && len <= 4) break
                }
            }
        }

        return boosts
    }

    private fun queryUserBigrams(prevWord: String, limit: Int): List<String> {
        if (closed || prevWord.isEmpty() || limit <= 0) return emptyList()
        synchronized(userLock) {
            if (closed) return emptyList()
            val sqlite = ensureUserDbOpenLocked()
            if (sqlite != null) {
                val dbResults = ArrayList<String>(limit)
                val queriedOk = runCatching {
                    sqlite.rawQuery(
                        """
                        SELECT next_word
                        FROM user_bigrams
                        WHERE prev_word = ?
                        ORDER BY hits DESC, updated_at DESC
                        LIMIT ?
                        """.trimIndent(),
                        arrayOf(prevWord, limit.toString())
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            val w = cursor.getString(0)
                            if (!w.isNullOrEmpty()) {
                                dbResults.add(w)
                            }
                        }
                    }
                    true
                }.getOrDefault(false)
                if (queriedOk) {
                    return dbResults
                }
            }
        }

        val memMap = memoryUserBigrams[prevWord] ?: return emptyList()
        return memMap.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, BigramStat>> { it.value.hits }
                    .thenByDescending { it.value.updatedAt }
            )
            .take(limit)
            .map { it.key }
    }

    private fun queryNextWordsFromDb(
        sqlite: SQLiteDatabase?,
        prev: String,
        limit: Int
    ): List<NextWordHit> {
        if (sqlite == null || !hasNextWordsTable || prev.isEmpty() || limit <= 0) {
            return emptyList()
        }
        val out = ArrayList<NextWordHit>(limit)
        runCatching {
            sqlite.rawQuery(
                "SELECT rank, word, weight FROM next_words WHERE prev = ? ORDER BY rank ASC LIMIT ?",
                arrayOf(prev, limit.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val rank = cursor.getInt(0)
                    val word = cursor.getString(1) ?: continue
                    val weight = cursor.getLong(2)
                    if (word.isNotEmpty()) {
                        out.add(NextWordHit(rank = rank, word = word, weight = weight))
                    }
                }
            }
        }
        return out
    }

    private fun isVariationSelector(cp: Int): Boolean {
        return (cp in 0xFE00..0xFE0F) || (cp in 0xE0100..0xE01EF)
    }

    private fun isIgnorableBoundaryCodePoint(cp: Int, charCount: Int, firstChar: Char): Boolean {
        if (charCount == 1 && Character.isSurrogate(firstChar)) return true
        if (isVariationSelector(cp)) return true
        if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) return true
        return when (Character.getType(cp).toByte()) {
            Character.CONTROL,
            Character.FORMAT,
            Character.SURROGATE,
            Character.SPACE_SEPARATOR,
            Character.LINE_SEPARATOR,
            Character.PARAGRAPH_SEPARATOR,
            Character.DASH_PUNCTUATION,
            Character.START_PUNCTUATION,
            Character.END_PUNCTUATION,
            Character.CONNECTOR_PUNCTUATION,
            Character.OTHER_PUNCTUATION,
            Character.INITIAL_QUOTE_PUNCTUATION,
            Character.FINAL_QUOTE_PUNCTUATION -> true
            else -> cp == '~'.code || cp == '～'.code
        }
    }

    private fun extractCleanHanziTail(context: String): String {
        if (context.isEmpty()) return ""
        var end = context.length
        while (end > 0) {
            val cp = Character.codePointBefore(context, end)
            val charCount = Character.charCount(cp)
            val firstChar = context[end - charCount]
            if (isIgnorableBoundaryCodePoint(cp, charCount, firstChar)) {
                end -= charCount
            } else {
                break
            }
        }
        if (end <= 0) return ""

        val reversedCodePoints = ArrayList<Int>(16)
        var cursor = end
        while (cursor > 0) {
            val cp = Character.codePointBefore(context, cursor)
            val charCount = Character.charCount(cp)
            val firstChar = context[cursor - charCount]
            if (charCount == 1 && Character.isSurrogate(firstChar)) {
                break
            }
            if (isVariationSelector(cp)) {
                cursor -= charCount
                continue
            }
            if (isHanziCodePoint(cp)) {
                reversedCodePoints.add(cp)
                cursor -= charCount
            } else {
                break
            }
        }
        if (reversedCodePoints.isEmpty()) return ""

        val sb = StringBuilder(reversedCodePoints.size * 2)
        for (i in reversedCodePoints.lastIndex downTo 0) {
            sb.appendCodePoint(reversedCodePoints[i])
        }
        return sb.toString()
    }

    private fun isTrimBoundaryOrEmojiCodePoint(cp: Int, charCount: Int, firstChar: Char): Boolean {
        if (isIgnorableBoundaryCodePoint(cp, charCount, firstChar)) return true
        return when (Character.getType(cp).toByte()) {
            Character.OTHER_SYMBOL,
            Character.MODIFIER_SYMBOL,
            Character.MATH_SYMBOL,
            Character.CURRENCY_SYMBOL -> true
            else -> false
        }
    }

    private fun sanitizeChineseWord(word: String): String {
        if (word.isEmpty()) return ""
        var start = 0
        while (start < word.length) {
            val cp = word.codePointAt(start)
            val charCount = Character.charCount(cp)
            if (isTrimBoundaryOrEmojiCodePoint(cp, charCount, word[start])) {
                start += charCount
            } else {
                break
            }
        }
        var end = word.length
        while (end > start) {
            val cp = Character.codePointBefore(word, end)
            val charCount = Character.charCount(cp)
            if (isTrimBoundaryOrEmojiCodePoint(cp, charCount, word[end - charCount])) {
                end -= charCount
            } else {
                break
            }
        }
        if (start >= end) return ""

        val sb = StringBuilder(end - start)
        var hasHanzi = false
        var i = start
        while (i < end) {
            val cp = word.codePointAt(i)
            val charCount = Character.charCount(cp)
            val firstChar = word[i]
            i += charCount
            if (charCount == 1 && Character.isSurrogate(firstChar)) continue
            if (isVariationSelector(cp) || Character.isISOControl(cp)) continue
            if (isHanziCodePoint(cp)) {
                hasHanzi = true
                sb.appendCodePoint(cp)
            } else if (Character.isLetterOrDigit(cp)) {
                sb.appendCodePoint(cp)
            } else {
                return ""
            }
        }
        return if (hasHanzi) sb.toString() else ""
    }

    private fun isHanziCodePoint(cp: Int): Boolean {
        if (cp in 0xD800..0xDFFF) return false
        return cp == 0x3007 ||
            (cp in 0x3400..0x4DBF) ||
            (cp in 0x4E00..0x9FFF) ||
            (cp in 0xF900..0xFAFF) ||
            (cp in 0x20000..0x2EE5F) ||
            (cp in 0x2F800..0x2FA1F) ||
            (cp in 0x30000..0x323AF) ||
            Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
    }

    private fun toCodePointStrings(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val list = ArrayList<String>(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            if (!(charCount == 1 && Character.isSurrogate(text[i]))) {
                list.add(String(Character.toChars(cp)))
            }
            i += charCount
        }
        return list
    }

    private fun swapAdjacent(s: String, index: Int): String {
        val chars = s.toCharArray()
        val tmp = chars[index]
        chars[index] = chars[index + 1]
        chars[index + 1] = tmp
        return String(chars)
    }

    private fun replaceCharAt(s: String, index: Int, replacement: Char): String {
        val chars = s.toCharArray()
        chars[index] = replacement
        return String(chars)
    }

    override fun close() {
        closed = true
        val oldBase = synchronized(baseLock) {
            val b = baseDb
            baseDb = null
            baseOpenedLength = -1L
            baseOpenedMtime = -1L
            hasBaseWordsTable = false
            hasNextWordsTable = false
            b
        }
        runCatching { oldBase?.close() }
        val oldUser = synchronized(userLock) {
            val u = userDb
            userDb = null
            u
        }
        runCatching { oldUser?.close() }
    }
}
