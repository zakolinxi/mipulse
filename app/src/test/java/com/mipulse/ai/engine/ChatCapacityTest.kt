package com.mipulse.ai.engine

import org.junit.Assert.*
import org.junit.Test

class ChatCapacityTest {
    private val gib = 1024L*1024*1024
    @Test fun mmapWeightsNotChargedTwice() {
        val resident = ContextCapacity.plan(32768,65536,8*gib,4*gib,4*gib,gib/2,65536)
        val lazy = ContextCapacity.plan(32768,65536,8*gib,8*gib,4*gib,gib/2,65536)
        assertEquals(32768,resident.candidate); assertEquals(resident,lazy)
    }
    @Test fun memoryAndArchitectureStillLimitManual64k() {
        val model = ContextCapacity.plan(65536,4096,10*gib,8*gib,2*gib,0,65536)
        assertEquals(4096,model.candidate);assertEquals("模型训练窗口",model.reason)
        val low = ContextCapacity.plan(65536,131072,8*gib,3*gib/4,2*gib,0,65536)
        assertEquals(8192,low.candidate);assertEquals("当前可用内存",low.reason)
    }
    @Test fun firstVisibleTextComesBeforeGenerationFinishes() {
        var time=1000L; val frames=mutableListOf<String>()
        val live=LiveAnswer({time}) { frames.add(it) }; val filter=AnswerStream()
        for(s in listOf("<thi","nk>隐藏</think>")) live.append(filter.accept(s))
        assertTrue(frames.isEmpty());live.append(filter.accept("第一"));assertEquals(listOf("第一"),frames)
        live.append("段");time+=33_000_000;live.append("。")
        assertEquals("第一段。",frames.last());live.append("完");assertEquals("第一段。完",live.finish());assertEquals("第一段。完",frames.last())
    }
    @Test fun longPromptAndOutputShareTheRealWindow() {
        val count=TokenCounter { it.length }; val render: (List<ChatMsg>)->Int = { msgs -> msgs.sumOf { 7+it.content.length } }
        val hist=(0..16).flatMap { listOf(ChatMsg("user","x".repeat(512)),ChatMsg("assistant","y".repeat(256))) }
        val large=ContextEngine(count,32768,render).plan("sys",hist,"z".repeat(12000),4096)
        assertEquals(hist.size+2,large.messages.size);assertTrue(large.promptTokens+4096+2<=32768)
        assertThrows(IllegalArgumentException::class.java) { ContextEngine(count,8192,render).plan("sys",hist,"z".repeat(12000),4096) }
    }
}
