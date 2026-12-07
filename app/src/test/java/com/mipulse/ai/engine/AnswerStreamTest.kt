package com.mipulse.ai.engine

import org.junit.Assert.*
import org.junit.Test

class AnswerStreamTest {
    private fun pieces(stream: AnswerStream, chunks: List<String>): String {
        val visible = buildString { for (chunk in chunks) append(stream.accept(chunk)) }
        stream.finish()
        return visible
    }

    @Test fun noPrivateByteAtAnyChunkBoundary() {
        val raw = "<think>我在想😺……</think>答案是四。"
        for (i in 0..raw.length) for (j in i..raw.length) {
            val s = AnswerStream(); var visible = ""
            for (chunk in listOf(raw.take(i), raw.substring(i,j), raw.drop(j))) {
                visible += s.accept(chunk)
                assertTrue("unexpected stream at $i/$j: $visible", "答案是四。".startsWith(visible))
            }
            s.finish(); assertEquals("答案是四。", visible)
        }
    }
    @Test fun cancellationOrBudgetDoesNotFlushPartialTagOrUnclosedThought() {
        for(end in listOf("<t", "<thin", "<think>", "<think>秘密", "<think>秘密</thi")) {
            assertEquals("开头",pieces(AnswerStream(),listOf("开头",end)))
        }
    }
    @Test fun templateCanPrefillOpenerAndModelCanEchoIt() {
        for (raw in listOf("隐含思考</think>结论", "\n<think>隐含思考</think>结论"))
            assertEquals("结论",pieces(AnswerStream(startsInThought=true),raw.map(Char::toString)))
        assertTrue(AnswerStream.startsInThought("<｜Assistant｜><think>\n"))
        assertFalse(AnswerStream.startsInThought("assistant\n<think>\n\n</think>\n\n"))
    }
    @Test fun multipleBlocksOrStrayCloserDoNotHideFinalAnswer() {
        val raw="</think>一<think>a<think>b</think>c</think>二<THINK></THINK>三"
        assertEquals("一二三",pieces(AnswerStream(),raw.map(Char::toString)))
    }
    @Test fun doesNotEatMathCodeOrJsonLiterals() {
        val markdown="a < b，`<think>` 和\n```xml\n<think>example</think>\n```\n完成"
        assertEquals(markdown,pieces(AnswerStream(),markdown.map(Char::toString)))
        val json="""{"marker":"<think>","quoted":"\"</think>","slash":"\\"}"""
        assertEquals(json,pieces(AnswerStream(json=true),json.map(Char::toString)))
    }
    @Test fun legacyAssistantHistoryDoesNotReinjectReasoning() {
        assertEquals("答案",AnswerStream.cleanLegacy("<think>旧内容</think>答案"))
        assertEquals("答案",AnswerStream.cleanLegacy("由模板预填了开始标签</think>答案"))
        assertEquals("",AnswerStream.cleanLegacy("<think>未结束"))
        assertEquals("`</think>`",AnswerStream.cleanLegacy("`</think>`"))
    }
}
