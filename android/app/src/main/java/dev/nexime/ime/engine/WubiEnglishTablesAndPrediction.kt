package dev.nexime.ime

import java.util.Locale
import kotlin.math.log10
import kotlin.math.min

/**
 * Predicts next English words after a committed word, merging learned user bigrams
 * (`userBigramLookup`) above the built-in 260+ conversational English bigram table.
 */
fun WubiAndEnglishEngine.predictNextEnglishWords(
    prevWord: String,
    limit: Int = 12,
    userBigramLookup: ((String) -> List<Pair<String, Int>>)? = null,
    recentContext: String = ""
): List<RichCandidate> {
    if (closed || limit <= 0) return emptyList()
    val cleanPrev = prevWord.trim()
        .lowercase(Locale.ROOT)
        .trim { !it.isLetterOrDigit() && it != '\'' }
    if (cleanPrev.isEmpty()) return emptyList()

    val out = LinkedHashMap<String, RichCandidate>(limit * 2)
    fun upsertNext(word: String, score: Double, source: String, idPrefix: String, idx: Int) {
        val trimmedW = word.trim()
        if (trimmedW.isEmpty()) return
        val displayWord = if (trimmedW.equals("i", ignoreCase = true)) "I" else trimmedW
        val key = displayWord.lowercase(Locale.ROOT)
        val prev = out[key]
        if (prev == null || score > prev.score) {
            out[key] = RichCandidate(
                id = "${idPrefix}_${idx}_$displayWord",
                text = displayWord,
                score = score,
                source = source
            )
        }
    }

    // 1. Learned personal English bigrams outrank static bigrams
    if (userBigramLookup != null) {
        val learned = runCatching { userBigramLookup.invoke(cleanPrev) }.getOrDefault(emptyList())
        learned.forEachIndexed { idx, (nextWord, hits) ->
            val hitBoost = min(10.0, log10(hits.coerceAtLeast(1).toDouble() + 1.0) * 4.0)
            upsertNext(
                word = nextWord,
                score = 218.0 + hitBoost - idx * 1.5,
                source = "en_user_bigram",
                idPrefix = "en_unext",
                idx = idx
            )
        }
    }

    // 2. Built-in conversational English bigrams
    val nextList = WUBI_ENGLISH_BIGRAMS[cleanPrev]
        ?: WUBI_ENGLISH_BIGRAMS[cleanPrev.replace("'", "")]
        ?: emptyList()
    nextList.forEachIndexed { idx, nextWord ->
        upsertNext(
            word = nextWord,
            score = 206.0 - idx * 2.5,
            source = "en_bigram",
            idPrefix = "en_next",
            idx = idx
        )
    }

    // 3. Contextual English punctuation suggestions (`?`, `!`, `,`, `.`) when context has no trailing punct
    val trimmedCtx = recentContext.trimEnd()
    val alreadyEndedWithPunct = trimmedCtx.lastOrNull()?.let { it in ".?!,:;" } == true
    if (!alreadyEndedWithPunct && trimmedCtx.isNotEmpty()) {
        val lastBoundary = trimmedCtx.indexOfLast { it in ".?!,:;\n\r" }
        val clause = (if (lastBoundary >= 0) trimmedCtx.substring(lastBoundary + 1) else trimmedCtx).trim()
        val clauseTokens = clause.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val firstToken = clauseTokens.firstOrNull()?.lowercase(Locale.ROOT)?.trim { !it.isLetterOrDigit() && it != '\'' }.orEmpty()
        val isQuestionOpener = firstToken in WUBI_EN_QUESTION_STARTERS
        when {
            cleanPrev in WUBI_EN_STANDALONE_QUESTION_WORDS || (isQuestionOpener && clauseTokens.size >= 3) -> {
                upsertNext("?", 212.0, "smart_punct", "en_punct", 0)
                upsertNext(",", 188.0, "smart_punct", "en_punct", 1)
            }
            isQuestionOpener && clauseTokens.size == 2 -> {
                upsertNext("?", 201.5, "smart_punct", "en_punct", 0)
            }
            cleanPrev in WUBI_EN_EXCLAMATION_WORDS -> {
                upsertNext("!", 210.0, "smart_punct", "en_punct", 0)
                upsertNext(".", 192.0, "smart_punct", "en_punct", 1)
            }
            cleanPrev in WUBI_EN_COMMA_CONNECTORS && clauseTokens.size == 1 -> {
                upsertNext(",", 212.0, "smart_punct", "en_punct", 0)
            }
            clauseTokens.size >= 4 -> {
                upsertNext(".", 190.0, "smart_punct", "en_punct", 0)
                upsertNext(",", 188.0, "smart_punct", "en_punct", 1)
                upsertNext("?", 185.0, "smart_punct", "en_punct", 2)
                upsertNext("!", 183.0, "smart_punct", "en_punct", 3)
            }
        }
    } else if (!alreadyEndedWithPunct) {
        // Single-word call without full recentContext (`prevWord` only)
        when {
            cleanPrev in WUBI_EN_STANDALONE_QUESTION_WORDS -> upsertNext("?", 201.5, "smart_punct", "en_punct", 0)
            cleanPrev in WUBI_EN_EXCLAMATION_WORDS -> upsertNext("!", 201.5, "smart_punct", "en_punct", 0)
            cleanPrev in WUBI_EN_COMMA_CONNECTORS -> upsertNext(",", 208.0, "smart_punct", "en_punct", 0)
        }
    }

    if (out.isEmpty()) return emptyList()
    return out.values.sortedByDescending { it.score }.take(limit)
}

// Unambiguous non-word contractions that safely auto-replace on Space/punctuation
internal val WUBI_AUTO_CONTRACTION_FIXES: Map<String, String> = linkedMapOf(
    "i" to "I",
    "im" to "I'm",
    "ive" to "I've",
    "dont" to "don't",
    "cant" to "can't",
    "wont" to "won't",
    "isnt" to "isn't",
    "doesnt" to "doesn't",
    "didnt" to "didn't",
    "wouldnt" to "wouldn't",
    "couldnt" to "couldn't",
    "shouldnt" to "shouldn't",
    "havent" to "haven't",
    "hasnt" to "hasn't",
    "hadnt" to "hadn't",
    "arent" to "aren't",
    "wasnt" to "wasn't",
    "werent" to "weren't",
    "thats" to "that's",
    "whats" to "what's",
    "lets" to "let's",
    "youre" to "you're",
    "youve" to "you've",
    "youll" to "you'll",
    "theyre" to "they're",
    "theyve" to "they've",
    "theyll" to "they'll",
    "weve" to "we've",
    "hes" to "he's",
    "shes" to "she's",
    "whos" to "who's",
    "heres" to "here's",
    "theres" to "there's",
    "wheres" to "where's"
)

// Valid English words that also correspond to contractions (`ill` vs `I'll`, `id` vs `I'd`, etc.):
// NEVER auto-replace the valid word; offer as secondary `#2` (`source = "en_contraction_alt"`).
internal val WUBI_AMBIGUOUS_CONTRACTION_SUGGESTIONS: Map<String, String> = linkedMapOf(
    "ill" to "I'll",
    "id" to "I'd",
    "were" to "we're",
    "well" to "we'll",
    "hell" to "he'll",
    "shell" to "she'll",
    "wed" to "we'd",
    "shed" to "she'd",
    "its" to "it's"
)

// Contractions and apostrophe words that are unambiguous once the user explicitly types `'`.
internal val WUBI_EXPLICIT_APOSTROPHE_CONTRACTIONS: Map<String, String> = linkedMapOf(
    "i'm" to "I'm",
    "i'll" to "I'll",
    "i've" to "I've",
    "i'd" to "I'd",
    "it's" to "it's",
    "it'd" to "it'd",
    "it'll" to "it'll",
    "we're" to "we're",
    "we'll" to "we'll",
    "we'd" to "we'd",
    "he'll" to "he'll",
    "he'd" to "he'd",
    "she'll" to "she'll",
    "she'd" to "she'd",
    "you'd" to "you'd",
    "they'd" to "they'd",
    "o'clock" to "o'clock",
    "ma'am" to "ma'am",
    "y'all" to "y'all"
)

internal val WUBI_ORDERED_APOSTROPHE_CANDIDATES: List<String> = run {
    val merged = LinkedHashSet<String>()
    merged.addAll(WUBI_EXPLICIT_APOSTROPHE_CONTRACTIONS.values)
    for (v in WUBI_AUTO_CONTRACTION_FIXES.values) {
        if (v.contains('\'')) merged.add(v)
    }
    merged.toList()
}

// Canonical everyday/tech English words frequently mixed inline during Chinese typing
internal val WUBI_MIXED_CANONICAL_EN_WORDS: Map<String, String> = mapOf(
    "app" to "App", "apps" to "Apps", "wifi" to "WiFi", "iphone" to "iPhone",
    "ipad" to "iPad", "ios" to "iOS", "macos" to "macOS", "android" to "Android",
    "windows" to "Windows", "linux" to "Linux", "ok" to "OK", "okay" to "okay",
    "git" to "git", "github" to "GitHub", "gitlab" to "GitLab", "pdf" to "PDF",
    "ppt" to "PPT", "word" to "Word", "excel" to "Excel", "api" to "API",
    "sdk" to "SDK", "apk" to "APK", "url" to "URL", "http" to "HTTP",
    "https" to "HTTPS", "json" to "JSON", "yaml" to "YAML", "html" to "HTML",
    "css" to "CSS", "sql" to "SQL", "ssh" to "SSH", "vpn" to "VPN",
    "cpu" to "CPU", "gpu" to "GPU", "ram" to "RAM", "ssd" to "SSD",
    "usb" to "USB", "nfc" to "NFC", "gps" to "GPS", "led" to "LED",
    "ai" to "AI", "ml" to "ML", "llm" to "LLM", "ui" to "UI", "ux" to "UX",
    "vip" to "VIP", "ceo" to "CEO", "cto" to "CTO", "hr" to "HR", "pm" to "PM",
    "pr" to "PR", "kpi" to "KPI", "okr" to "OKR", "faq" to "FAQ", "diy" to "DIY",
    "qq" to "QQ", "wechat" to "WeChat", "google" to "Google", "openai" to "OpenAI",
    "gemini" to "Gemini", "python" to "Python", "kotlin" to "Kotlin", "java" to "Java",
    "rust" to "Rust", "swift" to "Swift", "docker" to "Docker", "vscode" to "VSCode",
    "hello" to "hello", "hi" to "hi", "bye" to "bye", "thanks" to "thanks",
    "sorry" to "sorry", "please" to "please", "yes" to "yes", "no" to "no",
    "email" to "email", "code" to "code", "test" to "test", "bug" to "bug",
    "fix" to "fix", "demo" to "demo", "beta" to "beta", "pro" to "Pro",
    "max" to "Max", "mini" to "Mini", "plus" to "Plus", "vs" to "vs",
    "png" to "PNG", "jpg" to "JPG", "gif" to "GIF", "zip" to "ZIP", "mp4" to "MP4",
    "ip" to "IP", "aa" to "AA", "ktv" to "KTV", "wps" to "WPS", "kfc" to "KFC",
    "gdp" to "GDP", "dna" to "DNA", "sim" to "SIM", "deepseek" to "DeepSeek",
    "chatgpt" to "ChatGPT"
)

internal val WUBI_EN_QUESTION_STARTERS: Set<String> = setOf(
    "what", "what's", "whats", "why", "why's", "how", "how's", "hows",
    "where", "where's", "wheres", "when", "when's", "who", "who's", "whos",
    "whom", "whose", "which",
    "is", "are", "am", "was", "were",
    "do", "does", "did",
    "can", "could", "will", "would", "shall", "should", "may", "might",
    "have", "has", "had",
    "isn't", "isnt", "aren't", "arent", "wasn't", "weren't",
    "don't", "dont", "doesn't", "doesnt", "didn't", "didnt",
    "can't", "cant", "couldn't", "won't", "wont", "wouldn't", "shouldn't",
    "haven't", "hasn't"
)

internal val WUBI_EN_STANDALONE_QUESTION_WORDS: Set<String> = setOf(
    "really", "seriously", "right", "huh", "what", "why", "how", "where", "when", "who"
)

internal val WUBI_EN_EXCLAMATION_WORDS: Set<String> = setOf(
    "thanks", "awesome", "great", "amazing", "wonderful", "fantastic",
    "congrats", "congratulations", "wow", "omg", "yay", "bravo", "cheers",
    "welcome", "bingo", "hooray"
)

internal val WUBI_EN_COMMA_CONNECTORS: Set<String> = setOf(
    "however", "therefore", "moreover", "furthermore", "meanwhile",
    "nevertheless", "otherwise", "firstly", "secondly", "finally",
    "honestly", "frankly", "actually", "basically", "fortunately", "unfortunately"
)

// Expanded ~260+ high-frequency everyday conversational & technical English bigrams
internal val WUBI_ENGLISH_BIGRAMS: Map<String, List<String>> = mapOf(
    "i" to listOf("am", "have", "think", "will", "need", "would", "can", "want"),
    "im" to listOf("going", "not", "sure", "working", "ready", "happy", "sorry", "here"),
    "ive" to listOf("been", "got", "had", "never", "already", "seen"),
    "ill" to listOf("be", "check", "let", "send", "see", "try", "do"),
    "id" to listOf("like", "love", "rather", "be", "prefer"),
    "you" to listOf("are", "can", "have", "need", "know", "want", "think", "should"),
    "youre" to listOf("welcome", "right", "not", "going", "doing", "the"),
    "youve" to listOf("got", "been", "done", "seen"),
    "youll" to listOf("be", "see", "need", "find", "get"),
    "we" to listOf("are", "can", "have", "will", "need", "should", "could"),
    "were" to listOf("you", "not", "the", "going", "working", "ready"),
    "weve" to listOf("got", "been", "had", "already"),
    "they" to listOf("are", "have", "will", "can", "were", "said"),
    "theyre" to listOf("not", "going", "here", "ready", "working"),
    "he" to listOf("is", "was", "has", "will", "said", "can"),
    "hes" to listOf("not", "going", "a", "the", "here"),
    "she" to listOf("is", "was", "has", "will", "said", "can"),
    "shes" to listOf("not", "going", "a", "the", "here"),
    "it" to listOf("is", "was", "works", "will", "looks", "seems", "sounds"),
    "its" to listOf("a", "not", "working", "good", "been", "great", "fine"),
    "this" to listOf("is", "will", "works", "week", "morning", "one", "way"),
    "that" to listOf("is", "was", "would", "sounds", "makes", "means", "should"),
    "thats" to listOf("great", "good", "a", "true", "why", "fine", "awesome"),
    "these" to listOf("are", "days", "two", "changes", "files"),
    "those" to listOf("are", "were", "who", "things"),
    "there" to listOf("is", "are", "was", "were", "will"),
    "theres" to listOf("a", "no", "something", "nothing", "still"),
    "here" to listOf("is", "are", "you", "to", "for"),
    "heres" to listOf("the", "a", "what", "my"),
    "thank" to listOf("you", "goodness", "god"),
    "thanks" to listOf("for", "a", "again", "so", "very"),
    "how" to listOf("are", "to", "about", "much", "many", "long", "is"),
    "what" to listOf("is", "are", "about", "do", "time", "a", "happened"),
    "whats" to listOf("up", "going", "the", "wrong", "new", "your"),
    "when" to listOf("you", "is", "we", "the", "it", "will"),
    "where" to listOf("is", "are", "do", "can", "to", "you"),
    "wheres" to listOf("the", "my", "your", "it"),
    "why" to listOf("is", "not", "do", "are", "did", "would"),
    "who" to listOf("is", "are", "can", "was", "will"),
    "whos" to listOf("there", "going", "coming", "this"),
    "which" to listOf("is", "one", "means", "way", "was"),
    "hello" to listOf("there", "everyone", "world", "again"),
    "hi" to listOf("there", "everyone", "all", "team"),
    "hey" to listOf("there", "everyone", "guys", "how"),
    "good" to listOf("morning", "night", "luck", "idea", "afternoon", "evening", "job", "work"),
    "great" to listOf("job", "work", "idea", "news", "to", "day"),
    "nice" to listOf("to", "work", "job", "day", "meeting"),
    "happy" to listOf("birthday", "to", "new", "weekend", "friday", "holidays"),
    "merry" to listOf("christmas", "holiday"),
    "sorry" to listOf("for", "about", "to", "i", "late"),
    "excuse" to listOf("me", "my"),
    "please" to listOf("check", "let", "help", "see", "send", "find", "try"),
    "welcome" to listOf("to", "back", "home", "aboard"),
    "looking" to listOf("forward", "for", "at", "good", "great"),
    "forward" to listOf("to", "it", "the"),
    "let" to listOf("me", "us", "it", "him", "her", "them"),
    "lets" to listOf("go", "do", "check", "see", "try", "meet", "talk"),
    "have" to listOf("a", "to", "been", "you", "fun", "any", "time"),
    "has" to listOf("been", "a", "to", "not", "the"),
    "had" to listOf("a", "to", "been", "no", "some"),
    "can" to listOf("you", "we", "i", "be", "help", "do", "get"),
    "could" to listOf("you", "be", "we", "have", "not", "do"),
    "would" to listOf("you", "like", "be", "have", "love", "not"),
    "should" to listOf("be", "have", "we", "i", "not", "work"),
    "will" to listOf("be", "do", "have", "you", "check", "send", "get"),
    "must" to listOf("be", "have", "not", "do"),
    "might" to listOf("be", "have", "not", "need"),
    "may" to listOf("be", "i", "have", "not"),
    "dont" to listOf("have", "know", "worry", "think", "forget", "want", "need"),
    "doesnt" to listOf("work", "matter", "have", "make", "seem"),
    "didnt" to listOf("know", "get", "see", "have", "work", "mean"),
    "cant" to listOf("wait", "find", "believe", "see", "make", "help"),
    "wont" to listOf("be", "work", "have", "happen", "need"),
    "isnt" to listOf("it", "that", "working", "a", "the"),
    "arent" to listOf("you", "we", "they", "there"),
    "wasnt" to listOf("sure", "able", "there", "that"),
    "havent" to listOf("seen", "been", "had", "got", "tried"),
    "hasnt" to listOf("been", "arrived", "worked", "happened"),
    "wouldnt" to listOf("be", "mind", "have", "want"),
    "couldnt" to listOf("find", "get", "be", "agree"),
    "shouldnt" to listOf("be", "have", "take", "do"),
    "in" to listOf("the", "order", "addition", "case", "time", "fact", "front"),
    "on" to listOf("the", "android", "github", "time", "my", "your", "this"),
    "at" to listOf("the", "least", "all", "first", "home", "work", "this"),
    "to" to listOf("the", "be", "make", "get", "see", "do", "check", "help"),
    "for" to listOf("the", "your", "example", "this", "me", "you", "sure", "now"),
    "of" to listOf("the", "course", "this", "all", "my", "time"),
    "with" to listOf("the", "a", "you", "this", "me", "my", "it"),
    "from" to listOf("the", "my", "this", "scratch", "here", "now"),
    "by" to listOf("the", "default", "now", "far", "tomorrow"),
    "about" to listOf("the", "this", "it", "that", "to", "you"),
    "into" to listOf("the", "a", "account", "it", "this"),
    "over" to listOf("the", "here", "there", "to", "time"),
    "under" to listOf("the", "control", "construction", "this"),
    "after" to listOf("the", "that", "work", "all", "lunch", "dinner"),
    "before" to listOf("the", "we", "you", "i", "that", "lunch"),
    "during" to listOf("the", "this", "my", "our"),
    "between" to listOf("the", "us", "you", "two"),
    "through" to listOf("the", "this", "it"),
    "without" to listOf("any", "the", "a", "it", "you"),
    "within" to listOf("the", "a", "minutes", "hours"),
    "around" to listOf("the", "here", "now", "noon"),
    "is" to listOf("a", "the", "not", "it", "ready", "working", "available", "good"),
    "are" to listOf("you", "the", "not", "we", "they", "available", "ready"),
    "was" to listOf("a", "the", "not", "just", "very", "great"),
    "am" to listOf("not", "going", "here", "working", "ready", "happy"),
    "be" to listOf("able", "sure", "there", "back", "ready", "careful", "fine"),
    "been" to listOf("a", "working", "busy", "there", "great", "waiting"),
    "being" to listOf("a", "able", "the", "honest"),
    "do" to listOf("you", "not", "it", "this", "that", "we"),
    "does" to listOf("not", "it", "this", "that", "anyone"),
    "did" to listOf("you", "not", "it", "that", "we"),
    "done" to listOf("with", "yet", "for", "already"),
    "my" to listOf("phone", "name", "code", "side", "way", "friend", "best", "bad"),
    "your" to listOf("help", "time", "message", "code", "email", "phone", "feedback"),
    "our" to listOf("team", "new", "best", "meeting", "plan", "project"),
    "his" to listOf("name", "own", "way", "work"),
    "her" to listOf("name", "own", "way", "know"),
    "their" to listOf("own", "team", "work", "best"),
    "want" to listOf("to", "a", "it", "some", "me", "you"),
    "wanted" to listOf("to", "ask", "check", "let", "see"),
    "need" to listOf("to", "a", "more", "help", "some", "any", "it"),
    "needed" to listOf("to", "for", "more"),
    "going" to listOf("to", "well", "home", "on", "out", "through"),
    "coming" to listOf("soon", "home", "back", "over", "from"),
    "getting" to listOf("ready", "better", "started", "late", "back"),
    "trying" to listOf("to", "figure", "fix", "get"),
    "working" to listOf("on", "well", "great", "now", "from"),
    "waiting" to listOf("for", "on", "to"),
    "hoping" to listOf("to", "for", "that"),
    "planning" to listOf("to", "on", "for"),
    "able" to listOf("to", "see", "help", "get"),
    "ready" to listOf("to", "for", "now", "yet"),
    "sure" to listOf("to", "about", "that", "if", "thing"),
    "make" to listOf("sure", "it", "a", "sense", "the", "time"),
    "makes" to listOf("sense", "me", "it", "a"),
    "made" to listOf("a", "it", "the", "some"),
    "take" to listOf("care", "a", "it", "time", "the", "look"),
    "takes" to listOf("a", "time", "about"),
    "give" to listOf("me", "you", "it", "a", "us"),
    "get" to listOf("it", "back", "the", "a", "started", "ready", "some"),
    "got" to listOf("it", "a", "the", "to", "back"),
    "go" to listOf("ahead", "to", "back", "home", "out", "for"),
    "come" to listOf("back", "over", "here", "to", "with"),
    "see" to listOf("you", "if", "the", "below", "what", "how"),
    "know" to listOf("what", "if", "how", "about", "that", "when"),
    "think" to listOf("so", "about", "that", "it", "we", "you"),
    "feel" to listOf("free", "like", "better", "good"),
    "hope" to listOf("you", "this", "to", "so", "it", "we"),
    "wish" to listOf("you", "i", "we", "to"),
    "like" to listOf("to", "a", "the", "this", "it", "that"),
    "love" to listOf("to", "it", "you", "this", "that"),
    "talk" to listOf("to", "soon", "later", "about"),
    "call" to listOf("me", "you", "back", "later"),
    "send" to listOf("me", "you", "it", "the", "over"),
    "check" to listOf("it", "out", "the", "this", "your", "if"),
    "find" to listOf("out", "the", "a", "it"),
    "keep" to listOf("in", "me", "it", "up", "going"),
    "hold" to listOf("on", "up", "the"),
    "hang" to listOf("on", "out", "up"),
    "figure" to listOf("out", "it"),
    "work" to listOf("on", "with", "out", "well", "from"),
    "help" to listOf("me", "you", "with", "us", "out"),
    "tell" to listOf("me", "you", "him", "her", "us"),
    "ask" to listOf("you", "me", "for", "about", "him"),
    "thankfully" to listOf("it", "we", "the"),
    "no" to listOf("problem", "worries", "need", "way", "thanks", "one", "idea"),
    "not" to listOf("sure", "yet", "only", "working", "a", "at", "now", "bad"),
    "yes" to listOf("please", "i", "it", "that", "of"),
    "yeah" to listOf("sure", "i", "that", "sounds"),
    "just" to listOf("a", "in", "want", "wanted", "checking", "let", "now", "got"),
    "only" to listOf("a", "one", "if", "for", "the"),
    "also" to listOf("need", "want", "have", "check", "be"),
    "still" to listOf("working", "waiting", "need", "have", "not", "here"),
    "already" to listOf("done", "have", "been", "sent", "fixed"),
    "always" to listOf("be", "good", "here", "happy", "welcome"),
    "never" to listOf("mind", "been", "had", "seen"),
    "maybe" to listOf("we", "later", "tomorrow", "next", "you"),
    "probably" to listOf("not", "be", "the", "a"),
    "actually" to listOf("i", "it", "works", "that", "not"),
    "really" to listOf("appreciate", "good", "like", "nice", "want", "need"),
    "very" to listOf("much", "good", "nice", "well", "happy", "soon"),
    "pretty" to listOf("good", "much", "sure", "well", "nice"),
    "quite" to listOf("a", "well", "sure", "good"),
    "too" to listOf("much", "bad", "late", "many", "long"),
    "so" to listOf("much", "far", "good", "that", "i", "we", "sorry"),
    "as" to listOf("soon", "well", "expected", "a", "long", "much"),
    "soon" to listOf("as", "enough", "after"),
    "more" to listOf("than", "information", "details", "time", "about"),
    "most" to listOf("of", "likely", "important", "people"),
    "some" to listOf("time", "more", "of", "new", "changes"),
    "any" to listOf("questions", "updates", "time", "idea", "more", "way"),
    "all" to listOf("good", "the", "right", "of", "done", "set"),
    "every" to listOf("day", "time", "single", "one", "week"),
    "each" to listOf("other", "one", "day", "time"),
    "next" to listOf("week", "time", "step", "month", "year", "to"),
    "last" to listOf("week", "night", "time", "year", "month", "one"),
    "first" to listOf("time", "of", "thing", "step"),
    "second" to listOf("time", "thought", "one"),
    "same" to listOf("here", "time", "thing", "way", "as"),
    "other" to listOf("hand", "side", "way", "than"),
    "another" to listOf("one", "day", "time", "way"),
    "different" to listOf("from", "ways", "things", "options"),
    "better" to listOf("than", "now", "soon", "way"),
    "best" to listOf("regards", "wishes", "way", "of", "part"),
    "right" to listOf("now", "away", "here", "there"),
    "long" to listOf("time", "as", "ago", "way"),
    "little" to listOf("bit", "more", "late", "while"),
    "big" to listOf("deal", "change", "problem", "thanks"),
    "small" to listOf("change", "fix", "issue", "update"),
    "new" to listOf("version", "branch", "feature", "file", "year", "update", "project"),
    "old" to listOf("version", "one", "code"),
    "open" to listOf("the", "source", "a", "it"),
    "close" to listOf("to", "the", "it"),
    "free" to listOf("to", "time", "today", "tomorrow"),
    "busy" to listOf("right", "today", "with", "now"),
    "late" to listOf("for", "tonight", "reply"),
    "early" to listOf("morning", "next", "this"),
    "today" to listOf("is", "at", "or", "and"),
    "tomorrow" to listOf("morning", "afternoon", "evening", "at"),
    "tonight" to listOf("at", "or", "if"),
    "yesterday" to listOf("and", "morning", "evening"),
    "morning" to listOf("everyone", "all", "team"),
    "afternoon" to listOf("everyone", "all", "team"),
    "evening" to listOf("everyone", "all", "team"),
    "night" to listOf("everyone", "sleep", "and"),
    "weekend" to listOf("everyone", "plans", "is"),
    "sounds" to listOf("good", "great", "like", "awesome", "fine"),
    "looks" to listOf("good", "great", "like", "awesome", "fine"),
    "seems" to listOf("like", "to", "good", "fine"),
    "means" to listOf("that", "a", "we", "it"),
    "happened" to listOf("to", "the", "here"),
    "believe" to listOf("it", "that", "in", "you"),
    "remember" to listOf("to", "that", "when", "the"),
    "forget" to listOf("to", "about", "it"),
    "understand" to listOf("the", "what", "how", "why", "that"),
    "appreciate" to listOf("it", "your", "the", "that"),
    "agree" to listOf("with", "that", "on"),
    "depends" to listOf("on", "upon"),
    "according" to listOf("to", "the"),
    "because" to listOf("of", "i", "it", "the", "we", "they"),
    "although" to listOf("it", "i", "we", "the"),
    "however" to listOf("i", "we", "it", "the"),
    "if" to listOf("you", "it", "we", "there", "not", "possible"),
    "but" to listOf("i", "it", "we", "not", "the", "also"),
    "and" to listOf("the", "i", "then", "also", "more", "let"),
    "or" to listOf("not", "something", "maybe", "we", "you"),
    "then" to listOf("we", "you", "i", "it", "the"),
    "than" to listOf("the", "expected", "before", "that"),
    "one" to listOf("more", "of", "thing", "second", "minute", "day"),
    "two" to listOf("days", "weeks", "hours", "minutes", "things"),
    "lot" to listOf("of", "more", "better"),
    "kind" to listOf("of", "regards"),
    "sort" to listOf("of", "out"),
    "out" to listOf("of", "the", "there", "here", "for"),
    "up" to listOf("to", "with", "for", "the", "and"),
    "down" to listOf("to", "the", "for"),
    "back" to listOf("to", "in", "soon", "home", "later"),
    "off" to listOf("the", "to", "work"),
    "away" to listOf("from", "for"),
    "git" to listOf("status", "commit", "push", "pull", "diff", "checkout", "merge", "rebase"),
    "android" to listOf("studio", "sdk", "keyboard", "app", "build", "device"),
    "pull" to listOf("request", "changes", "from"),
    "code" to listOf("review", "changes", "base", "is"),
    "unit" to listOf("test", "tests", "testing"),
    "build" to listOf("failed", "passed", "system", "error"),
    "test" to listOf("case", "cases", "suite", "passed", "failed"),
    "file" to listOf("name", "path", "size", "not"),
    "data" to listOf("structure", "base", "model", "set"),
    "user" to listOf("interface", "experience", "input", "name"),
    "system" to listOf("design", "error", "update", "settings"),
    "server" to listOf("error", "is", "side", "down"),
    "version" to listOf("control", "number", "is", "of"),
    "release" to listOf("notes", "build", "version", "date"),
    "bug" to listOf("fix", "report", "in"),
    "feature" to listOf("request", "branch", "flag")
)

// Compact Wubi 86 bootstrap table used before `rime_base_words.sqlite` finishes extracting

internal val WUBI_FALLBACK_ENGLISH_WORDS: List<Pair<String, Long>> = listOf(
    "the" to 1_000_000L, "be" to 950_000L, "to" to 940_000L, "of" to 930_000L, "and" to 920_000L,
    "a" to 910_000L, "in" to 900_000L, "that" to 890_000L, "have" to 880_000L, "it" to 870_000L,
    "for" to 860_000L, "not" to 850_000L, "on" to 840_000L, "with" to 830_000L, "he" to 820_000L,
    "as" to 810_000L, "you" to 805_000L, "do" to 800_000L, "at" to 795_000L, "this" to 790_000L,
    "but" to 785_000L, "his" to 780_000L, "by" to 775_000L, "from" to 770_000L, "they" to 765_000L,
    "we" to 760_000L, "say" to 755_000L, "her" to 750_000L, "she" to 745_000L, "or" to 740_000L,
    "an" to 735_000L, "will" to 730_000L, "my" to 725_000L, "one" to 720_000L, "all" to 715_000L,
    "would" to 710_000L, "there" to 705_000L, "their" to 700_000L, "what" to 695_000L, "so" to 690_000L,
    "up" to 685_000L, "out" to 680_000L, "if" to 675_000L, "about" to 670_000L, "who" to 665_000L,
    "get" to 660_000L, "which" to 655_000L, "go" to 650_000L, "me" to 645_000L, "when" to 640_000L,
    "make" to 635_000L, "can" to 630_000L, "like" to 625_000L, "time" to 620_000L, "no" to 615_000L,
    "just" to 610_000L, "him" to 605_000L, "know" to 600_000L, "take" to 595_000L, "people" to 590_000L,
    "into" to 585_000L, "year" to 580_000L, "your" to 575_000L, "good" to 570_000L, "some" to 565_000L,
    "could" to 560_000L, "them" to 555_000L, "see" to 550_000L, "other" to 545_000L, "than" to 540_000L,
    "then" to 535_000L, "now" to 530_000L, "look" to 525_000L, "only" to 520_000L, "come" to 515_000L,
    "its" to 510_000L, "over" to 505_000L, "think" to 500_000L, "also" to 495_000L, "back" to 490_000L,
    "after" to 485_000L, "use" to 480_000L, "two" to 475_000L, "how" to 470_000L, "our" to 465_000L,
    "work" to 460_000L, "first" to 455_000L, "well" to 450_000L, "way" to 445_000L, "even" to 440_000L,
    "new" to 435_000L, "want" to 430_000L, "because" to 425_000L, "any" to 420_000L, "these" to 415_000L,
    "give" to 410_000L, "day" to 405_000L, "most" to 400_000L, "us" to 395_000L, "is" to 960_000L,
    "are" to 875_000L, "was" to 865_000L, "were" to 740_000L, "been" to 710_000L, "has" to 730_000L,
    "had" to 720_000L, "did" to 680_000L, "does" to 660_000L, "hello" to 580_000L, "help" to 570_000L,
    "thanks" to 565_000L, "thank" to 560_000L, "please" to 555_000L, "world" to 540_000L, "android" to 530_000L,
    "keyboard" to 510_000L, "input" to 500_000L, "method" to 490_000L, "system" to 485_000L, "model" to 480_000L,
    "local" to 475_000L, "search" to 470_000L, "phone" to 465_000L, "message" to 460_000L, "update" to 455_000L,
    "version" to 450_000L, "check" to 445_000L, "build" to 440_000L, "test" to 435_000L, "code" to 430_000L,
    "file" to 425_000L, "data" to 420_000L, "user" to 415_000L, "name" to 410_000L, "number" to 405_000L,
    "always" to 400_000L, "already" to 395_000L, "again" to 390_000L, "around" to 385_000L, "another" to 380_000L,
    "available" to 375_000L, "actually" to 370_000L, "application" to 365_000L, "before" to 360_000L, "between" to 355_000L,
    "better" to 350_000L, "both" to 345_000L, "business" to 340_000L, "button" to 335_000L, "change" to 330_000L,
    "company" to 325_000L, "complete" to 320_000L, "config" to 315_000L, "context" to 310_000L, "continue" to 305_000L,
    "control" to 300_000L, "create" to 298_000L, "current" to 296_000L, "custom" to 294_000L, "default" to 292_000L,
    "delete" to 290_000L, "design" to 288_000L, "device" to 286_000L, "different" to 284_000L, "dictionary" to 282_000L,
    "display" to 280_000L, "download" to 278_000L, "during" to 276_000L, "each" to 274_000L, "early" to 272_000L,
    "easy" to 270_000L, "email" to 268_000L, "enable" to 266_000L, "engine" to 264_000L, "english" to 262_000L,
    "enough" to 260_000L, "error" to 258_000L, "every" to 256_000L, "everything" to 254_000L, "example" to 252_000L,
    "expect" to 250_000L, "export" to 248_000L, "external" to 246_000L, "family" to 244_000L, "fast" to 242_000L,
    "feature" to 240_000L, "find" to 238_000L, "finish" to 236_000L, "follow" to 234_000L, "format" to 232_000L,
    "forward" to 230_000L, "found" to 228_000L, "free" to 226_000L, "friend" to 224_000L, "full" to 222_000L,
    "function" to 220_000L, "future" to 218_000L, "general" to 216_000L, "github" to 214_000L, "global" to 212_000L,
    "going" to 210_000L, "google" to 208_000L, "great" to 206_000L, "group" to 204_000L, "happy" to 202_000L,
    "having" to 200_000L, "here" to 198_000L, "high" to 196_000L, "history" to 194_000L, "home" to 192_000L,
    "hope" to 190_000L, "hour" to 188_000L, "house" to 186_000L, "however" to 184_000L, "human" to 182_000L,
    "idea" to 180_000L, "image" to 178_000L, "import" to 176_000L, "important" to 174_000L, "include" to 172_000L,
    "index" to 170_000L, "information" to 168_000L, "install" to 166_000L, "instead" to 164_000L, "interface" to 162_000L,
    "internal" to 160_000L, "issue" to 158_000L, "item" to 156_000L, "keep" to 154_000L, "kotlin" to 152_000L,
    "language" to 150_000L, "large" to 148_000L, "last" to 146_000L, "later" to 144_000L, "layout" to 142_000L,
    "learn" to 140_000L, "least" to 138_000L, "leave" to 136_000L, "left" to 134_000L, "less" to 132_000L,
    "level" to 130_000L, "library" to 128_000L, "light" to 126_000L, "line" to 124_000L, "link" to 122_000L,
    "linux" to 120_000L, "list" to 118_000L, "little" to 116_000L, "live" to 114_000L, "load" to 112_000L,
    "long" to 110_000L, "looking" to 108_000L, "love" to 106_000L, "main" to 104_000L, "making" to 102_000L,
    "many" to 100_000L, "market" to 98_000L, "maybe" to 96_000L, "mean" to 94_000L, "memory" to 92_000L,
    "might" to 90_000L, "minute" to 88_000L, "mobile" to 86_000L, "mode" to 84_000L, "moment" to 82_000L,
    "money" to 80_000L, "month" to 79_000L, "more" to 78_000L, "morning" to 77_000L, "move" to 76_000L,
    "much" to 75_000L, "music" to 74_000L, "must" to 73_000L, "native" to 72_000L, "near" to 71_000L,
    "need" to 70_000L, "network" to 69_000L, "never" to 68_000L, "next" to 67_000L, "nice" to 66_000L,
    "night" to 65_000L, "normal" to 64_000L, "nothing" to 63_000L, "object" to 62_000L, "offline" to 61_000L,
    "often" to 60_000L, "once" to 59_000L, "online" to 58_000L, "open" to 57_000L, "option" to 56_000L,
    "order" to 55_000L, "output" to 54_000L, "page" to 53_000L, "part" to 52_000L, "person" to 51_000L,
    "pinyin" to 50_000L, "place" to 49_000L, "plan" to 48_000L, "play" to 47_000L, "plugin" to 46_000L,
    "point" to 45_000L, "possible" to 44_000L, "power" to 43_000L, "present" to 42_000L, "problem" to 41_000L,
    "process" to 40_000L, "product" to 39_000L, "program" to 38_000L, "project" to 37_000L, "provide" to 36_000L,
    "public" to 35_000L, "python" to 34_000L, "query" to 33_000L, "question" to 32_000L, "quick" to 31_000L,
    "quite" to 30_000L, "read" to 29_500L, "ready" to 29_000L, "real" to 28_500L, "really" to 28_000L,
    "reason" to 27_500L, "receive" to 27_000L, "record" to 26_500L, "release" to 26_000L, "remember" to 25_500L,
    "remove" to 25_000L, "report" to 24_500L, "request" to 24_000L, "require" to 23_500L, "result" to 23_000L,
    "return" to 22_500L, "right" to 22_000L, "room" to 21_500L, "running" to 21_000L, "same" to 20_500L,
    "schema" to 20_000L, "school" to 19_800L, "screen" to 19_600L, "script" to 19_400L, "second" to 19_200L,
    "section" to 19_000L, "security" to 18_800L, "select" to 18_600L, "send" to 18_400L, "server" to 18_200L,
    "service" to 18_000L, "setting" to 17_800L, "settings" to 17_600L, "several" to 17_400L, "should" to 17_200L,
    "show" to 17_000L, "side" to 16_800L, "simple" to 16_600L, "since" to 16_400L, "single" to 16_200L,
    "small" to 16_000L, "smart" to 15_800L, "something" to 15_600L, "source" to 15_400L, "space" to 15_200L,
    "special" to 15_000L, "sqlite" to 14_800L, "start" to 14_600L, "state" to 14_400L, "status" to 14_200L,
    "still" to 14_000L, "story" to 13_800L, "string" to 13_600L, "strong" to 13_400L, "studio" to 13_200L,
    "study" to 13_000L, "style" to 12_800L, "support" to 12_600L, "sure" to 12_400L, "switch" to 12_200L,
    "table" to 12_000L, "target" to 11_800L, "team" to 11_600L, "text" to 11_400L, "theme" to 11_200L,
    "thing" to 11_000L, "though" to 10_800L, "three" to 10_600L, "through" to 10_400L, "today" to 10_200L,
    "together" to 10_000L, "tomorrow" to 9_900L, "tonight" to 9_800L, "total" to 9_700L, "touch" to 9_600L,
    "true" to 9_500L, "type" to 9_400L, "under" to 9_300L, "understand" to 9_200L, "until" to 9_100L,
    "using" to 9_000L, "value" to 8_900L, "very" to 8_800L, "video" to 8_700L, "view" to 8_600L,
    "voice" to 8_500L, "wait" to 8_400L, "water" to 8_300L, "week" to 8_200L, "where" to 8_100L,
    "whether" to 8_000L, "while" to 7_900L, "white" to 7_800L, "whole" to 7_700L, "window" to 7_600L,
    "within" to 7_500L, "without" to 7_400L, "word" to 7_300L, "working" to 7_200L, "write" to 7_100L,
    "wubi" to 7_000L, "yesterday" to 6_900L, "young" to 6_800L,
    "ill" to 82_000L, "id" to 120_000L, "hell" to 65_000L, "shell" to 78_000L,
    "wed" to 42_000L, "shed" to 38_000L,
    "internet" to 9_500L, "computer" to 8_800L, "software" to 7_500L,
    "windows" to 9_500L, "developer" to 3_800L, "stopped" to 9_200L,
    "charger" to 1_800L, "terminal" to 2_800L, "hardware" to 4_200L,
    "too" to 42_000L, "bad" to 24_000L, "low" to 14_000L, "lot" to 28_000L,
    "dict" to 1_600L, "autocorrect" to 1_600L, "autocomplete" to 1_350L,
    "refactor" to 1_600L, "refactored" to 950L, "refactoring" to 1_350L,
    "unfortunately" to 4_200L, "definitely" to 7_400L, "occurrence" to 2_800L,
    "embarrass" to 750L, "embarrassing" to 1_600L, "maintenance" to 3_800L,
    "pronunciation" to 1_100L, "restaurant" to 4_800L, "terrible" to 5_800L
)
