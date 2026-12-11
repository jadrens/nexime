package dev.nexime.ime

import android.database.sqlite.SQLiteDatabase
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

/**
 * Curated emergency Classical Chinese Poetry next-clause map (48 famous verses).
 */
private val NEXTWORD_CURATED_POETRY_COUPLETS: Map<String, List<String>> = mapOf(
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
 * Curated Chinese Idiom & Proverb / Xiehouyu next-clause completions
 * (checked alongside [NEXTWORD_CURATED_POETRY_COUPLETS] in [predictNextWords] and contextual boosts).
 */
private val NEXTWORD_CURATED_IDIOM_AND_PROVERB_COMPLETIONS: Map<String, List<String>> = mapOf(
    "一帆" to listOf("风顺"),
    "画蛇" to listOf("添足"),
    "班门" to listOf("弄斧"),
    "心想" to listOf("事成"),
    "万事" to listOf("如意", "大吉", "俱备"),
    "破釜" to listOf("沉舟"),
    "卧薪" to listOf("尝胆"),
    "守株" to listOf("待兔"),
    "亡羊" to listOf("补牢"),
    "对牛" to listOf("弹琴"),
    "井底" to listOf("之蛙"),
    "狐假" to listOf("虎威"),
    "指鹿" to listOf("为马"),
    "掩耳" to listOf("盗铃"),
    "刻舟" to listOf("求剑"),
    "叶公" to listOf("好龙"),
    "胸有" to listOf("成竹"),
    "马到" to listOf("成功"),
    "恭喜" to listOf("发财"),
    "大吉" to listOf("大利"),
    "财源" to listOf("广进", "滚滚"),
    "步步" to listOf("高升", "为营"),
    "蒸蒸" to listOf("日上"),
    "前程" to listOf("似锦"),
    "美梦" to listOf("成真"),
    "吉星" to listOf("高照"),
    "笑口" to listOf("常开"),
    "既来之" to listOf("则安之"),
    "塞翁失马" to listOf("焉知非福"),
    "八仙过海" to listOf("各显神通"),
    "近朱者赤" to listOf("近墨者黑"),
    "一言既出" to listOf("驷马难追"),
    "不入虎穴" to listOf("焉得虎子"),
    "千里之行" to listOf("始于足下"),
    "知己知彼" to listOf("百战不殆"),
    "己所不欲" to listOf("勿施于人"),
    "物极必反" to listOf("否极泰来"),
    "水能载舟" to listOf("亦能覆舟"),
    "青出于蓝" to listOf("而胜于蓝"),
    "冰冻三尺" to listOf("非一日之寒"),
    "读万卷书" to listOf("行万里路"),
    "百闻不如" to listOf("一见"),
    "身体健康" to listOf("万事如意"),
    "台上一分钟" to listOf("台下十年功"),
    "三个臭皮匠" to listOf("顶个诸葛亮"),
    "一寸光阴一寸金" to listOf("寸金难买寸光阴")
)

private val NEXTWORD_TRAILING_PUNCT_STOP_CHARS = setOf(
    '？', '?', '！', '!', '。', '.', '，', ',', '；', ';', '：', ':', '、',
    '～', '~', '…', '—', '“', '”', '‘', '’', '"', '\'',
    '（', '(', '《', '【', '[', '{', '「', '『'
)

private val NEXTWORD_CLAUSE_BOUNDARY_CHARS = setOf(
    '，', ',', '。', '.', '？', '?', '！', '!', '；', ';', '：', ':', '\n', '\r'
)

private val NEXTWORD_A_NOT_A_QUESTION_REGEX = Regex("([\\u4e00-\\u9fff])[不没]\\1")

private val NEXTWORD_DECLARATIVE_QUESTION_EXCEPTIONS = listOf(
    "不管什么", "无论什么", "不论什么", "不管怎么", "无论怎么", "不论怎么",
    "不管哪", "无论哪", "不管谁", "无论谁", "没什么", "不怎么", "没有什么", "不知怎么"
)

private val NEXTWORD_STRONG_QUESTION_SUFFIXES = listOf(
    "干嘛", "干啥", "在吗", "是吗", "好吗", "行吗", "对吗", "可以吗", "能行吗",
    "咋了", "怎么了", "怎么啦", "怎么回事", "怎么办", "怎么样", "咋办", "咋样", "咋回事",
    "什么意思", "什么鬼", "什么情况", "啥意思", "啥情况", "为什么呀", "为什么啊",
    "在哪里", "在哪儿", "在哪", "去哪", "去哪儿", "去哪里", "多少钱", "几点了", "几点钟",
    "是谁", "谁啊", "谁呀", "真的假的", "不会吧", "不是吧", "是吧", "对吧", "可以吧",
    "行不行", "好不好", "是不是", "对不对", "能不能", "可不可以", "有没有", "要不要", "去不去"
)

private val NEXTWORD_QUESTION_KEYWORDS = listOf(
    "什么", "怎么", "为什么", "为啥", "为何", "干嘛", "干啥", "啥意思",
    "哪里", "哪儿", "哪个", "哪些", "哪位", "在哪", "去哪",
    "多少", "几点", "几个", "几天", "多久", "多远", "多大", "是谁", "谁啊", "谁呀",
    "难道", "莫非", "岂不是", "可否"
)

private val NEXTWORD_SHORT_QUESTION_OPENERS = setOf(
    "什么", "怎么", "为什么", "为啥", "为何", "哪儿", "哪里", "哪个", "谁", "多少", "几点", "多久", "啥"
)

private val NEXTWORD_COLON_INTRO_SUFFIXES = listOf(
    "如下", "比如", "例如", "譬如", "注意", "提示", "总结", "结论", "原因如下", "具体如下"
)

private val NEXTWORD_ELLIPSIS_CLAUSES = setOf(
    "无语", "算了", "好吧", "行吧", "唉", "哎", "额", "呃", "一言难尽", "行叭"
)

private val NEXTWORD_ELLIPSIS_SUFFIXES = listOf("无语了", "算了吧", "好吧")

private val NEXTWORD_EXCLAMATORY_CLAUSES = setOf(
    "太好了", "太棒了", "太强了", "太酷了", "真棒", "真厉害", "厉害", "牛逼",
    "卧槽", "我靠", "我去", "救命", "天哪", "妈呀", "好家伙", "绝了", "离谱",
    "加油", "冲鸭", "冲呀", "生日快乐", "新年快乐", "节日快乐", "恭喜", "祝贺",
    "谢谢", "多谢", "非常感谢", "辛苦了", "辛苦啦", "麻烦了", "拜托了",
    "好的", "好哒", "好滴", "好嘞", "收到", "明白", "没问题", "搞定",
    "晚安", "早安", "早上好", "晚上好", "拜拜", "再见",
    "哈哈", "哈哈哈", "哈哈哈哈", "嘿嘿", "呜呜"
)

private val NEXTWORD_EXCLAMATORY_SUFFIXES = listOf(
    "太好了", "太棒了", "太强了", "辛苦了", "谢谢你", "多谢啦", "没问题", "生日快乐", "新年快乐"
)

private val NEXTWORD_EXCLAMATORY_FINAL_PARTICLES = setOf('啦', '哇', '耶', '喔', '噢')

private val NEXTWORD_DISCOURSE_COMMA_CLAUSES = setOf(
    "首先", "其次", "再次", "最后", "第一", "第二", "第三",
    "总之", "总而言之", "但是", "不过", "然而", "所以", "因此",
    "而且", "并且", "另外", "此外", "其实", "事实上", "说实话", "老实说", "顺便说一下"
)

private val NEXTWORD_DANGLING_STRUCTURAL_PARTICLES = setOf(
    '的', '地', '得', '在', '和', '与', '或', '及', '把', '被', '给', '对', '从', '向', '往', '比', '很', '更', '最'
)


/**
 * Curated emergency conversational Mandarin next-word bigrams (~48 top starters).
 */
private val NEXTWORD_CURATED_CONVERSATIONAL_BIGRAMS: Map<String, List<String>> = mapOf(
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

internal fun PhoneticAutocorrectAndNextWordEngine.preloadUserBigrams(sqlite: SQLiteDatabase) {
    val startGen = clearGeneration.get()
    synchronized(userLock) {
        if (closed || !sqlite.isOpen) return
        runCatching {
            sqlite.rawQuery(
                """
                SELECT prev_word, next_word, hits, updated_at
                FROM user_bigrams
                ORDER BY hits DESC, updated_at DESC
                LIMIT ?
                """.trimIndent(),
                arrayOf(PhoneticAutocorrectAndNextWordEngine.MAX_PRELOAD_USER_BIGRAMS.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    if (closed || clearGeneration.get() != startGen) return
                    val prev = cursor.getString(0) ?: continue
                    val next = cursor.getString(1) ?: continue
                    if (prev.isEmpty() || next.isEmpty()) continue
                    if (prev in preInitDeletedWords || next in preInitDeletedWords) continue
                    if ((prev to next) in preInitDeletedPairs) continue
                    val dbHits = cursor.getInt(2).coerceAtLeast(1)
                    val dbUpdatedAt = cursor.getLong(3)
                    memoryUserBigrams
                        .computeIfAbsent(prev) { ConcurrentHashMap() }
                        .compute(next) { _, existing ->
                            if (existing == null) {
                                PhoneticAutocorrectAndNextWordEngine.BigramStat(hits = dbHits, updatedAt = dbUpdatedAt)
                            } else {
                                // Any existing in-memory count was recorded before preload ran on ioExecutor,
                                // so its DB write is queued behind this preload task.
                                PhoneticAutocorrectAndNextWordEngine.BigramStat(
                                    hits = existing.hits + dbHits,
                                    updatedAt = max(existing.updatedAt, dbUpdatedAt)
                                )
                            }
                        }
                }
            }
        }
    }
}

internal fun PhoneticAutocorrectAndNextWordEngine.ensureUserDbOpen(): SQLiteDatabase? {
    synchronized(userLock) {
        return ensureUserDbOpenLocked()
    }
}

internal fun PhoneticAutocorrectAndNextWordEngine.ensureUserDbOpenLocked(allowFlushWhileClosing: Boolean = false): SQLiteDatabase? {
    if (userDbClosed) return null
    if (closed && !allowFlushWhileClosing) return null
    userDb?.let { existing ->
        if (existing.isOpen) return existing
        runCatching { existing.close() }
        userDb = null
    }
    if (closed) return null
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
                    ensureChineseUserBigramSchema(opened)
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

internal fun ensureChineseUserBigramSchema(db: SQLiteDatabase) {
    db.execSQL(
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
    db.execSQL(
        "CREATE INDEX IF NOT EXISTS idx_user_bigrams_prev ON user_bigrams (prev_word, hits DESC, updated_at DESC);"
    )
}

/**
 * Records user bigram transition `(prevWord -> currentWord)` when two Chinese commits occur sequentially.
 * Updates the in-memory read-through cache immediately and persists asynchronously on [ioExecutor]
 * so the Main thread never blocks on SQLite I/O or lock retries.
 */
fun PhoneticAutocorrectAndNextWordEngine.recordUserBigram(prevWord: String, currentWord: String) {
    if (closed) return
    val cleanPrev = sanitizeChineseWord(prevWord)
    val cleanCurr = sanitizeChineseWord(currentWord)
    if (cleanPrev.isEmpty() || cleanCurr.isEmpty()) return

    val prevCount = cleanPrev.codePointCount(0, cleanPrev.length)
    val currCount = cleanCurr.codePointCount(0, cleanCurr.length)
    if (prevCount !in 1..PhoneticAutocorrectAndNextWordEngine.MAX_BIGRAM_WORD_CODEPOINTS ||
        currCount !in 1..PhoneticAutocorrectAndNextWordEngine.MAX_BIGRAM_WORD_CODEPOINTS
    ) {
        return
    }

    val now = System.currentTimeMillis()
    if (!userBigramsPreloaded) {
        preInitDeletedPairs.remove(cleanPrev to cleanCurr)
    }
    memoryUserBigrams
        .computeIfAbsent(cleanPrev) { ConcurrentHashMap() }
        .compute(cleanCurr) { _, existing ->
            PhoneticAutocorrectAndNextWordEngine.BigramStat(hits = (existing?.hits ?: 0) + 1, updatedAt = now)
        }

    runCatching {
        ioExecutor.execute {
            synchronized(userLock) {
                val sqlite = ensureUserDbOpenLocked(allowFlushWhileClosing = true) ?: return@synchronized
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
    }
}

/**
 * Clears all learned user bigrams immediately in memory and asynchronously in SQLite.
 */
fun PhoneticAutocorrectAndNextWordEngine.clearUserBigrams() {
    if (closed) return
    clearGeneration.incrementAndGet()
    preInitDeletedPairs.clear()
    preInitDeletedWords.clear()
    memoryUserBigrams.clear()
    runCatching {
        ioExecutor.execute {
            synchronized(userLock) {
                val sqlite = ensureUserDbOpenLocked(allowFlushWhileClosing = true) ?: return@synchronized
                runCatching {
                    execSqlWithBusyRetry {
                        sqlite.execSQL("DELETE FROM user_bigrams")
                    }
                }
            }
        }
    }
}

/**
 * Removes a single user bigram `(prevWord -> nextWord)` immediately in memory and asynchronously in SQLite.
 */
fun PhoneticAutocorrectAndNextWordEngine.deleteUserBigram(prevWord: String, nextWord: String) {
    if (closed) return
    val cleanPrev = sanitizeChineseWord(prevWord).ifEmpty { prevWord.trim() }
    val cleanNext = sanitizeChineseWord(nextWord).ifEmpty { nextWord.trim() }
    if (cleanPrev.isEmpty() || cleanNext.isEmpty()) return

    if (!userBigramsPreloaded) {
        preInitDeletedPairs.add(cleanPrev to cleanNext)
    }
    memoryUserBigrams[cleanPrev]?.let { nextMap ->
        nextMap.remove(cleanNext)
        if (nextMap.isEmpty()) {
            memoryUserBigrams.remove(cleanPrev, nextMap)
        }
    }
    runCatching {
        ioExecutor.execute {
            synchronized(userLock) {
                val sqlite = ensureUserDbOpenLocked(allowFlushWhileClosing = true) ?: return@synchronized
                runCatching {
                    execSqlWithBusyRetry {
                        sqlite.delete(
                            "user_bigrams",
                            "prev_word = ? AND next_word = ?",
                            arrayOf(cleanPrev, cleanNext)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Removes all user bigrams referencing [word] as either `prev_word` or `next_word`,
 * immediately in memory and asynchronously in SQLite.
 */
fun PhoneticAutocorrectAndNextWordEngine.deleteUserBigramsForWord(word: String) {
    if (closed) return
    val cleanWord = sanitizeChineseWord(word).ifEmpty { word.trim() }
    if (cleanWord.isEmpty()) return

    if (!userBigramsPreloaded) {
        preInitDeletedWords.add(cleanWord)
    }
    memoryUserBigrams.remove(cleanWord)
    for ((prevKey, nextMap) in memoryUserBigrams) {
        if (nextMap.remove(cleanWord) != null && nextMap.isEmpty()) {
            memoryUserBigrams.remove(prevKey, nextMap)
        }
    }
    runCatching {
        ioExecutor.execute {
            synchronized(userLock) {
                val sqlite = ensureUserDbOpenLocked(allowFlushWhileClosing = true) ?: return@synchronized
                runCatching {
                    execSqlWithBusyRetry {
                        sqlite.delete(
                            "user_bigrams",
                            "prev_word = ? OR next_word = ?",
                            arrayOf(cleanWord, cleanWord)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Predicts next Chinese words / Classical Poetry next clause immediately after committing text
 * (e.g. `床前明月光` -> `疑是地上霜`, `落霞与孤鹜齐飞` -> `秋水共长天一色`, `已经` -> `训练`, `完成`, `开始`).
 */
fun PhoneticAutocorrectAndNextWordEngine.predictNextWords(
    recentContext: String,
    lastCommittedWord: String = "",
    limit: Int = 20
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
        val userWords = queryUserBigrams(prevKey, limit = 8)
        for ((idx, nextWord) in userWords.withIndex()) {
            upsert(
                RichCandidate(
                    id = "ub_${keyOrder}_${idx}_$nextWord",
                    text = nextWord,
                    score = 235.0 - idx * 2.0 - keyOrder * 2.0,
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
                val dbHits = queryNextWordsFromDb(sqlite, suffix, limit = 16)

                if (len >= 5) {
                    if (dbHits.isNotEmpty()) {
                        for (hit in dbHits) {
                            upsert(
                                RichCandidate(
                                    id = "nw_poem_${len}_${hit.rank}_${hit.word}",
                                    text = hit.word,
                                    caption = CandidateCaption(R.string.service_poetry),
                                    score = 245.0 - hit.rank * 2.0,
                                    source = "lexicon_exact"
                                )
                            )
                        }
                    }
                    NEXTWORD_CURATED_POETRY_COUPLETS[suffix]?.forEachIndexed { idx, clause ->
                        upsert(
                            RichCandidate(
                                id = "fb_poem_${len}_${idx}_$clause",
                                text = clause,
                                caption = CandidateCaption(R.string.service_poetry),
                                score = 245.0 - idx * 2.0,
                                source = "lexicon_exact"
                            )
                        )
                    }
                    NEXTWORD_CURATED_IDIOM_AND_PROVERB_COMPLETIONS[suffix]?.forEachIndexed { idx, clause ->
                        upsert(
                            RichCandidate(
                                id = "fb_proverb_${len}_${idx}_$clause",
                                text = clause,
                                caption = CandidateCaption(R.string.service_proverb),
                                score = 243.0 - idx * 2.0,
                                source = "lexicon_exact"
                            )
                        )
                    }
                } else {
                    NEXTWORD_CURATED_IDIOM_AND_PROVERB_COMPLETIONS[suffix]?.forEachIndexed { idx, clause ->
                        val isProverb = len >= 3
                        upsert(
                            RichCandidate(
                                id = "fb_idiom_${len}_${idx}_$clause",
                                text = clause,
                                caption = CandidateCaption(if (isProverb) R.string.service_proverb else R.string.service_idiom),
                                score = (if (isProverb) 241.0 else 218.0) - idx * 2.0,
                                source = "lexicon_exact"
                            )
                        )
                    }
                    val fallbackWords = if (dbHits.isEmpty()) {
                        NEXTWORD_CURATED_POETRY_COUPLETS[suffix]?.let { poemList ->
                            poemList.forEachIndexed { idx, clause ->
                                upsert(
                                    RichCandidate(
                                        id = "fb_poem4_${idx}_$clause",
                                        text = clause,
                                        caption = CandidateCaption(R.string.service_poetry),
                                        score = 242.0 - idx * 2.0,
                                        source = "lexicon_exact"
                                    )
                                )
                            }
                        }
                        NEXTWORD_CURATED_CONVERSATIONAL_BIGRAMS[suffix].orEmpty()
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

    // 4. Instant 0ms Contextual Punctuation & Symbol Suggestions (`？`, `！`, `，`, `。`, `～`, `……`, `：`)
    val hasCoupletOrIdiomLead = out.values.any {
        when (it.caption?.resourceId) {
            R.string.service_poetry, R.string.service_proverb, R.string.service_idiom -> true
            else -> false
        }
    }
    injectContextualChinesePunctuation(
        rawContext = recentContext.ifBlank { lastCommittedWord },
        cleanTail = cleanTail,
        hasCoupletOrIdiomLead = hasCoupletOrIdiomLead,
        upsert = ::upsert
    )

    return out.values
        .sortedByDescending { it.score }
        .take(limit)
}

private fun PhoneticAutocorrectAndNextWordEngine.injectContextualChinesePunctuation(
    rawContext: String,
    cleanTail: String,
    hasCoupletOrIdiomLead: Boolean,
    upsert: (RichCandidate) -> Unit
) {
    val trimmed = rawContext.trimEnd()
    if (trimmed.isEmpty() || cleanTail.isEmpty()) return
    val lastCh = trimmed.last()
    if (lastCh in NEXTWORD_TRAILING_PUNCT_STOP_CHARS) {
        return
    }

    val lastDelimIdx = trimmed.indexOfLast { it in NEXTWORD_CLAUSE_BOUNDARY_CHARS }
    val rawClause = if (lastDelimIdx >= 0) {
        trimmed.substring(lastDelimIdx + 1).trim()
    } else {
        trimmed
    }
    val clause = extractCleanHanziTail(rawClause).ifEmpty { cleanTail }
    val clauseLen = clause.codePointCount(0, clause.length)
    if (clauseLen <= 0) return

    fun emitPunct(punct: String, score: Double, tag: String) {
        upsert(
            RichCandidate(
                id = "punct_${tag}_$punct",
                text = punct,
                score = score,
                source = "smart_punct",
                consumedSyllables = 0
            )
        )
    }

    val hasDeclarativeException = NEXTWORD_DECLARATIVE_QUESTION_EXCEPTIONS.any { clause.contains(it) }
    val hasANotAPattern = !hasDeclarativeException && NEXTWORD_A_NOT_A_QUESTION_REGEX.containsMatchIn(clause)
    val endsWithStrongQuestion = !hasDeclarativeException && (
        clause.endsWith("吗") ||
            clause.endsWith("呢") ||
            NEXTWORD_STRONG_QUESTION_SUFFIXES.any { clause.endsWith(it) }
    )
    val hasQuestionKeyword = !hasDeclarativeException && NEXTWORD_QUESTION_KEYWORDS.any { clause.contains(it) }
    val isShortQuestionOpener = !endsWithStrongQuestion &&
        clauseLen <= 3 &&
        (hasANotAPattern || clause in NEXTWORD_SHORT_QUESTION_OPENERS || hasQuestionKeyword)
    val isFullQuestionClause = !hasDeclarativeException && (
        endsWithStrongQuestion ||
            (clauseLen >= 4 && (hasANotAPattern || hasQuestionKeyword))
    )

    when {
        isFullQuestionClause -> {
            val qScore = if (hasCoupletOrIdiomLead) 206.0 else 232.0
            emitPunct("？", qScore, "q1")
            emitPunct("～", 202.0, "q2")
            emitPunct("！", 196.0, "q3")
            emitPunct("，", 192.0, "q4")
            return
        }
        isShortQuestionOpener -> {
            emitPunct("？", 205.5, "sq1")
            emitPunct("，", 190.0, "sq2")
            return
        }
        NEXTWORD_COLON_INTRO_SUFFIXES.any { clause.endsWith(it) } -> {
            emitPunct("：", if (hasCoupletOrIdiomLead) 205.0 else 226.0, "col1")
            emitPunct("，", 206.0, "col2")
            return
        }
        NEXTWORD_ELLIPSIS_CLAUSES.contains(clause) || NEXTWORD_ELLIPSIS_SUFFIXES.any { clause.endsWith(it) } -> {
            emitPunct("……", if (hasCoupletOrIdiomLead) 205.0 else 226.0, "el1")
            emitPunct("。", 204.0, "el2")
            emitPunct("，", 201.0, "el3")
            return
        }
        NEXTWORD_EXCLAMATORY_CLAUSES.contains(clause) ||
            NEXTWORD_EXCLAMATORY_SUFFIXES.any { clause.endsWith(it) } ||
            (clauseLen >= 2 && clause.last() in NEXTWORD_EXCLAMATORY_FINAL_PARTICLES) -> {
            val exScore = if (hasCoupletOrIdiomLead) 205.0 else 226.0
            emitPunct("！", exScore, "ex1")
            emitPunct("～", exScore - 8.0, "ex2")
            emitPunct("。", 195.0, "ex3")
            emitPunct("，", 191.0, "ex4")
            return
        }
        NEXTWORD_DISCOURSE_COMMA_CLAUSES.contains(clause) -> {
            emitPunct("，", if (hasCoupletOrIdiomLead) 205.0 else 226.0, "dc1")
            return
        }
    }

    val lastHanzi = clause.last()
    if (lastHanzi in NEXTWORD_DANGLING_STRUCTURAL_PARTICLES) {
        return
    }

    if (clauseLen >= 4 && !hasCoupletOrIdiomLead) {
        emitPunct("，", 205.5, "st1")
        emitPunct("。", 196.0, "st2")
        emitPunct("？", 193.0, "st3")
        emitPunct("！", 190.0, "st4")
    } else {
        emitPunct("，", 188.0, "wd1")
        emitPunct("？", 186.0, "wd2")
        emitPunct("。", 184.0, "wd3")
        emitPunct("！", 182.0, "wd4")
    }
}

/**
 * Returns contextual personalization & bigram score boosts (`word -> deltaScore`)
 * while actively typing Pinyin/Shuangpin, combining:
 * 1. Learned `user_bigrams` (`prev_word -> next_word`, +24..34 pts) so personal phrasing
 *    habits (e.g. `属于` -> `极其` over `及其`) adapt immediately on the next occurrence.
 * 2. Bundled `next_words` & classical couplet continuations (+8..12 pts).
 */
fun PhoneticAutocorrectAndNextWordEngine.queryContextualCandidateBoosts(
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
        // Serve user bigrams purely from preloaded in-memory cache with recency-decayed weighting.
        val nowMs = System.currentTimeMillis()
        memoryUserBigrams[cleanPrev]?.entries
            ?.map { (word, stat) ->
                Triple(word, PhoneticAutocorrectAndNextWordEngine.computeRecencyDecayedWeight(stat.hits, stat.updatedAt, nowMs), stat.updatedAt)
            }
            ?.sortedWith(
                compareByDescending<Triple<String, Double, Long>> { it.second }
                    .thenByDescending { it.third }
            )
            ?.take(16)
            ?.forEachIndexed { idx, (w, effectiveWeight, _) ->
                val b = 24.0 + min(10.0, kotlin.math.ln(effectiveWeight + 1.0) * 4.5) - idx * 1.2
                mergeBoost(w, b)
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
                NEXTWORD_CURATED_POETRY_COUPLETS[suffix]?.forEachIndexed { idx, clause ->
                    mergeBoost(clause, 16.0 - idx * 2.0)
                    matchedAny = true
                }
                NEXTWORD_CURATED_IDIOM_AND_PROVERB_COMPLETIONS[suffix]?.forEachIndexed { idx, clause ->
                    mergeBoost(clause, 15.0 - idx * 2.0)
                    matchedAny = true
                }
                val dbHits = queryNextWordsFromDb(sqlite, suffix, limit = 8)
                if (dbHits.isNotEmpty()) {
                    for (hit in dbHits) {
                        mergeBoost(hit.word, (11.5 - hit.rank * 1.1).coerceAtLeast(3.0))
                    }
                    matchedAny = true
                } else {
                    NEXTWORD_CURATED_CONVERSATIONAL_BIGRAMS[suffix]?.forEachIndexed { idx, w ->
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

private fun PhoneticAutocorrectAndNextWordEngine.queryUserBigrams(prevWord: String, limit: Int): List<String> {
    if (closed || prevWord.isEmpty() || limit <= 0) return emptyList()
    val memMap = memoryUserBigrams[prevWord] ?: return emptyList()
    val nowMs = System.currentTimeMillis()
    return memMap.entries
        .map { (word, stat) ->
            Triple(word, PhoneticAutocorrectAndNextWordEngine.computeRecencyDecayedWeight(stat.hits, stat.updatedAt, nowMs), stat.updatedAt)
        }
        .sortedWith(
            compareByDescending<Triple<String, Double, Long>> { it.second }
                .thenByDescending { it.third }
        )
        .take(limit)
        .map { it.first }
}

internal fun PhoneticAutocorrectAndNextWordEngine.bundledAssociationContinuations(prev: String): List<String> =
    withBaseDb { db -> queryNextWordsFromDb(db, prev, limit = 8).map { it.word } }

private fun PhoneticAutocorrectAndNextWordEngine.queryNextWordsFromDb(
    sqlite: SQLiteDatabase?,
    prev: String,
    limit: Int
): List<PhoneticAutocorrectAndNextWordEngine.NextWordHit> {
    if (sqlite == null || !hasNextWordsTable || prev.isEmpty() || limit <= 0) {
        return emptyList()
    }
    val out = ArrayList<PhoneticAutocorrectAndNextWordEngine.NextWordHit>(limit)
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
                    out.add(PhoneticAutocorrectAndNextWordEngine.NextWordHit(rank = rank, word = word, weight = weight))
                }
            }
        }
    }
    return out
}

private fun PhoneticAutocorrectAndNextWordEngine.isVariationSelector(cp: Int): Boolean {
    return (cp in 0xFE00..0xFE0F) || (cp in 0xE0100..0xE01EF)
}

private fun PhoneticAutocorrectAndNextWordEngine.isIgnorableBoundaryCodePoint(cp: Int, charCount: Int, firstChar: Char): Boolean {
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

private fun PhoneticAutocorrectAndNextWordEngine.extractCleanHanziTail(context: String): String {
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

private fun PhoneticAutocorrectAndNextWordEngine.isTrimBoundaryOrEmojiCodePoint(cp: Int, charCount: Int, firstChar: Char): Boolean {
    if (isIgnorableBoundaryCodePoint(cp, charCount, firstChar)) return true
    return when (Character.getType(cp).toByte()) {
        Character.OTHER_SYMBOL,
        Character.MODIFIER_SYMBOL,
        Character.MATH_SYMBOL,
        Character.CURRENCY_SYMBOL -> true
        else -> false
    }
}

internal fun PhoneticAutocorrectAndNextWordEngine.sanitizeChineseWord(word: String): String {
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

private fun PhoneticAutocorrectAndNextWordEngine.isHanziCodePoint(cp: Int): Boolean {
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

internal fun PhoneticAutocorrectAndNextWordEngine.toCodePointStrings(text: String): List<String> {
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
