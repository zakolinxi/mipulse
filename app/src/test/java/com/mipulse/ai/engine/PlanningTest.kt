package com.mipulse.ai.engine

import org.junit.Assert.*
import org.junit.Test

class PlanningTest {
    private val counter=TokenCounter(String::length)
    // Deliberately expensive template overhead. A sum of raw message lengths is not enough.
    private fun rendered(msgs: List<ChatMsg>) = 9 + msgs.sumOf { 7 + it.content.length }
    private fun profile(mb:Int)=SocProfile("SM8750","sun",true,emptyList(),8,mb,"",false)

    @Test fun rejectsOversizedCurrentTurn() {
        assertThrows(IllegalArgumentException::class.java) {
            ContextEngine(counter,2048,::rendered).plan("s".repeat(20),emptyList(),"x".repeat(2400),320)
        }
    }
    @Test fun exactRenderedBudgetAndRoles() {
        val history=(0..80).flatMap { listOf(ChatMsg("user","topic $it: 请记录这个问题和对应日期。"),ChatMsg("assistant","reply $it".repeat(4))) }
        for (ctx in listOf(96,256,1024,8192)) for (cap in listOf(1,16,32)) {
            val p=ContextEngine(counter,ctx,::rendered).plan("system",history,"topic 27",cap)
            assertEquals(rendered(p.messages),p.promptTokens)
            assertTrue(p.promptTokens+cap+2<=ctx)
            assertEquals("system",p.messages.first().content)
            assertEquals(1,p.messages.count { it.role=="system" })
            assertTrue(p.messages.last().content.endsWith("topic 27"))
            assertEquals("user",p.messages.last().role)
            assertTrue(p.messages.zipWithNext().none { it.first.role==it.second.role })
        }
    }
    @Test fun smallInputRetainsCompleteHistory() {
        val history=listOf(ChatMsg("user","one"),ChatMsg("assistant","two"))
        val p=ContextEngine(counter,256,::rendered).plan("system",history,"three",32)
        assertEquals(history,p.messages.subList(1,3)); assertEquals(0,p.droppedTurns)
    }
    @Test fun schedulerCanSpendOnlyRealRemainingTokens() {
        val scheduler=TokenScheduler(counter)
        assertEquals(1,scheduler.plan("hello",false,BudgetMode.FIXED,512,3,.7f).maxTokens)
        assertThrows(IllegalArgumentException::class.java) { scheduler.plan("hello",false,BudgetMode.AUTO,512,2,.7f) }
    }
    @Test fun jsonDoesNotUseConversationStopStrings() {
        val p=TokenScheduler(counter).plan("JSON",true,BudgetMode.AUTO,512,1024,.7f)
        assertNotNull(p.grammar); assertTrue(p.stopStrings.isEmpty())
    }
    @Test fun memoryPresetsAreMonotonic() {
        val ctx=listOf(4096,8192,12288,16384,24576).map { profile(it).recommendedCtx() }
        assertEquals(ctx.sorted(),ctx); assertTrue(ctx.first()<ctx.last())
    }
}
