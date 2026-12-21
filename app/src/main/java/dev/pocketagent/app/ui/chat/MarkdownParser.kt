package dev.pocketagent.app.ui.chat

internal sealed interface MdBlock {
    data class Code(val code: String, val language: String) : MdBlock
    data class Heading(val level: Int, val text: String) : MdBlock
    data class ListBlock(val items: List<MdListItem>) : MdBlock
    data class Paragraph(val text: String) : MdBlock
    data class Quote(val text: String) : MdBlock
}

/** [marker] is null for bullets; ordered items keep their source number ("1.", "2."). */
internal data class MdListItem(val marker: String?, val text: String)

internal sealed interface InlineSpan {
    data class Plain(val text: String) : InlineSpan
    data class Code(val text: String) : InlineSpan
    data class Bold(val text: String) : InlineSpan
    data class Italic(val text: String) : InlineSpan
}

private val orderedItem = Regex("^(\\d+)[.)]\\s+(.*)$")
private val unorderedItem = Regex("^[-*+]\\s+(.*)$")

private fun headingLevel(line: String): Int? {
    if (!line.startsWith("#")) return null
    val level = line.takeWhile { it == '#' }.length
    if (level !in 1..6) return null
    // CommonMark requires a space after the marker: "#Heading" is plain text.
    if (line.getOrNull(level) != ' ') return null
    return level
}

private fun listItem(line: String): MdListItem? {
    orderedItem.matchEntire(line)?.let { match ->
        return MdListItem("${match.groupValues[1]}.", match.groupValues[2].trim())
    }
    unorderedItem.matchEntire(line)?.let { match ->
        return MdListItem(null, match.groupValues[1].trim())
    }
    return null
}

internal fun parseBlocks(source: String): List<MdBlock> {
    val blocks = mutableListOf<MdBlock>()
    val paragraph = StringBuilder()

    fun flushParagraph() {
        val text = paragraph.toString().trim()
        if (text.isNotEmpty()) blocks += MdBlock.Paragraph(text)
        paragraph.setLength(0)
    }

    val lines = source.replace("\r\n", "\n").split('\n')
    var i = 0
    while (i < lines.size) {
        val raw = lines[i]
        val trimmed = raw.trimStart()
        val heading = headingLevel(trimmed)
        val item = listItem(trimmed)
        when {
            trimmed.startsWith("```") -> {
                flushParagraph()
                val language = trimmed.removePrefix("```").trim()
                val code = StringBuilder()
                i++
                while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                    if (code.isNotEmpty()) code.append('\n')
                    code.append(lines[i])
                    i++
                }
                if (i < lines.size) i++
                blocks += MdBlock.Code(code.toString(), language)
            }

            trimmed.isEmpty() -> {
                flushParagraph()
                i++
            }

            heading != null -> {
                flushParagraph()
                val text = trimmed.drop(heading).trim()
                if (text.isNotEmpty()) blocks += MdBlock.Heading(heading, text)
                i++
            }

            item != null -> {
                flushParagraph()
                val items = mutableListOf<MdListItem>()
                while (i < lines.size) {
                    val next = listItem(lines[i].trimStart()) ?: break
                    items += next
                    i++
                }
                blocks += MdBlock.ListBlock(items)
            }

            trimmed.startsWith(">") -> {
                flushParagraph()
                val text = trimmed.removePrefix(">").trim()
                if (text.isNotEmpty()) blocks += MdBlock.Quote(text)
                i++
            }

            else -> {
                if (paragraph.isNotEmpty()) paragraph.append('\n')
                paragraph.append(raw)
                i++
            }
        }
    }
    flushParagraph()
    return blocks
}

internal fun parseInline(source: String): List<InlineSpan> {
    val spans = mutableListOf<InlineSpan>()
    val plain = StringBuilder()

    fun flushPlain() {
        if (plain.isNotEmpty()) {
            spans += InlineSpan.Plain(plain.toString())
            plain.setLength(0)
        }
    }

    var i = 0
    while (i < source.length) {
        when {
            source[i] == '`' -> {
                val end = source.indexOf('`', i + 1)
                if (end > i + 1) {
                    flushPlain()
                    spans += InlineSpan.Code(source.substring(i + 1, end))
                    i = end + 1
                } else {
                    plain.append(source[i])
                    i++
                }
            }

            source.startsWith("**", i) -> {
                val end = source.indexOf("**", i + 2)
                if (end > i + 2 && !source[i + 2].isWhitespace() && !source[end - 1].isWhitespace()) {
                    flushPlain()
                    spans += InlineSpan.Bold(source.substring(i + 2, end))
                    i = end + 2
                } else {
                    plain.append(source[i])
                    i++
                }
            }

            source[i] == '*' || source[i] == '_' -> {
                val closing = closingMarker(source, i, source[i])
                if (closing != null) {
                    flushPlain()
                    spans += InlineSpan.Italic(source.substring(i + 1, closing))
                    i = closing + 1
                } else {
                    plain.append(source[i])
                    i++
                }
            }

            else -> {
                plain.append(source[i])
                i++
            }
        }
    }
    flushPlain()
    return spans
}

/**
 * Finds a closing emphasis marker that CommonMark would accept. `_` never
 * opens or closes inside a word, so snake_case identifiers stay intact.
 */
private fun closingMarker(source: String, open: Int, marker: Char): Int? {
    val first = source.getOrNull(open + 1) ?: return null
    if (first.isWhitespace()) return null
    if (marker == '_') {
        val previous = source.getOrNull(open - 1)
        if (previous != null && previous.isLetterOrDigit()) return null
    }
    var index = open + 1
    while (true) {
        index = source.indexOf(marker, index)
        if (index < 0) return null
        val before = source[index - 1]
        val after = source.getOrNull(index + 1)
        val closes = !before.isWhitespace() &&
            (marker != '_' || after == null || !after.isLetterOrDigit())
        if (closes) return index
        index++
    }
}
