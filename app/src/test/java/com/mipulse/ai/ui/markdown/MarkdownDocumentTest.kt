package com.mipulse.ai.ui.markdown

import org.junit.Assert.*
import org.junit.Test

class MarkdownDocumentTest {
    @Test fun headingsEmphasisQuoteAndOrderedList() {
        val b=MarkdownDocument.parse("# 标题\n\n**重点**和`代码`\n\n> 引用\n\n3. 第三\n4. 第四")
        assertEquals(1,(b[0] as MdBlock.Prose).heading);val p=(b[1] as MdBlock.Prose).text
        assertEquals("重点和代码",p.text);assertEquals(2,p.spanStyles.size)
        assertTrue(b[2] is MdBlock.Quote); assertEquals(3,(b[3] as MdBlock.ListBox).start)
    }
    @Test fun partialFenceRendersBeforeClosingBackticks() {
        val b=MarkdownDocument.parse("```kotlin\nval a = 1").single() as MdBlock.CodeBox
        assertEquals("kotlin",b.language); assertEquals("val a = 1",b.code)
    }
    @Test fun markdownFileFencePreviewsContentsNotSource() {
        val b=MarkdownDocument.parse("```md\n# 未完成的文档\n\n正文").single() as MdBlock.MarkdownFile
        assertEquals(1,(b.body.first() as MdBlock.Prose).heading)
    }
    @Test fun tablesImagesAndRawHtmlAreOffline() {
        val b=MarkdownDocument.parse("| A | B |\n|---|---|\n| a | b |\n\n![示意](https://example.invalid/image.png)\n\n<script>test()</script>")
        assertEquals(listOf("a","b"),(b.first() as MdBlock.Table).rows[1].map { it.text })
        assertEquals("[图片：示意]",(b[1] as MdBlock.Prose).text.text)
        assertTrue((b.last() as MdBlock.Prose).text.text.contains("<script>"))
    }
}
