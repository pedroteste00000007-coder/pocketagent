package dev.pocketagent.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownParserTest {

    @Test
    fun `headings require a space after the hash`() {
        assertEquals(MdBlock.Heading(1, "Título"), parseBlocks("# Título").single())
        assertEquals(MdBlock.Heading(2, "Sub"), parseBlocks("## Sub").single())
        assertEquals(MdBlock.Paragraph("#hashtag"), parseBlocks("#hashtag").single())
        assertEquals(MdBlock.Paragraph("###sem espaço"), parseBlocks("###sem espaço").single())
    }

    @Test
    fun `unordered lists keep bullets`() {
        val block = parseBlocks("- um\n- dois").single() as MdBlock.ListBlock
        assertEquals(listOf(MdListItem(null, "um"), MdListItem(null, "dois")), block.items)
    }

    @Test
    fun `numbered lists keep their own markers`() {
        val block = parseBlocks("1. primeiro\n2. segundo\n10. décimo").single() as MdBlock.ListBlock
        assertEquals(
            listOf(
                MdListItem("1.", "primeiro"),
                MdListItem("2.", "segundo"),
                MdListItem("10.", "décimo"),
            ),
            block.items,
        )
    }

    @Test
    fun `fenced code captures language and body`() {
        val block = parseBlocks("```kotlin\nval x = 1\nval y = 2\n```").single()
        assertEquals(MdBlock.Code("val x = 1\nval y = 2", "kotlin"), block)
    }

    @Test
    fun `paragraphs and quotes split on blank lines`() {
        val blocks = parseBlocks("linha 1\nlinha 2\n\n> citação\n\nfim")
        assertEquals(
            listOf(
                MdBlock.Paragraph("linha 1\nlinha 2"),
                MdBlock.Quote("citação"),
                MdBlock.Paragraph("fim"),
            ),
            blocks,
        )
    }

    @Test
    fun `snake case is not italic`() {
        assertEquals(
            listOf(InlineSpan.Plain("use snake_case_name here")),
            parseInline("use snake_case_name here"),
        )
        assertEquals(
            listOf(InlineSpan.Plain("_foo_bar")),
            parseInline("_foo_bar"),
        )
    }

    @Test
    fun `underscore italic works at word boundaries`() {
        assertEquals(
            listOf(InlineSpan.Plain("olá "), InlineSpan.Italic("mundo"), InlineSpan.Plain(" ok")),
            parseInline("olá _mundo_ ok"),
        )
    }

    @Test
    fun `bold code and asterisk italic`() {
        assertEquals(
            listOf(
                InlineSpan.Bold("forte"),
                InlineSpan.Plain(" e "),
                InlineSpan.Code("codigo"),
                InlineSpan.Plain(" e "),
                InlineSpan.Italic("ênfase"),
            ),
            parseInline("**forte** e `codigo` e *ênfase*"),
        )
    }

    @Test
    fun `spaced asterisks are not italic`() {
        assertEquals(listOf(InlineSpan.Plain("2 * 3 * 4")), parseInline("2 * 3 * 4"))
    }

    @Test
    fun `lone markers stay literal`() {
        assertEquals(listOf(InlineSpan.Plain("a _ b ` c *")), parseInline("a _ b ` c *"))
        assertTrue(parseBlocks("").isEmpty())
    }
}
