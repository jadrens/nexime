package dev.nexime.ime

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class I18nAuditTest {
    private val main = generateSequence(File("").absoluteFile) { it.parentFile }
        .flatMap { sequenceOf(it.resolve("src/main"), it.resolve("android/app/src/main"), it.resolve("app/src/main")) }
        .firstOrNull { it.resolve("java/dev/nexime/ime").isDirectory }
        ?: error("Cannot find the Android app's src/main directory")

    @Test
    fun composeTextUsesResources() {
        val java = main.resolve("java")
        val findings = java.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { file ->
            val path = file.relativeTo(java).invariantSeparatorsPath.removePrefix("dev/nexime/ime/")
            val source = file.readText()
            textLiterals(source).filter { it.value !in allowedText[path].orEmpty() }.map { literal ->
                val line = source.take(literal.range.first).count { it == '\n' } + 1
                "$path:$line: ${literal.value}"
            }
        }.toList().sorted()
        assertTrue("Use stringResource for user-facing Compose Text:\n${findings.joinToString("\n")}", findings.isEmpty())
    }

    @Test
    fun translationsAreCompleteAndKeepFormatArguments() {
        val res = main.resolve("res")
        val default = catalog(res.resolve("values"))
        assertTrue("Default string catalog is empty", default.strings.isNotEmpty())
        for (locale in listOf("values-zh-rCN", "values-zh-rTW", "values-ja")) {
            val translated = catalog(res.resolve(locale))
            assertKeyParity(locale, "string", default.strings.keys, translated.strings.keys - default.nonTranslatable)
            assertKeyParity(locale, "plurals", default.plurals.keys, translated.plurals.keys)
            for ((key, translation) in translated.strings) {
                val original = default.strings[key] ?: continue
                assertEquals("$locale string/$key format specifiers", formatOf(original), formatOf(translation))
            }
            for ((key, quantities) in translated.plurals) {
                val originals = default.plurals.getValue(key)
                for ((quantity, translation) in quantities) {
                    // Locales need different plural categories; Android falls back to "other".
                    val original = originals[quantity] ?: originals.getValue("other")
                    assertEquals("$locale plurals/$key[$quantity] format specifiers", formatOf(original), formatOf(translation))
                }
            }
        }
    }

    @Test
    fun resourcesDoNotUseLegacyBrand() {
        val legacyBrand = "CyIME"
        val findings = main.resolve("res").walkTopDown().filter { it.isFile }.mapNotNull { file ->
            val path = file.relativeTo(main).invariantSeparatorsPath
            path.takeIf { legacyBrand in path || legacyBrand in file.readText() }
        }.toList().sorted()
        assertTrue("Legacy branding in resources:\n${findings.joinToString("\n")}", findings.isEmpty())
    }

    private fun catalog(dir: File): Catalog {
        val files = dir.listFiles { file -> file.isFile && file.extension == "xml" }
        check(!files.isNullOrEmpty()) { "No resource XML under $dir" }
        val strings = mutableMapOf<String, String>()
        val plurals = mutableMapOf<String, Map<String, String>>()
        val nonTranslatable = mutableSetOf<String>()
        val parser = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder()
        for (file in files.sortedBy { it.name }) {
            for (entry in parser.parse(file).documentElement.elements()) {
                if (entry.tagName != "string" && entry.tagName != "plurals") continue
                val name = entry.getAttribute("name")
                val location = "${dir.name}/${file.name}: ${entry.tagName}/$name"
                check(name.isNotBlank()) { "$location: missing resource name" }
                if (entry.tagName == "string") {
                    check(name !in strings && name !in nonTranslatable) { "$location: duplicate string" }
                    if (entry.getAttribute("translatable") == "false") {
                        nonTranslatable += name
                    } else {
                        strings[name] = entry.nonEmptyText(location)
                    }
                } else {
                    val quantities = mutableMapOf<String, String>()
                    for (item in entry.elements().filter { it.tagName == "item" }) {
                        val quantity = item.getAttribute("quantity")
                        check(quantity in pluralQuantities && quantity !in quantities) { "$location: invalid or duplicate quantity '$quantity'" }
                        quantities[quantity] = item.nonEmptyText("$location[$quantity]")
                    }
                    check("other" in quantities) { "$location: missing 'other' quantity" }
                    check(plurals.put(name, quantities) == null) { "$location: duplicate plurals" }
                }
            }
        }
        return Catalog(strings, plurals, nonTranslatable)
    }

    private fun Element.elements(): List<Element> = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }

    private fun Element.nonEmptyText(location: String): String =
        textContent.also { check(it.trim().removeSurrounding("\"").isNotBlank()) { "$location: empty translation" } }

    private fun assertKeyParity(locale: String, kind: String, expected: Set<String>, actual: Set<String>) {
        assertEquals(
            "$locale $kind keys: missing=${(expected - actual).sorted()}, extra=${(actual - expected).sorted()}",
            expected.sorted(),
            actual.sorted()
        )
    }

    private fun formatOf(text: String): Pair<List<String>, List<String>> {
        val (indexed, implicit) = formatSpecifier.findAll(text).map { it.value }.partition { '$' in it }
        return indexed.sorted() to implicit
    }

    private fun textLiterals(source: String): Sequence<MatchResult> = sequence {
        val tokens = kotlinToken.findAll(source).filterNot { it.value.startsWith("//") || it.value.startsWith("/*") }.toList()
        for (i in 0 until tokens.size - 2) {
            if (tokens[i].value != "Text" || tokens[i + 1].value != "(") continue
            var depth = 0
            var argumentStart = true
            for (j in i + 2 until tokens.size) {
                val token = tokens[j]
                if (depth == 0 && token.value == ")") break
                if (depth == 0 && argumentStart) {
                    val literal = when {
                        token.value == "text" && tokens.getOrNull(j + 1)?.value == "=" -> tokens.getOrNull(j + 2)
                        j == i + 2 -> token
                        else -> null
                    }
                    if (literal?.value?.startsWith('"') == true) yield(literal)
                }
                argumentStart = depth == 0 && token.value == ","
                when (token.value) {
                    "(", "[", "{" -> depth++
                    ")", "]", "}" -> depth--
                }
            }
        }
    }

    private data class Catalog(
        val strings: Map<String, String>,
        val plurals: Map<String, Map<String, String>>,
        val nonTranslatable: Set<String>
    )

    private companion object {
        val formatSpecifier = Regex("%(?:\\d+\\$)?[-#+ 0,(<]*\\d*(?:\\.\\d+)?(?:[tT][a-zA-Z]|[bBhHsScCdoxXeEfgGaA%n])")
        val pluralQuantities = setOf("zero", "one", "two", "few", "many", "other")
        val kotlinToken = Regex(
            "//[^\\r\\n]*|/\\*[\\s\\S]*?\\*/|\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\r\\n])*\"|" +
                "'(?:\\\\.|[^'\\\\\\r\\n])*'|[\\p{L}\\p{N}_]+|[^\\s]"
        )

        // Exact source spellings, scoped to their widgets: key legends or symbolic decorations, not copy.
        val allowedText = mapOf(
            "ui/candidate/CandidatePrimaryStrip.kt" to setOf("\"✨\$fancyLabel\""),
            "ui/candidate/EmojiAndKaomojiPanel.kt" to setOf("\"ABC\""),
            "ui/candidate/ComposingAndHeaderBar.kt" to setOf("\"'\""),
            "ui/candidate/InlineTranslateAndAutofillBars.kt" to setOf("\"→ \$resultText\""),
            "ui/panels/LatexKeyboardPanel.kt" to setOf("\"abc\"", "\"\\\$|\\\$\""),
            "ui/panels/TextEditAndMiniAsciiPanel.kt" to setOf("\",\""),
            "ui/panels/ToolbarActionSpecs.kt" to setOf("\"+ \$snippet\""),
            "ui/panels/ClipboardHistoryPanel.kt" to setOf("\"+ \$preset\""),
            "ui/keyboard/ActionAndControlKeycaps.kt" to setOf("\"◀\"", "\"▶\""),
            "ui/panels/QuickPhrasesPanel.kt" to setOf("\"+ \$snippet\"")
        )
    }
}
