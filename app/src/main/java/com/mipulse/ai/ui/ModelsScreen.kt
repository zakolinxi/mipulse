package com.mipulse.ai.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mipulse.ai.data.ModelSpec
import com.mipulse.ai.engine.EngineState
import com.mipulse.ai.ui.theme.Accent
import com.mipulse.ai.ui.theme.Bg
import com.mipulse.ai.ui.theme.Blue
import com.mipulse.ai.ui.theme.Danger
import com.mipulse.ai.ui.theme.Line
import com.mipulse.ai.ui.theme.Mint
import com.mipulse.ai.ui.theme.Surface1
import com.mipulse.ai.ui.theme.Surface2
import com.mipulse.ai.ui.theme.TextPri
import com.mipulse.ai.ui.theme.TextSec
import java.io.File

@Composable
fun ModelsScreen(vm: AppViewModel) {
    val local by vm.localModels.collectAsStateWithLifecycle()
    val downloads by vm.downloads.collectAsStateWithLifecycle()
    val engineState by vm.engine.state.collectAsStateWithLifecycle()
    val prefs by vm.prefs.collectAsStateWithLifecycle()
    val importState by vm.importProgress.collectAsStateWithLifecycle()

    val pickFiles = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> vm.importFiles(uris) }

    val pickFolder = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri -> uri?.let { vm.importFolder(it) } }

    LazyColumn(
        Modifier.fillMaxWidth().background(Bg),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp, 12.dp, 14.dp, 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SectionCard(
                title = "本机内存画像",
                subtitle = "可用物理内存 ${vm.soc.ramMb / 1024} GB · 建议模型总量不超过 ${(vm.soc.ramMb * 0.5f / 1024).toInt()} GB"
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatPill("芯片", vm.soc.socModel.take(18), Blue)
                    StatPill("推理线程", "${vm.soc.decodeThreads}/${vm.soc.batchThreads}", Mint)
                    StatPill("推荐上下文", "${vm.soc.recommendedCtx()}", Accent)
                }
                Text(
                    "GGUF 直接走 ModelScope 直链，支持断点续传；下载完成后自动出现在下方「已下载」。",
                    style = MaterialTheme.typography.bodySmall, color = TextSec
                )
            }
        }

        item {
            SectionCard(
                title = "从本机导入",
                subtitle = "选中已在手机里的 .gguf 即可；分片模型请在文件选择器里一次多选全部分片"
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton("选择 GGUF 文件", Accent, Color(0xFF2B1300)) {
                        pickFiles.launch(arrayOf("*/*"))
                    }
                    ActionButton("选择文件夹", Surface1, TextPri) {
                        pickFolder.launch(null)
                    }
                }
                importState?.let { st ->
                    Column {
                        Text(
                            "导入 ${st.index}/${st.count}：${st.name}",
                            style = MaterialTheme.typography.bodySmall, color = TextPri, maxLines = 1
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (st.totalMb > 0) "${st.copiedMb} / ${st.totalMb} MB" else "${st.copiedMb} MB",
                            style = MaterialTheme.typography.bodySmall, color = TextSec
                        )
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = {
                                if (st.totalMb > 0) (st.copiedMb.toFloat() / st.totalMb).coerceIn(0f, 1f) else 0f
                            },
                            modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                            color = Mint,
                            trackColor = Line
                        )
                    }
                }
                Text(
                    "文件会被复制进应用私有目录（llama.cpp 需要真实路径才能 mmap），导入后可断网使用。",
                    style = MaterialTheme.typography.bodySmall, color = TextSec
                )
            }
        }

        item {
            Text("模型市场", style = MaterialTheme.typography.titleMedium, color = TextPri,
                modifier = Modifier.padding(top = 4.dp))
        }

        items(vm.catalog) { spec ->
            ModelCard(
                spec = spec,
                download = downloads[spec.id],
                installedPath = local.firstOrNull { it.ready && it.name == spec.file }?.path,
                activePath = engineState.let {
                    if (it is EngineState.Ready) prefs.modelPath else ""
                },
                ramMb = vm.soc.ramMb,
                onDownload = { vm.downloadModel(spec) },
                onLoad = { p -> vm.loadModel(p) },
                onDelete = { vm.deleteLocal(it) }
            )
        }

        if (local.isNotEmpty()) {
            item {
                Text("已下载", style = MaterialTheme.typography.titleMedium, color = TextPri,
                    modifier = Modifier.padding(top = 8.dp))
            }
            items(local) { m ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Surface2)
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(m.name, style = MaterialTheme.typography.bodyMedium, color = TextPri, maxLines = 1)
                        Text(
                            "${m.sizeMb} MB" + if (!m.ready) "｜文件不完整" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (m.ready) TextSec else Danger
                        )
                    }
                    if (m.ready) {
                        Icon(
                            Icons.Filled.PlayArrow, contentDescription = "加载", tint = Mint,
                            modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable { vm.loadModel(m.path) }.padding(6.dp)
                        )
                    }
                    Icon(
                        Icons.Filled.DeleteOutline, contentDescription = "删除", tint = TextSec,
                        modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable { vm.deleteLocal(m.path) }.padding(6.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ModelCard(
    spec: ModelSpec,
    download: DownloadState?,
    installedPath: String?,
    activePath: String,
    ramMb: Int,
    onDownload: () -> Unit,
    onLoad: (String) -> Unit,
    onDelete: (String) -> Unit
) {
    val tooHeavy = ramMb in 1..spec.minRamMb
    SectionCard(
        title = spec.name,
        subtitle = "${spec.params} · 约 ${spec.approxMb / 1024.0f} GB · ${spec.note}"
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            StatPill("建议内存", "≥${spec.minRamMb / 1024}GB", if (tooHeavy) Danger else Mint)
            if (spec.otherShards.isNotEmpty()) StatPill("分片", "${spec.allFiles.size}", Blue)
            if (installedPath != null && installedPath == activePath) StatPill("状态", "使用中", Accent)
        }

        when {
            installedPath != null -> {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton("加载到引擎", Mint, Color(0xFF00261C)) {
                        installedPath?.let(onLoad)
                    }
                    ActionButton("删除", Surface1, TextSec) {
                        installedPath?.let(onDelete)
                    }
                }
            }

            download != null && !download.done && download.error == null -> {
                val ratio = if (download.totalMb > 0) download.receivedMb.toFloat() / download.totalMb else 0f
                Column {
                    Text(
                        "下载中 ${download.receivedMb} / ${download.totalMb} MB",
                        style = MaterialTheme.typography.bodySmall, color = TextSec
                    )
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { ratio.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                        color = Accent,
                        trackColor = Line
                    )
                }
            }

            download?.error != null -> {
                Column {
                    Text(download.error!!, style = MaterialTheme.typography.bodySmall, color = Danger)
                    Spacer(Modifier.height(6.dp))
                    ActionButton("重试（续传）", Accent, Color(0xFF2B1300)) { onDownload() }
                }
            }

            else -> {
                ActionButton(
                    label = if (tooHeavy) "仍要下载" else "下载",
                    bg = if (tooHeavy) Surface1 else Accent,
                    fg = if (tooHeavy) TextSec else Color(0xFF2B1300)
                ) { onDownload() }
            }
        }
    }
}

@Composable
private fun ActionButton(label: String, bg: Color, fg: Color, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(10.dp)).background(bg).clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 9.dp)
    ) {
        Text(label, color = fg, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}
