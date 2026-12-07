package com.mipulse.ai.ui.markdown

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import com.mipulse.ai.ui.theme.Blue
import com.mipulse.ai.ui.theme.Surface1
import org.commonmark.ext.gfm.tables.*
import org.commonmark.node.*
import org.commonmark.parser.Parser

internal sealed interface MdBlock {
    data class Prose(val text: AnnotatedString, val heading: Int = 0) : MdBlock
    data class MarkdownFile(val body: List<MdBlock>) : MdBlock
    data class CodeBox(val code: String, val language: String) : MdBlock
    data class ListBox(val start: Int?, val items: List<List<MdBlock>>) : MdBlock
    data class Quote(val body: List<MdBlock>) : MdBlock
    data class Table(val rows: List<List<AnnotatedString>>) : MdBlock
    data object Rule : MdBlock
}

/** Native text only. Model-generated HTML, URLs and image references never execute or fetch. */
internal object MarkdownDocument {
    private val parser = Parser.builder().extensions(listOf(TablesExtension.create())).build()
    private fun Node.children() = generateSequence(firstChild) { it.next }
    fun parse(source: String): List<MdBlock> = blocks(parser.parse(source), 0, true)

    private fun blocks(root: Node, depth: Int, allowMdFile: Boolean): List<MdBlock> {
        if (depth >= 24) return listOf(MdBlock.Prose(inline(root)))
        return root.children().mapNotNull { n -> when (n) {
            is Heading -> MdBlock.Prose(inline(n), n.level)
            is Paragraph -> MdBlock.Prose(inline(n))
            is FencedCodeBlock -> {
                val language=n.info.orEmpty().trim().substringBefore(' ')
                if (allowMdFile && language.lowercase() in setOf("md","markdown"))
                    MdBlock.MarkdownFile(blocks(parser.parse(n.literal),depth+1,false))
                else MdBlock.CodeBox(n.literal.removeSuffix("\n"),language)
            }
            is IndentedCodeBlock -> MdBlock.CodeBox(n.literal.removeSuffix("\n"), "")
            is BlockQuote -> MdBlock.Quote(blocks(n, depth+1, allowMdFile))
            is ListBlock -> MdBlock.ListBox((n as? OrderedList)?.markerStartNumber, n.children().map { blocks(it,depth+1,allowMdFile) }.toList())
            is ThematicBreak -> MdBlock.Rule
            is TableBlock -> MdBlock.Table(n.children().flatMap { section -> section.children().map { row -> row.children().map(::inline).toList() } }.toList())
            is HtmlBlock -> MdBlock.Prose(AnnotatedString(n.literal))
            is LinkReferenceDefinition -> null
            else -> MdBlock.Prose(inline(n))
        } }.toList()
    }

    private fun inline(root: Node) = buildAnnotatedString {
        fun walk(n: Node, depth: Int) {
            if (depth > 64) return
            fun descend() = n.children().forEach { walk(it, depth+1) }
            when(n) {
                is Text -> append(n.literal)
                is Code -> withStyle(SpanStyle(fontFamily=FontFamily.Monospace, background=Surface1)) { append(n.literal) }
                is StrongEmphasis -> withStyle(SpanStyle(fontWeight=FontWeight.Bold)) { descend() }
                is Emphasis -> withStyle(SpanStyle(fontStyle=FontStyle.Italic)) { descend() }
                is HardLineBreak, is SoftLineBreak -> append('\n')
                is HtmlInline -> append(n.literal)
                is Link -> withStyle(SpanStyle(color=Blue, textDecoration=TextDecoration.Underline)) { descend() }
                is Image -> { append("[图片："); descend(); append("]") }
                else -> descend()
            }
        }
        walk(root, 0)
    }
}
