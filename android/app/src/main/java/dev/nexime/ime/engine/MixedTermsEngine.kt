package dev.nexime.ime

import java.util.Locale

/**
 * Pure-JVM Curated & Dynamic Prefix-Split Alphanumeric Chinese Mixed Terms Engine (`B站`, `WiFi密码`, `3`+`ddayin`->`D打印`).
 */

object NeximeMixedTermsEngine {

    val CURATED_MIXED_TERMS: Map<String, List<String>> = mapOf(
        "bzhan" to listOf("B站"),
        "bili" to listOf("B站", "哔哩哔哩"),
        "kge" to listOf("K歌"),
        "txu" to listOf("T恤"),
        "upan" to listOf("U盘"),
        "xguang" to listOf("X光"),
        "agu" to listOf("A股"),
        "bgu" to listOf("B股"),
        "hgu" to listOf("H股"),
        "cwei" to listOf("C位"),
        "aazhi" to listOf("AA制"),
        "vwo" to listOf("V我50"),
        "vwo50" to listOf("V我50"),
        "ipdizhi" to listOf("IP地址"),
        "wifimima" to listOf("WiFi密码"),
        "appxiazai" to listOf("App下载"),
        "aizhushou" to listOf("AI助手"),
        "pptmuban" to listOf("PPT模板"),
        "pdfzhuanhuan" to listOf("PDF转换"),
        "3ddayin" to listOf("3D打印"),
        "5gwangluo" to listOf("5G网络"),
        "4sdian" to listOf("4S店"),
        "4kshipin" to listOf("4K视频"),
        "bchao" to listOf("B超"),
        "ctjiancha" to listOf("CT检查"),
        "mri" to listOf("MRI"),
        "vipka" to listOf("VIP卡"),
        "qqhao" to listOf("QQ号"),
        "qqqun" to listOf("QQ群"),
        "wxhao" to listOf("微信号"),
        "pdd" to listOf("拼多多"),
        "xhs" to listOf("小红书"),
        "chatgpt" to listOf("ChatGPT"),
        "deepseek" to listOf("DeepSeek"),
        "iphone" to listOf("iPhone"),
        "ipad" to listOf("iPad"),
        "macbook" to listOf("MacBook"),
        "kfc" to listOf("KFC"),
        "ktv" to listOf("KTV"),
        "wps" to listOf("WPS"),
        "gdp" to listOf("GDP"),
        "dna" to listOf("DNA"),
        "simka" to listOf("SIM卡"),
        "esim" to listOf("eSIM"),
        "usb" to listOf("USB"),
        "typec" to listOf("Type-C"),
        "cpu" to listOf("CPU"),
        "gpu" to listOf("GPU"),
        "ai" to listOf("AI"),
        "ok" to listOf("OK")
    )

    val CONTEXT_DIGIT_MIXED_MAP: Map<Pair<Char, String>, List<String>> = mapOf(
        ('3' to "ddayin") to listOf("D打印"),
        ('3' to "d") to listOf("D"),
        ('5' to "gwangluo") to listOf("G网络"),
        ('5' to "g") to listOf("G"),
        ('4' to "sdian") to listOf("S店"),
        ('4' to "kshipin") to listOf("K视频"),
        ('4' to "g") to listOf("G"),
        ('4' to "k") to listOf("K"),
        ('2' to "d") to listOf("D"),
        ('8' to "k") to listOf("K")
    )

    private val MULTI_LETTER_PREFIXES: List<Pair<String, String>> = listOf(
        "deepseek" to "DeepSeek",
        "chatgpt" to "ChatGPT",
        "macbook" to "MacBook",
        "iphone" to "iPhone",
        "typec" to "Type-C",
        "wifi" to "WiFi",
        "ipad" to "iPad",
        "app" to "App",
        "ppt" to "PPT",
        "pdf" to "PDF",
        "api" to "API",
        "vip" to "VIP",
        "usb" to "USB",
        "cpu" to "CPU",
        "gpu" to "GPU",
        "sim" to "SIM",
        "ktv" to "KTV",
        "wps" to "WPS",
        "kfc" to "KFC",
        "gdp" to "GDP",
        "dna" to "DNA",
        "ai" to "AI",
        "ip" to "IP",
        "qq" to "QQ",
        "aa" to "AA"
    )

    private val LOW_PRIORITY_CURATED_KEYS: Set<String> = setOf("ai", "ok", "bili")
    private val SINGLE_LETTER_PREFIXES: Set<Char> = setOf('a', 'b', 'c', 'k', 't', 'u', 'x')
    private val DIGIT_CTX_SINGLE_LETTERS: Set<Char> = setOf('d', 'g', 's', 'k')
    private val VOWEL_CHARS: Set<Char> = setOf('a', 'e', 'i', 'o', 'u', 'v')

    fun queryMixedTerms(
        rawInput: String,
        prevChar: Char? = null,
        isShuangpin: Boolean = false,
        hasExactBaseWord: Boolean = false,
        tailLookup: (String) -> List<RichCandidate> = { emptyList() }
    ): List<RichCandidate> {
        val clean = rawInput.replace("'", "").lowercase(Locale.ROOT).trim()
        if (clean.isEmpty() || clean.length > 24) return emptyList()

        val out = LinkedHashMap<String, RichCandidate>(8)
        fun upsert(cand: RichCandidate) {
            val prev = out[cand.text]
            if (prev == null || cand.score > prev.score) {
                out[cand.text] = cand
            }
        }

        // 1. Digit-context mixed completions (`"3"` + `"ddayin"` -> `"D打印"`)
        if (prevChar != null && prevChar.isDigit()) {
            CONTEXT_DIGIT_MIXED_MAP[prevChar to clean]?.forEachIndexed { idx, term ->
                upsert(
                    RichCandidate(
                        id = "mix_ctx_${idx}_$term",
                        text = term,
                        score = 222.0 - idx * 2.0,
                        source = "smart_mixed"
                    )
                )
            }
        }

        // 2. Curated high-frequency mixed terms (`bzhan`->`B站`, `wifimima`->`WiFi密码`)
        CURATED_MIXED_TERMS[clean]?.forEachIndexed { idx, term ->
            // Keys that collide with common Quanpin syllables/words (`ai`, `ok`, `bili`->`比例`)
            // or valid Shuangpin base words (`upan`->`顺安`) stay cleanly below exact Hanzi (~199.5)
            // while appearing right behind #1.
            val baseScore = when {
                clean == "bili" && !isShuangpin -> 194.5
                clean in LOW_PRIORITY_CURATED_KEYS -> 184.0
                isShuangpin && hasExactBaseWord -> 184.0
                clean == "upan" -> 220.0
                else -> 218.0
            }
            upsert(
                RichCandidate(
                    id = "mix_cur_${idx}_$term",
                    text = term,
                    score = baseScore - idx * 2.0,
                    source = "smart_mixed"
                )
            )
        }

        // 3. Dynamic multi-letter English prefix + Hanzi tail (`wifi` + `lianjie` -> `WiFi连接`)
        for ((prefix, canonical) in MULTI_LETTER_PREFIXES) {
            if (clean.length > prefix.length + 1 && clean.startsWith(prefix)) {
                val blocked = if (isShuangpin) {
                    // All 2-letter prefixes (`qq`, `aa`, `ip`, `ai`, etc.) are valid 2-key Shuangpin syllables;
                    // 3+ letter prefixes also yield to exact Shuangpin base words.
                    prefix.length <= 2 || hasExactBaseWord
                } else {
                    // In Quanpin, suppress ambiguous short prefixes (`sim`, `api`, `app`, `qq`, `aa`, `ip`, etc.)
                    // whenever an exact base word exists (`simen`->`四门`, `simao`->`思茅`).
                    hasExactBaseWord && prefix.length <= 3
                }
                if (!blocked) {
                    val tail = clean.substring(prefix.length)
                    if (isCleanPinyinTail(tail)) {
                        val tailCands = tailLookup(tail)
                        val baseScore = when {
                            isShuangpin -> 180.0
                            hasExactBaseWord -> 176.0
                            prefix == "ai" || prefix == "sim" -> 178.0
                            else -> 206.0
                        }
                        var emitted = 0
                        for (tc in tailCands) {
                            if (tc.text.isEmpty() || !containsHanzi(tc.text)) continue
                            val stitched = canonical + tc.text
                            upsert(
                                RichCandidate(
                                    id = "mix_dyn_${prefix}_${emitted}_$stitched",
                                    text = stitched,
                                    score = baseScore - emitted * 2.5,
                                    source = "smart_mixed"
                                )
                            )
                            emitted++
                            if (emitted >= 3) break
                        }
                    }
                }
                break
            }
        }

        // 4. Dynamic single-letter prefix + 1–2 syllable Hanzi tail (only when not a normal Pinyin onset;
        //    disabled in Shuangpin or whenever an exact base word exists so `krui`/`xdiu`/`uzui`/`tsui`
        //    and post-digit Chinese like `3`+`shui`/`3`+`geren`/`5`+`dan` are never hijacked).
        if (clean.length >= 3 && !isShuangpin && !hasExactBaseWord) {
            val lead = clean[0]
            val second = clean[1]
            val isNonOnsetSecond = second !in VOWEL_CHARS &&
                !(lead == 's' && second == 'h') &&
                !(lead == 'c' && second == 'h') &&
                !(lead == 'z' && second == 'h')
            val isDigitCtxLead = prevChar?.isDigit() == true &&
                lead in DIGIT_CTX_SINGLE_LETTERS &&
                isNonOnsetSecond
            val isUnambiguousSinglePrefix = lead in SINGLE_LETTER_PREFIXES && isNonOnsetSecond
            if (isDigitCtxLead || isUnambiguousSinglePrefix) {
                val tail = clean.substring(1)
                if (isCleanPinyinTail(tail, maxSyllables = 2)) {
                    val tailCands = tailLookup(tail)
                    val canonicalLead = lead.uppercaseChar().toString()
                    val baseScore = when {
                        isDigitCtxLead -> 212.0
                        lead == 'a' -> 180.0 // 'a' is a standalone Quanpin syllable (`啊`/`阿`), stay below sentence_dag (188.0)
                        else -> 198.0
                    }
                    val idPrefix = if (isDigitCtxLead) "mix_ctx_s1" else "mix_s1"
                    var emitted = 0
                    for (tc in tailCands) {
                        if (tc.text.isEmpty() || !containsHanzi(tc.text)) continue
                        val stitched = canonicalLead + tc.text
                        upsert(
                            RichCandidate(
                                id = "${idPrefix}_${lead}_${emitted}_$stitched",
                                text = stitched,
                                score = baseScore - emitted * 2.5,
                                source = "smart_mixed"
                            )
                        )
                        emitted++
                        if (emitted >= 2) break
                    }
                }
            }
        }

        return out.values.sortedByDescending { it.score }
    }

    private fun isCleanPinyinTail(tail: String, maxSyllables: Int = 3): Boolean {
        if (tail.isEmpty() || !tail.all { it in 'a'..'z' }) return false
        val expanded = ShuangpinDecoder.expandInputBySchema(tail, "quanpin")
        if (expanded.syllables.isEmpty() || expanded.syllables.size > maxSyllables) return false
        return expanded.syllables.all { it in ShuangpinDecoder.validSyllables }
    }

    private fun containsHanzi(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF) return true
            i += Character.charCount(cp)
        }
        return false
    }
}
