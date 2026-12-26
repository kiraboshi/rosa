package com.mobiinfer.demo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The phone's regex engine is not the computer's. Android compiles a pattern
 * with ICU, which refuses what Java accepts, and the unit tests run on Java's,
 * so they pass either way. On 2026-12-26 one bare `}` in a pattern of the
 * secrets code kept the app from starting for four builds while every test
 * passed.
 *
 * So every pattern written as a plain literal is read back out of the sources
 * and checked for what the phone refuses. The list is what the Z Fold 8 itself
 * rejected when probed that day (`phone-state/regex_audit.py` and
 * `RegexCheck.java` compile a list on the device): a brace outside an
 * interval, `{,n}`, `(?P<name>…)`, `(?'name'…)`, `(?U)`, `\0`, one quantifier
 * on another, and a look-behind with no bound. Possessive quantifiers, `\h`,
 * `\R` and `(?<name>…)` it takes.
 */
class PhoneRegexTest {

    private val sources: File = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }

    private val triple = "\"\"\""

    /** Kotlin and Java cut into raw strings, strings, characters, comments and the rest. */
    private val token = Regex(
        "(" + Regex.escape(triple) + """[\s\S]*?(?:${Regex.escape(triple)}|$))""" +
            """|("(?:\\.|[^"\\\n])*")|('(?:\\.|[^'\\\n])*')|(//[^\n]*)|(/\*[\s\S]*?(?:\*/|$))|([A-Za-z_][A-Za-z0-9_]*|\s+|.)""",
    )

    private val interval = Regex("""\{[0-9]+(,[0-9]*)?\}""")

    /** A dollar is a template only before a name or a brace; the anchor at the end of a regex is only a dollar. */
    private val template = Regex("""(?<!\\)\$[A-Za-z_{]""")

    private class Token(val kind: Char, val text: String, val line: Int) {
        val literal: Boolean get() = kind == 'r' || kind == 's'
    }

    private class Found(val at: String, val pattern: String)

    @Test
    fun noPatternWrittenAsALiteralUsesWhatThePhonesEngineRefuses() {
        val patterns = patterns()
        // The reading itself is checked: the app has far more than a handful, and the one that crashed it is among them.
        assertTrue("only ${patterns.size} patterns were found", patterns.size >= 60)
        assertTrue(patterns.any { it.pattern.contains("secret:(") })

        val refused = patterns.mapNotNull { found -> problems(found.pattern).takeIf { it.isNotEmpty() }?.let { found.at + " " + it } }
        assertTrue("the phone's regex engine refuses:\n" + refused.joinToString("\n"), refused.isEmpty())
    }

    @Test
    fun theRulesAreTheOnesThePhoneGave() {
        for (safe in listOf(
            """\$\{secret:([a-z0-9][a-z0-9_.-]{0,47})\}""", """^[a-z0-9][a-z0-9_.-]{0,47}$""", """[^\\p{L}\\p{N}']+""",
            "a*+ b*? (?<name>a) \\h \\R (a|)", "x{2} x{2,} x{2,4}", "[a-z&&[^bc]] {2} inside [{}]", "(?<=a{2,3}b)c", "(?<=a[+*]b)c",
        )) {
            assertEquals(safe, emptyList<String>(), problems(safe))
        }
        assertEquals(
            listOf("at 14: a brace outside an interval", "at 16: a brace outside an interval", "at 18: a brace outside an interval"),
            problems("""\$\{secret:(a)} {x}"""),
        )
        for (bad in listOf("x{,4}", "x{", "a{2", "(?P<name>a)", "(?'name'a)", "(?U)a", "\\0x", "a**", "(?<=ab*)c", "(?<!a{2,})c")) {
            assertTrue(bad, problems(bad).isNotEmpty())
        }
    }

    /** What the phone refuses in [pattern], each where it is; empty when there is nothing. */
    private fun problems(pattern: String): List<String> {
        val found = ArrayList<String>()
        var i = 0
        var inClass = false
        while (i < pattern.length) {
            val c = pattern[i]
            if (c == '\\') {
                if (pattern.getOrNull(i + 1) == '0' && pattern.getOrNull(i + 2)?.isDigit() != true) found += "at $i: an octal escape"
                i += 2
                continue
            }
            if (inClass) {
                if (c == ']') inClass = false
                i++
                continue
            }
            when (c) {
                '[' -> inClass = true
                '{', '}' -> {
                    val bounded = interval.matchAt(pattern, i)
                    if (bounded != null) {
                        i = bounded.range.last + 1
                        continue
                    }
                    found += "at $i: a brace outside an interval"
                }
                '(' -> when {
                    pattern.startsWith("(?P<", i) -> found += "at $i: a Python-style name"
                    pattern.startsWith("(?'", i) -> found += "at $i: a .NET-style name"
                    pattern.startsWith("(?U)", i) -> found += "at $i: the Unicode-case flag"
                    pattern.startsWith("(?<=", i) || pattern.startsWith("(?<!", i) -> {
                        val body = StringBuilder()
                        var depth = 1
                        var inner = false
                        var j = i + 3
                        while (j < pattern.length && depth > 0) {
                            val d = pattern[j]
                            when {
                                d == '\\' -> {
                                    j++
                                    if (depth == 1) body.append('x')
                                }
                                inner -> if (d == ']') inner = false
                                d == '[' -> inner = true
                                d == '(' -> depth++
                                d == ')' -> depth--
                                depth == 1 -> body.append(d)
                            }
                            j++
                        }
                        // A quantifier that has no end cannot be stepped back from.
                        if (Regex("""[*+]|\{[0-9]+,\}""").containsMatchIn(body)) found += "at $i: a look-behind with no bound"
                        i = j
                        continue
                    }
                }
                '*' -> if (i > 0 && pattern[i - 1] in "*+?}") found += "at $i: one quantifier on another"
            }
            i++
        }
        return found
    }

    /** Every pattern given to Regex(…) as plain literals, or to a literal's own toRegex(). */
    private fun patterns(): List<Found> {
        val found = ArrayList<Found>()
        for (file in sources.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }) {
            val tokens = tokens(file.readText())
            val name = file.path.replace(File.separatorChar, '/').substringAfter("/com/mobiinfer/demo/")
            var i = 0
            while (i < tokens.size) {
                val t = tokens[i]
                // "…".toRegex()
                if (t.literal) {
                    val next = tokens.subList(i + 1, minOf(i + 6, tokens.size)).filter { it.kind == ' ' && it.text.isNotBlank() }.take(3)
                    if (next.map { it.text } == listOf(".", "toRegex", "(")) {
                        literal(t)?.let { found += Found("$name:${t.line}", it) }
                    }
                    i++
                    continue
                }
                // Regex( … ): the first argument, when it is literals joined with a plus and nothing else.
                if (t.text == "Regex" || t.text == "compile") {
                    val open = tokens.drop(i + 1).firstOrNull { it.kind != ' ' || it.text.isNotBlank() }
                    if (open?.text == "(") {
                        var depth = 1
                        var k = i + 2
                        val argument = ArrayList<Token>()
                        argument@ while (k < tokens.size) {
                            val a = tokens[k]
                            if (a.kind == ' ' && a.text.isNotBlank()) {
                                when (a.text) {
                                    "(" -> depth++
                                    ")" -> {
                                        depth--
                                        if (depth == 0) break@argument
                                    }
                                    "," -> if (depth == 1) break@argument
                                    "+" -> Unit
                                    else -> argument += Token(' ', a.text, a.line) // code: the run settles it
                                }
                            } else if (a.literal) {
                                argument += a
                            }
                            k++
                        }
                        val bodies = argument.filter { it.literal }.map(::literal)
                        // What is built at run time is compiled at run time too, on the phone: nothing to see here.
                        if (argument.isNotEmpty() && argument.all { it.literal } && bodies.none { it == null }) {
                            found += Found("$name:${t.line}", bodies.joinToString(""))
                        }
                        i = k
                        continue
                    }
                }
                i++
            }
        }
        return found
    }

    /** Kinds: 'r' a raw string, 's' a string, 'c' a character, 'l' and 'b' comments, ' ' the rest of the code. */
    private fun tokens(text: String): List<Token> {
        val out = ArrayList<Token>()
        var line = 1
        for (m in token.findAll(text)) {
            val kind = when {
                m.groups[1] != null -> 'r'
                m.groups[2] != null -> 's'
                m.groups[3] != null -> 'c'
                m.groups[4] != null -> 'l'
                m.groups[5] != null -> 'b'
                else -> ' '
            }
            out += Token(kind, m.value, line)
            line += m.value.count { it == '\n' }
        }
        return out
    }

    /** The characters of a string literal; null when it holds a template, which only the run can settle. */
    private fun literal(t: Token): String? {
        val raw = t.kind == 'r'
        if (raw && !t.text.endsWith(triple)) return null
        val body = if (raw) t.text.substring(3, t.text.length - 3) else t.text.substring(1, t.text.length - 1)
        if (template.containsMatchIn(body)) return null
        return if (raw) body else unescape(body)
    }

    private fun unescape(body: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < body.length) {
            if (body[i] == '\\' && i + 1 < body.length) {
                when (val next = body[i + 1]) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    'r' -> out.append('\r')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    'u' -> if (i + 6 <= body.length && body.substring(i + 2, i + 6).toIntOrNull(16) != null) {
                        out.append(body.substring(i + 2, i + 6).toInt(16).toChar())
                        i += 4
                    } else {
                        // Kotlin has no form feed to give; neither has this: the source said so, and it is kept as it was.
                        out.append('\\')
                        out.append('u')
                    }
                    else -> out.append(next)
                }
                i += 2
            } else {
                out.append(body[i])
                i++
            }
        }
        return out.toString()
    }
}
