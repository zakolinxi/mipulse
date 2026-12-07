package com.mipulse.ai.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
fun TuningScreen(vm: AppViewModel) {
    val p by vm.prefs.collectAsStateWithLifecycle()

    LazyColumn(
        Modifier.fillMaxWidth().background(Bg),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp, 12.dp, 14.dp, 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SectionCard(
                title = "8 Elite 推荐档",
                subtitle = "按芯片画像给出线程/上下文/精度组合：SM8750 默认 6/8 线程，实际表现请以本机跑分为准"
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        Modifier.clip(RoundedCornerShape(10.dp)).background(Accent)
                            .clickable { vm.applySocRecommendation() }
                            .padding(horizontal = 14.dp, vertical = 9.dp)
                    ) {
                        Text("一键套用", color = Color(0xFF2B1300), fontWeight = FontWeight.SemiBold)
                    }
                    Box(
                        Modifier.clip(RoundedCornerShape(10.dp)).background(Surface1)
                            .clickable { vm.reloadModelWithCurrentSettings() }
                            .padding(horizontal = 14.dp, vertical = 9.dp)
                    ) {
                        Text("应用并重载", color = TextPri)
                    }
                }
            }
        }

        item {
            SectionCard("上下文与线程", "改完需要「应用并重载」才生效") {
                TokenChoices("上下文窗口", p.nCtx, com.mipulse.ai.engine.ContextCapacity.presets) { n ->
                    vm.updatePrefs { it.copy(nCtx=n) }
                }
                val state by vm.engine.state.collectAsStateWithLifecycle()
                (state as? com.mipulse.ai.engine.EngineState.Ready)?.let { ready ->
                    Text("生效 ${ready.nCtx} / 上次请求 ${ready.requestedCtx} token · ${ready.limit}",
                        style=MaterialTheme.typography.bodySmall, color=TextSec)
                    if (p.nCtx != ready.requestedCtx) Text("新窗口尚未应用 · 点此重载",
                        Modifier.clickable { vm.reloadModelWithCurrentSettings() }.padding(6.dp), color=Accent)
                }
                SliderRow("decode 线程（单 token）", p.threads, 2..8, 1, " 核") {
                    vm.updatePrefs { s -> s.copy(threads = it) }
                }
                SliderRow("prefill 线程（首字阶段）", p.batchThreads, 2..8, 1, " 核") {
                    vm.updatePrefs { s -> s.copy(batchThreads = it) }
                }
                SwitchRow("KV 缓存 Q8 量化", "显存/内存占用减半，极长上下文更稳；质量损失可忽略", p.kvQ8) {
                    vm.updatePrefs { s -> s.copy(kvQ8 = it, flashAttn = it || s.flashAttn) }
                }
                SwitchRow("Flash Attention", "降低长上下文注意力开销，8 Elite 上收益明显", p.flashAttn) {
                    vm.updatePrefs { s -> s.copy(flashAttn = it, kvQ8 = it && s.kvQ8) }
                }
                SwitchRow("mmap 加载", "避免一次性拷贝权重，冷启动更快", p.mmap) {
                    vm.updatePrefs { s -> s.copy(mmap = it) }
                }
            }
        }

        item {
            SectionCard("输出 token 调度", "决定「回答能写多长」——省 token 的主战场") {
                SwitchRow(
                    "固定预算模式",
                    if (p.fixedBudget) "当前：永远给 ${p.outputCap} 上限" else "当前：按意图自动给预算",
                    p.fixedBudget
                ) { v -> vm.updatePrefs { s -> s.copy(fixedBudget = v) } }
                TokenChoices("单次输出上限", p.outputCap, listOf(64,128,256,512,1024,2048,4096,8192)) { cap ->
                    vm.updatePrefs { it.copy(outputCap=cap) }
                }
                SliderRow("温度 ×100", (p.temperature * 100).toInt(), 10..120, 5) {
                    vm.updatePrefs { s -> s.copy(temperature = it / 100f) }
                }
                SwitchRow("允许模型思考", "默认关闭；支持切换的模型从下一条消息生效。只显示最终回答，JSON 模式始终请求关闭思考。", p.thinkingEnabled) {
                    vm.updatePrefs { s -> s.copy(thinkingEnabled = it) }
                }
                SwitchRow("JSON 约束输出", "挂 GBNF 语法，模型无法输出多余解释，输出长度直接下降", p.jsonMode) {
                    vm.updatePrefs { s -> s.copy(jsonMode = it) }
                }
            }
        }

        item {
            SectionCard("投机解码（实验）", "n-gram 草稿 + 单次批量校验；温度 ≤0.45 才启用，适合代码/固定格式复述") {
                SwitchRow("开启查找式投机", "命中率取决于文本重复度；不生效时会自动退回常规解码", p.lookupDecoding) {
                    vm.updatePrefs { s -> s.copy(lookupDecoding = it) }
                }
                SliderRow("草稿长度", p.lookupMaxN, 2..16, 1) {
                    vm.updatePrefs { s -> s.copy(lookupMaxN = it) }
                }
            }
        }

        item {
            SectionCard("温控与体验", "按 Android 系统热状态降载") {
                SwitchRow("温度保护", "系统热状态严重时将输出预算压到 60%，不改变停止串", p.thermalGuard) {
                    vm.updatePrefs { s -> s.copy(thermalGuard = it) }
                }
                SwitchRow("生成时保持亮屏", "", p.keepScreenOn) {
                    vm.updatePrefs { s -> s.copy(keepScreenOn = it) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatPill("系统热状态", com.mipulse.ai.engine.SocProfiler.thermalLabel(vm.thermal.collectAsStateWithLifecycle().value), Blue)
                    StatPill("核簇", vm.soc.clusters.joinToString("/") { "${it.cores.size}×${it.label}" }, Mint)
                }
            }
        }

        item {
            SectionCard("系统提示词", "常驻前缀，命中 KV 缓存后不再重算") {
                OutlinedTextField(
                    value = p.systemPrompt,
                    onValueChange = { v -> vm.updatePrefs { s -> s.copy(systemPrompt = v) } },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 6,
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Accent,
                        unfocusedBorderColor = Line,
                        focusedContainerColor = Surface1,
                        unfocusedContainerColor = Surface1,
                        focusedTextColor = TextPri,
                        unfocusedTextColor = TextPri
                    )
                )
                Text(
                    "修改系统提示会打断前缀缓存，下一轮会重新预填充一次。",
                    style = MaterialTheme.typography.bodySmall, color = TextSec
                )
            }
        }
    }
}

@Composable
private fun TokenChoices(label: String, value: Int, options: List<Int>, onPick: (Int)->Unit) {
    Text("$label：$value token",style=MaterialTheme.typography.bodyMedium,color=TextPri)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        (options + value).distinct().sorted().forEach { n ->
            val selected=n==value
            Box(Modifier.clip(RoundedCornerShape(8.dp)).background(if(selected) Accent else Surface1)
                .clickable { onPick(n) }.padding(horizontal=12.dp,vertical=8.dp)) {
                Text(if(n>=1024 && n%1024==0) "${n/1024}K" else "$n", color=if(selected) Color.Black else TextPri)
            }
        }
    }
}
