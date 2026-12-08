package dev.nexime.ime

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.Keep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import java.io.Closeable
import java.math.BigDecimal
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.E
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Pluggable JavaScript engine contract so Android can execute `@nexime/sdk` plugins
 * via embedded QuickJS (`app.cash.quickjs.QuickJs`), Android's built-in headless `WebView`,
 * or an injected unit-test evaluator without rewriting Desktop `.ts`/`.js` plugins.
 */
interface JsEvaluator : Closeable {
    suspend fun evaluate(script: String): String?
}

/**
 * Embedded QuickJS JNI adapter (activates automatically when `app.cash.quickjs.QuickJs` is on
 * the classpath, keeping cold-start < 2ms and RAM overhead < 1.5MB).
 */
class QuickJsReflectiveEvaluator private constructor(
    private val instance: Any,
    private val evaluateMethod: java.lang.reflect.Method,
    private val closeMethod: java.lang.reflect.Method,
    private val executor: ExecutorService,
    private val dispatcher: ExecutorCoroutineDispatcher,
    private val engineThread: Thread
) : JsEvaluator {

    private val closed = AtomicBoolean(false)

    companion object {
        fun tryCreate(): QuickJsReflectiveEvaluator? {
            val clazz = runCatching { Class.forName("app.cash.quickjs.QuickJs") }.getOrNull() ?: return null
            var capturedThread: Thread? = null
            val executor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "nexime-quickjs").apply {
                    isDaemon = true
                    capturedThread = this
                }
            }
            return try {
                val created = executor.submit<Triple<Any, java.lang.reflect.Method, java.lang.reflect.Method>?> {
                    val engine = clazz.getMethod("create").invoke(null) ?: return@submit null
                    val eval = clazz.getMethod("evaluate", String::class.java)
                    val close = clazz.getMethod("close")
                    Triple(engine, eval, close)
                }.get()
                val ownerThread = capturedThread
                if (created == null || ownerThread == null) {
                    executor.shutdown()
                    null
                } else {
                    QuickJsReflectiveEvaluator(
                        instance = created.first,
                        evaluateMethod = created.second,
                        closeMethod = created.third,
                        executor = executor,
                        dispatcher = executor.asCoroutineDispatcher(),
                        engineThread = ownerThread
                    )
                }
            } catch (_: Throwable) {
                executor.shutdown()
                null
            }
        }
    }

    override suspend fun evaluate(script: String): String? {
        if (closed.get()) return null
        return runCatching {
            withContext(dispatcher) {
                if (closed.get()) null
                else runCatching { evaluateMethod.invoke(instance, script)?.toString() }.getOrNull()
            }
        }.getOrNull()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val closeTask = Runnable {
            try {
                runCatching { closeMethod.invoke(instance) }
            } finally {
                runCatching { dispatcher.close() }
                executor.shutdown()
            }
        }
        if (Thread.currentThread() === engineThread) {
            closeTask.run()
        } else {
            runCatching { executor.execute(closeTask) }.onFailure {
                runCatching { dispatcher.close() }
                executor.shutdown()
            }
        }
    }
}

/**
 * Zero-dependency fallback evaluator backed by an offscreen Android `WebView` + `@JavascriptInterface`.
 */
@Keep
@SuppressLint("SetJavaScriptEnabled")
class HeadlessWebViewJsEvaluator(
    context: Context,
    private val onPluginCommit: (String) -> Unit,
    private val onPluginReplaceInput: (String) -> Unit
) : JsEvaluator {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    private val pageReady = CompletableDeferred<Unit>()
    private val webView: WebView

    init {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "HeadlessWebViewJsEvaluator must be instantiated on the Main thread"
        }
        webView = WebView(context.applicationContext ?: context).apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.domStorageEnabled = false
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    pageReady.complete(Unit)
                }
            }
            addJavascriptInterface(HostJsBridge(), "NeximeAndroidHost")
            loadDataWithBaseURL(
                "https://plugin.nexime.local/",
                "<!doctype html><html><body></body></html>",
                "text/html",
                "UTF-8",
                null
            )
        }
    }

    @Keep
    inner class HostJsBridge {
        @Keep
        @JavascriptInterface
        fun commit(text: String) {
            if (!closed.get()) mainHandler.post { if (!closed.get()) onPluginCommit(text) }
        }

        @Keep
        @JavascriptInterface
        fun replaceInput(newInput: String) {
            if (!closed.get()) mainHandler.post { if (!closed.get()) onPluginReplaceInput(newInput) }
        }
    }

    override suspend fun evaluate(script: String): String? {
        if (closed.get()) return null
        withTimeoutOrNull(2_000L) { pageReady.await() }
        if (closed.get()) return null
        return withContext(Dispatchers.Main.immediate) {
            if (closed.get()) return@withContext null
            suspendCancellableCoroutine { cont ->
                if (closed.get()) {
                    cont.resume(null)
                    return@suspendCancellableCoroutine
                }
                runCatching {
                    webView.evaluateJavascript(script) { rawJsonResult ->
                        if (cont.isActive) cont.resume(unescapeEvaluateJavascriptString(rawJsonResult))
                    }
                }.onFailure {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        pageReady.cancel()
        val destroyTask = Runnable {
            runCatching {
                webView.stopLoading()
                webView.removeJavascriptInterface("NeximeAndroidHost")
                webView.webViewClient = WebViewClient()
                webView.destroy()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) destroyTask.run() else mainHandler.post(destroyTask)
    }

    private fun unescapeEvaluateJavascriptString(raw: String?): String? {
        if (raw == null || raw == "null") return null
        if (raw.length >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
            return runCatching { JSONArray("[$raw]").getString(0) }.getOrDefault(raw)
        }
        return raw
    }
}

/**
 * Zero-eval recursive-descent scientific expression evaluator for `/calc`, `=...`, and universal `v` mode.
 */
internal object SafeMathEvaluator {

    internal fun evaluate(expr: String): Double? = evaluateOrNull(expr)

    internal fun evaluateOrNull(expr: String): Double? = runCatching {
        val normalized = expr
            .replace("。", ".").replace("×", "*").replace("÷", "/")
            .replace("（", "(").replace("）", ")").replace("**", "^").trim()
        if (normalized.isEmpty()) return null
        val parser = Parser(normalized)
        val result = parser.parseExpression()
        parser.skipWhitespace()
        if (!parser.isAtEnd()) null else result
    }.getOrNull()

    internal fun formatNumber(value: Double): String {
        if (value == 0.0 || abs(value) < 1e-15) return "0"
        val bd = BigDecimal.valueOf(value).stripTrailingZeros()
        return if (bd.scale() <= 0 && abs(value) < 1e15) bd.toPlainString() else bd.toString()
    }

    private class Parser(private val s: String) {
        private var pos = 0
        fun isAtEnd(): Boolean = pos >= s.length
        fun skipWhitespace() { while (pos < s.length && s[pos].isWhitespace()) pos++ }

        fun parseExpression(): Double {
            var left = parseTerm()
            while (true) {
                skipWhitespace()
                val op = if (pos < s.length) s[pos] else break
                if (op == '+') { pos++; left += parseTerm() }
                else if (op == '-') { pos++; left -= parseTerm() }
                else break
            }
            return left
        }

        private fun parseTerm(): Double {
            var left = parsePower()
            while (true) {
                skipWhitespace()
                when (if (pos < s.length) s[pos] else break) {
                    '*' -> { pos++; left *= parsePower() }
                    '/' -> { pos++; val d = parsePower(); if (d == 0.0) throw ArithmeticException("div by zero"); left /= d }
                    '%' -> { pos++; val d = parsePower(); if (d == 0.0) throw ArithmeticException("mod by zero"); left %= d }
                    else -> return left
                }
            }
            return left
        }

        private fun parsePower(): Double {
            val base = parseUnary()
            skipWhitespace()
            return if (pos < s.length && s[pos] == '^') { pos++; base.pow(parsePower()) } else base
        }

        private fun parseUnary(): Double {
            skipWhitespace()
            if (pos < s.length) {
                if (s[pos] == '+') { pos++; return parseUnary() }
                if (s[pos] == '-') { pos++; return -parseUnary() }
            }
            return parsePrimary()
        }

        private fun parsePrimary(): Double {
            skipWhitespace()
            if (pos >= s.length) throw IllegalArgumentException("Unexpected end")
            if (s[pos] == '(') {
                pos++
                val inner = parseExpression()
                skipWhitespace()
                if (pos >= s.length || s[pos] != ')') throw IllegalArgumentException("Missing ')'")
                pos++
                return inner
            }
            if (s[pos].isDigit() || s[pos] == '.') {
                val start = pos
                var sawDot = false
                while (pos < s.length && (s[pos].isDigit() || (!sawDot && s[pos] == '.'))) {
                    if (s[pos] == '.') sawDot = true
                    pos++
                }
                return s.substring(start, pos).toDouble()
            }
            if (s[pos].isLetter()) {
                val start = pos
                while (pos < s.length && (s[pos].isLetter() || s[pos].isDigit())) pos++
                val ident = s.substring(start, pos).lowercase(Locale.ROOT)
                skipWhitespace()
                if (pos < s.length && s[pos] == '(') {
                    pos++
                    val arg = parseExpression()
                    skipWhitespace()
                    if (pos >= s.length || s[pos] != ')') throw IllegalArgumentException("Missing ')'")
                    pos++
                    return when (ident) {
                        "sin" -> sin(arg); "cos" -> cos(arg); "tan" -> tan(arg)
                        "sqrt" -> if (arg >= 0.0) sqrt(arg) else throw ArithmeticException("sqrt(<0)")
                        "abs" -> abs(arg)
                        "ln" -> if (arg > 0.0) ln(arg) else throw ArithmeticException("ln(<=0)")
                        "log", "log10" -> if (arg > 0.0) log10(arg) else throw ArithmeticException("log(<=0)")
                        else -> throw IllegalArgumentException("Unknown fn: $ident")
                    }
                }
                return when (ident) {
                    "pi" -> PI; "e" -> E
                    else -> throw IllegalArgumentException("Unknown const: $ident")
                }
            }
            throw IllegalArgumentException("Unexpected char: ${s[pos]}")
        }
    }
}
