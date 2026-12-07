package com.mipulse.ai.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import com.mipulse.ai.ui.markdown.MarkdownPreview
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mipulse.ai.data.StoredMsg
import com.mipulse.ai.engine.EngineState
import com.mipulse.ai.ui.theme.Accent
import com.mipulse.ai.ui.theme.Bg
import com.mipulse.ai.ui.theme.Blue
import com.mipulse.ai.ui.theme.Line
import com.mipulse.ai.ui.theme.Mint
import com.mipulse.ai.ui.theme.Surface1
import com.mipulse.ai.ui.theme.Surface2
import com.mipulse.ai.ui.theme.TextPri
import com.mipulse.ai.ui.theme.TextSec

@Composable
fun ChatScreen(vm: AppViewModel, imeVisible: Boolean, onOpenModels: () -> Unit) {
    val sessions by vm.sessions.collectAsStateWithLifecycle()
    val currentId by vm.currentId.collectAsStateWithLifecycle()
    val streaming by vm.streaming.collectAsStateWithLifecycle()
    val generating by vm.generating.collectAsStateWithLifecycle()
    val planInfo by vm.planInfo.collectAsStateWithLifecycle()
    val engineState by vm.engine.state.collectAsStateWithLifecycle()
    val stats by vm.engine.lastStats.collectAsStateWithLifecycle()
    val phase by vm.generationStage.collectAsStateWithLifecycle()

    val session = sessions.firstOrNull { it.id == currentId } ?: sessions.firstOrNull()
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    var input by rememberSaveable(currentId) { mutableStateOf("") }
    var focused by remember { mutableStateOf(false) }
    var details by rememberSaveable { mutableStateOf(false) }
    val msgs = session?.msgs.orEmpty()
    var jumpRequest by remember(currentId) { mutableIntStateOf(0) }

    Column(Modifier.fillMaxSize().background(Bg)) {

        HeaderBar(
            title = session?.title ?: "澎湃智聊",
            subtitle = when (val s = engineState) {
                is EngineState.Ready -> "${s.desc.take(28)} · ctx ${s.nCtx}"
                is EngineState.Loading -> s.msg
                is EngineState.Error -> "引擎异常：" + s.msg.take(30)
                else -> "未加载模型"
            },
            ready = engineState is EngineState.Ready,
            showDetailsAction = !imeVisible && !focused && (planInfo != null || stats != null),
            details = details, onDetails = { details = !details },
            onNew = { vm.newSession() },
            sessions = sessions.map { it.id to it.title },
            currentId = currentId,
            onPick = { vm.switchTo(it) }
        )

        if (engineState !is EngineState.Ready && msgs.isEmpty()) Box(Modifier.weight(1f)) { EmptyState(onOpenModels) }
        else ChatTimeline(Modifier.weight(1f),currentId,msgs,generating,streaming,phase,jumpRequest)

        if (details && !imeVisible && !focused && planInfo != null) {
            PlanStrip(
                intent = planInfo!!.intent,
                strategies = planInfo!!.strategies,
                promptTokens = planInfo!!.promptTokens,
                ctxBudget = planInfo!!.ctxBudget,
                outBudget = planInfo!!.outputBudget,
                thermal = planInfo!!.thermalTrimmed
            )
        }

        if(details && !imeVisible && !focused) stats?.let {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                StatPill("首字", it.ttftLabel, Blue)
                StatPill("速度", "%.1f tok/s".format(it.decodeTps), Mint)
                StatPill("缓存命中", "%.0f%%".format(it.cacheHitRate * 100), Accent)
                StatPill("输出", "${it.genTokens} tok", TextSec)
            }
        }

        InputBar(
            value = input,
            onChange = { input = it },
            generating = generating,
            onFocus = { focused=it },
            enabled = engineState is EngineState.Ready,
            onSend = {
                val t = input
                focus.clearFocus(); keyboard?.hide(); jumpRequest++
                vm.send(t) { if(input==t) input="" }
            },
            onStop = { vm.stop() }
        )
    }
}

@Composable
internal fun ChatTimeline(modifier: Modifier, currentId: String?, msgs: List<StoredMsg>, generating: Boolean,
                          streaming: String, phase: String, jumpRequest: Int) {
    val listState = androidx.compose.runtime.key(currentId) { rememberLazyListState() }
    var follow by remember(currentId) { mutableStateOf(true) }
    var tailHeight by remember(currentId) { mutableIntStateOf(0) }
    var viewport by remember { mutableIntStateOf(0) }
    LaunchedEffect(jumpRequest) { follow=true }
    val sentinel = msgs.size + if (generating) 1 else 0
    val scrollIntent = remember(currentId) { object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (source == NestedScrollSource.UserInput && available.y > 0 && listState.canScrollBackward) follow = false
            return Offset.Zero
        }
    } }
    LaunchedEffect(listState, currentId) {
        snapshotFlow { listState.canScrollForward to listState.isScrollInProgress }.collect { (more, moving) ->
            if (!more && !moving) follow = true
        }
    }
    // Anchor the END sentinel, not the beginning of a tall streaming bubble.
    // Only re-anchor when layout changes; never restart an animation on each token.
    LaunchedEffect(follow, currentId, sentinel, tailHeight, viewport) {
        if (follow && (msgs.isNotEmpty() || generating)) listState.scrollToItem(sentinel)
    }

    Box(modifier.fillMaxWidth().onSizeChanged { viewport=it.height }) {
        LazyColumn(
            state=listState, modifier=Modifier.fillMaxSize().nestedScroll(scrollIntent),
            contentPadding=androidx.compose.foundation.layout.PaddingValues(12.dp,6.dp),
            verticalArrangement=Arrangement.spacedBy(8.dp)
        ) {
            itemsIndexed(msgs, key={ i,m -> "$currentId:$i:${m.role}" }) { i,m ->
                Bubble(m.role,m.content,modifier=if (!generating && i==msgs.lastIndex) Modifier.onSizeChanged { tailHeight=it.height } else Modifier)
            }
            if (generating) item(key="$currentId:${msgs.size}:assistant") {
                Bubble("assistant",streaming,phase=phase,modifier=Modifier.onSizeChanged { tailHeight=it.height })
            }
            item(key="tail:$currentId") { Spacer(Modifier.height(1.dp)) }
        }
        if (!follow) Text("↓ 回到最新", Modifier.align(Alignment.BottomEnd).padding(8.dp)
            .clip(RoundedCornerShape(16.dp)).background(Surface1).clickable { follow=true }.padding(8.dp), color=Blue)
    }
}

@Composable
private fun HeaderBar(
    title: String,
    subtitle: String,
    ready: Boolean,
    showDetailsAction: Boolean, details: Boolean, onDetails: () -> Unit,
    onNew: () -> Unit,
    sessions: List<Pair<String, String>>,
    currentId: String?,
    onPick: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(Surface1).padding(horizontal = 14.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).clickable { expanded = !expanded }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(7.dp).clip(CircleShape)
                            .background(if (ready) Mint else Accent)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines=1, overflow=TextOverflow.Ellipsis, color = TextPri)
                }
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = TextSec, maxLines = 1)
            }
            if (showDetailsAction) Text(if(details) "收起状态" else "状态", Modifier.clickable(onClick=onDetails).padding(6.dp),color=Blue)
            IconButton(onClick = onNew) {
                Icon(Icons.Filled.Add, contentDescription = "新对话", tint = Accent)
            }
        }
        if (expanded) {
            Column(Modifier.fillMaxWidth().heightIn(max=160.dp).verticalScroll(rememberScrollState()).padding(top=8.dp)) {
                sessions.forEach { (id, t) ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (id == currentId) Surface2 else Color.Transparent)
                            .clickable { onPick(id); expanded = false }
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(t, style = MaterialTheme.typography.bodyMedium, color = TextPri, modifier = Modifier.weight(1f))
                        if (id == currentId) Text("当前", style = MaterialTheme.typography.labelSmall, color = Accent)
                    }
                }
            }
        }
    }
}

@Composable
internal fun Bubble(role: String, text: String, phase: String? = null, modifier: Modifier = Modifier) {
    val user=role=="user"
    var source by rememberSaveable { mutableStateOf(false) }
    Row(modifier.fillMaxWidth(),horizontalArrangement=if(user) Arrangement.End else Arrangement.Start) {
        Column(Modifier.fillMaxWidth(if(user) .86f else 1f).clip(RoundedCornerShape(14.dp))
            .background(if(user) Accent.copy(alpha=.16f) else Surface2).padding(10.dp)) {
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                Text(if(user) "我" else "助手",style=MaterialTheme.typography.labelSmall,color=if(user) Accent else Blue)
                if (!user && text.isNotEmpty()) Text(if(source) "预览" else "源码",
                    Modifier.clickable { source=!source }.padding(horizontal=4.dp),style=MaterialTheme.typography.labelSmall,color=TextSec)
            }
            Spacer(Modifier.height(3.dp))
            if(text.isBlank() && phase!=null) Text(phase,color=TextSec,style=MaterialTheme.typography.bodySmall)
            else SelectionContainer {
                if (user || source) Text(text,style=MaterialTheme.typography.bodyLarge,color=TextPri,
                    fontFamily=if(source) FontFamily.Monospace else null)
                else MarkdownPreview(text)
            }
        }
    }
}

@Composable
private fun PlanStrip(
    intent: String,
    strategies: List<String>,
    promptTokens: Int,
    ctxBudget: Int,
    outBudget: Int,
    thermal: Boolean
) {
    Column(Modifier.fillMaxWidth().background(Surface1).padding(horizontal = 14.dp, vertical = 8.dp)) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            StatPill("意图", intent, Blue)
            strategies.forEach { StatPill("策略", it, Mint) }
            StatPill("输出预算", "$outBudget", Accent)
            if (thermal) StatPill("温控", "已降载", Color(0xFFFFB86B))
        }
        Spacer(Modifier.height(6.dp))
        MeterBar(
            ratio = if (ctxBudget > 0) promptTokens.toFloat() / ctxBudget else 0f,
            tone = if (promptTokens > ctxBudget * 0.85f) Accent else Mint,
            label = "上下文 $promptTokens / $ctxBudget tok"
        )
    }
}

@Composable
internal fun InputBar(
    value: String, onChange: (String) -> Unit, generating: Boolean, onFocus: (Boolean)->Unit,
    enabled: Boolean, onSend: () -> Unit, onStop: () -> Unit
) {
    val canSend=enabled && !generating && value.isNotBlank()
    Row(Modifier.fillMaxWidth().background(Surface1).padding(horizontal=8.dp,vertical=4.dp),
        verticalAlignment=Alignment.CenterVertically) {
        BasicTextField(value=value, onValueChange=onChange, modifier=Modifier.weight(1f).onFocusChanged { onFocus(it.isFocused) },
            maxLines=2, textStyle=MaterialTheme.typography.bodyLarge.copy(color=TextPri), cursorBrush=SolidColor(Accent),
            keyboardOptions=KeyboardOptions(imeAction=ImeAction.Send), keyboardActions=KeyboardActions(onSend={ if(canSend) onSend() }),
            decorationBox={ inner -> Box(Modifier.fillMaxWidth().heightIn(min=40.dp).clip(RoundedCornerShape(12.dp))
                .background(Surface2).padding(horizontal=10.dp,vertical=5.dp),contentAlignment=Alignment.CenterStart) {
                if (value.isEmpty()) Text(if(enabled) "输入消息…" else "先加载模型",color=TextSec)
                inner()
            } })
        IconButton(onClick={ if(generating) onStop() else onSend() },enabled=generating||canSend) {
            Icon(if(generating) Icons.Filled.Stop else Icons.Filled.ArrowUpward,
                contentDescription=if(generating) "停止" else "发送", tint=if(generating||canSend) Accent else TextSec)
        }
    }
}

@Composable
private fun EmptyState(onOpenModels: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(Icons.Outlined.AutoAwesome, contentDescription = null, tint = Accent, modifier = Modifier.size(48.dp))
        Spacer(Modifier.height(14.dp))
        Text("本地推理，不上传任何内容", style = MaterialTheme.typography.titleMedium, color = TextPri)
        Spacer(Modifier.height(6.dp))
        Text(
            "先到「模型」页下载一个 GGUF（推荐 Qwen2.5 3B Q4_K_M），\n再回「调优」页一键套用 8 Elite 推荐档。",
            style = MaterialTheme.typography.bodyMedium,
            color = TextSec
        )
        Spacer(Modifier.height(18.dp))
        Row(
            Modifier.clip(RoundedCornerShape(12.dp)).background(Accent).clickable { onOpenModels() }
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            Text("去下载模型", color = Color(0xFF2B1300), fontWeight = FontWeight.SemiBold)
        }
    }
}
