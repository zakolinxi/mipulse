package com.mipulse.ai.ui

import android.app.Application
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.mipulse.ai.data.StoredMsg
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33], application=Application::class, qualifiers="w390dp-h800dp")
class ChatLayoutTest {
    @get:Rule val ui=createComposeRule()

    @Test fun readableMarkdownAndSourceWhileGenerationIsStillActive() {
        var live by mutableStateOf("")
        ui.setContent { Box(Modifier.width(320.dp)) { Bubble("assistant",live,phase="正在生成回答…") } }
        ui.onNodeWithText("正在生成回答…").assertIsDisplayed()
        ui.runOnIdle { live="# 第一段\n\n**仍在生成**" }
        ui.waitUntil(10_000) { ui.onAllNodesWithText("第一段").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("仍在生成").assertIsDisplayed()
        ui.onNodeWithText("源码").performClick();ui.onNodeWithText(live).assertIsDisplayed()
        ui.runOnIdle { live+="\n\n第二段" };ui.onNodeWithText(live).assertIsDisplayed()
        ui.onNodeWithText("预览").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("第二段").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun longReplyFollowsTailButDoesNotStealScrollback() {
        val previous=(0 until 14).map { StoredMsg("user","历史消息 $it") }
        var live by mutableStateOf((1..18).joinToString("\n\n") { "正文第 $it 段" })
        ui.setContent { ChatTimeline(Modifier.size(320.dp,300.dp).testTag("timeline"),"s",previous,true,live,"生成中",0) }
        fun displayed(s:String)=runCatching { ui.onNodeWithText(s).assertIsDisplayed() }.isSuccess
        ui.waitUntil(10_000) { displayed("正文第 18 段") }
        ui.onNodeWithTag("timeline").performTouchInput { swipeDown() }
        ui.waitUntil(10_000) { displayed("↓ 回到最新") }
        ui.runOnIdle { live+="\n\n最新一段" };ui.onNodeWithText("↓ 回到最新").assertIsDisplayed()
        ui.onNodeWithText("↓ 回到最新").performClick();ui.waitUntil(10_000) { displayed("最新一段") }
    }

    @Test fun focusedMultilineComposerRemainsCompactAndRetainsDraft() {
        var draft by mutableStateOf("");var sent=""
        ui.setContent { Box(Modifier.width(320.dp)) { InputBar(draft,{draft=it},false,{},true,{sent=draft},{}) } }
        val field=ui.onNode(hasSetTextAction());field.performClick()
        field.performTextInput((1..10).joinToString("\n") { "第 $it 行" }); field.assertIsFocused()
        val bounds=field.getUnclippedBoundsInRoot(); assertTrue(bounds.bottom-bounds.top<=72.dp)
        ui.onNodeWithContentDescription("发送").performClick();ui.runOnIdle { assertTrue(sent.endsWith("第 10 行")) }
    }
}
