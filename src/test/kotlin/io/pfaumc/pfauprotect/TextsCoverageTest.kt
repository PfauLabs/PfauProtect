package io.pfaumc.pfauprotect

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readText

// A message is written as tr(english, russian) where it is said. Scans the sources: nothing said or handed to
// Brigadier as a bare literal, and every tr() carries a Russian text. A message built in a variable is not seen
// here; the live run with PPT_LANG=ru catches it.
class TextsCoverageTest {
    private val sources: List<Pair<String, String>> by lazy {
        Files.walk(Path.of(System.getProperty("pfauprotect.sources"))).use { paths ->
            paths.filter { it.extension == "kt" }.toList()
        }.map { it.fileName.toString() to it.readText() }
    }

    @Test
    fun `nothing is said as a bare literal`() {
        val calls = sources.flatMap { (file, source) ->
            SAYING.findAll(source).map { file to firstArgument(source, it.range.last + 1) }.toList()
        }
        assertTrue(calls.size >= 60, "only ${calls.size} saying calls found in the sources")
        val bare = calls.filter { (_, argument) ->
            if (argument.startsWith("\"")) LETTER.containsMatchIn(staticText(argument)) else CHOSEN.containsMatchIn(argument)
        }
            .map { (file, argument) -> "$file: $argument" }
        assertEquals(emptyList<String>(), bare, "wrap each in tr(english, russian) or give it a Texts getter")
    }

    // A refusal handed back by a `when` is said by the caller through a variable, where the scan above cannot see it.
    @Test
    fun `no branch answers with a bare sentence`() {
        val bare = sources.flatMap { (file, source) -> BRANCH.findAll(source).map { "$file: ${it.value}" }.toList() }
        assertEquals(emptyList<String>(), bare, "wrap each in tr(english, russian)")
    }

    @Test
    fun `every tr has a Russian text`() {
        val calls = sources.flatMap { (file, source) ->
            TR.findAll(source).filterNot { source.substring(maxOf(0, it.range.first - 4), it.range.first) == "fun " }
                .map { file to arguments(source, it.range.last + 1) }.toList()
        }
        assertTrue(calls.size >= 100, "only ${calls.size} tr calls found in the sources")
        // A Russian text that is not a literal (a field of a table, a parameter) is checked where it is written.
        val missing = calls.filter { (_, args) -> args.size == 2 && args[1].startsWith("\"") && !CYRILLIC.containsMatchIn(args[1]) }
            .map { (file, args) -> "$file: ${args.first()}" }
        assertEquals(emptyList<String>(), missing)
    }

    // The words a literal says itself, without the values its templates fill in.
    private fun staticText(argument: String): String {
        var text = argument
        while (TEMPLATE.containsMatchIn(text)) text = text.replace(TEMPLATE, "")
        return LITERAL.findAll(text).joinToString(" ") { it.groupValues[1] }
    }

    // The text of the first argument from `start`, which opens right after the call's parenthesis: whole where it is a
    // sentence, or a choice between some.
    private fun firstArgument(source: String, start: Int): String {
        val rest = source.substring(start).trimStart()
        return if (rest.startsWith("\"") || rest.startsWith("if (")) arguments(source, start).first() else rest.take(1)
    }

    // The top-level arguments of the call whose parenthesis opens just before `start`, as written.
    private fun arguments(source: String, start: Int): List<String> {
        val out = ArrayList<String>()
        var depth = 1
        var i = start
        var from = start
        while (i < source.length && depth > 0) {
            when (source[i]) {
                '"' -> i = endOfString(source, i) - 1
                '(', '[', '{' -> depth++
                ')', ']', '}' -> {
                    depth--
                    if (depth == 0) out += source.substring(from, i).trim()
                }
                ',' -> if (depth == 1) {
                    out += source.substring(from, i).trim()
                    from = i + 1
                }
            }
            i++
        }
        return out.filter { it.isNotEmpty() }
    }

    // The index past the string literal that opens at `start`, templates and the strings inside them included.
    private fun endOfString(source: String, start: Int): Int {
        var i = start + 1
        while (source[i] != '"') {
            when {
                source[i] == '\\' -> i += 2
                source[i] == '$' && source[i + 1] == '{' -> {
                    var depth = 1
                    i += 2
                    while (depth > 0) {
                        when (source[i]) {
                            '{' -> depth++
                            '}' -> depth--
                            '"' -> i = endOfString(source, i) - 1
                        }
                        i++
                    }
                }
                else -> i++
            }
        }
        return i + 1
    }

    private companion object {
        val SAYING = Regex("""(?<![\w.])(?:say|sayNamed|said|LiteralMessage|Refused)\(|\.(?:say|sayNamed)\(""")
        val TR = Regex("""(?<![\w.])(?:tr|Phrase|report)\(""")
        val BRANCH = Regex("""->\s*"[A-Z][^"]* [^"]*"""")
        val CHOSEN = Regex("""(?:\)|\belse)\s*"[A-Z][^"]* [^"]*"""")
        val CYRILLIC = Regex("[а-яА-ЯёЁ]")
        val LETTER = Regex("[A-Za-z]")
        val TEMPLATE = Regex("""\$\{[^{}]*}""")
        val LITERAL = Regex(""""([^"]*)"""")
    }
}
