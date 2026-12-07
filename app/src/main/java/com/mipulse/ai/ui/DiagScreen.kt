package com.mipulse.ai.ui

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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mipulse.ai.engine.EngineState
import com.mipulse.ai.ui.theme.Accent
import com.mipulse.ai.ui.theme.Bg
import com.mipulse.ai.ui.theme.Blue
import com.mipulse.ai.ui.theme.Mint
import com.mipulse.ai.ui.theme.Surface1
import com.mipulse.ai.ui.theme.Surface2
import com.mipulse.ai.ui.theme.TextPri
import com.mipulse.ai.ui.theme.TextSec

@Composable
fun DiagScreen(vm: AppViewModel) {
    val bench by vm.bench.collectAsStateWithLifecycle()
    val stats by vm.engine.lastStats.collectAsStateWithLifecycle()
    val engineState by vm.engine.state.collectAsStateWithLifecycle()
    val thermal by vm.thermal.collectAsStateWithLifecycle()
    val soc = vm.soc

    LazyColumn(
        Modifier.fillMaxWidth().background(Bg),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp, 12.dp, 14.dp, 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SectionCard("设备画像", soc.summary()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    soc.clusters.forEach { c ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("${c.label} × ${c.cores.size}（cpu${c.cores.joinToString(",")}）",
                                style = MaterialTheme.typography.bodySmall, color = TextPri)
                            Text("%.2f GHz".format(c.maxKhz / 1_000_000.0),
                                style = MaterialTheme.typography.bodySmall, color = TextSec)
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatPill("热状态", com.mipulse.ai.engine.SocProfiler.thermalLabel(thermal), if (thermal >= 3) Accent else Mint)
                    StatPill("线程", "${soc.decodeThreads}/${soc.batchThreads}", Blue)
                    StatPill("16K页", if (soc.pageSize16k) "是" else "否", TextSec)
                }
            }
        }

        item {
            SectionCard("推理后端", "llama.cpp 静态链接进 libmipulse.so（arm64-v8a，i8mm+dotprod 已启用）") {
                Text(vm.engine.backendInfo, style = MaterialTheme.typography.bodySmall, color = TextSec)
                Text(
                    when (val s = engineState) {
                        is EngineState.Ready -> "已加载：${s.desc}｜可用 ${s.nCtx} / 请求 ${s.requestedCtx} tok｜训练上限 ${s.trainCtx}｜${s.limit}｜线程 ${s.threads}"
                        is EngineState.Error -> "错误：${s.msg}"
                        is EngineState.Loading -> s.msg
                        else -> "空闲"
                    },
                    style = MaterialTheme.typography.bodySmall, color = TextPri
                )
            }
        }

        item {
            SectionCard("跑分", "prefill 512 token + decode 最多 64 token，用来验证调参是否真的有效") {
                Box(
                    Modifier.clip(RoundedCornerShape(10.dp)).background(Accent)
                        .clickable { vm.runBench() }
                        .padding(horizontal = 14.dp, vertical = 9.dp)
                ) {
                    Text("开始跑分", color = Color(0xFF2B1300), fontWeight = FontWeight.SemiBold)
                }
                bench?.let { b ->
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatPill("prefill", "%.1f tok/s".format(b.prefillTps), Blue)
                        StatPill("decode", "%.1f tok/s".format(b.decodeTps), Mint)
                        StatPill("TTFT", b.ttftLabel, Accent)
                    }
                }
                stats?.let { s ->
                    Text(
                        "上一轮：prompt ${s.promptTokens}（命中 ${s.cachedTokens}）· 输出 ${s.genTokens} tok · 解码 ${"%.1f".format(s.decodeTps)} tok/s",
                        style = MaterialTheme.typography.bodySmall, color = TextSec
                    )
                }
            }
        }

        item {
            SectionCard("本轮策略回执", "复制这段可以直接说明「为什么快/为什么慢」") {
                Text(vm.planReport(), style = MaterialTheme.typography.bodySmall, color = TextPri)
            }
        }

        item {
            SectionCard("设计说明", "") {
                Text(
                    "· 上下文：前缀缓存复用 → 尾部窗口 → 结构化摘要 → 相关历史锚点回填，四级按预算自动降级\n" +
                            "· 输出：意图识别给动态预算 + GBNF 约束 + 停止串收束，短答不再白烧 512 token\n" +
                            "· 调用：GPU/NPU offload 未编入（Android 驱动 ABI 风险），当前CPU 多线程推理；" +
                            "系统热状态严重时缩减预算",
                    style = MaterialTheme.typography.bodySmall, color = TextSec
                )
            }
        }
    }
}
