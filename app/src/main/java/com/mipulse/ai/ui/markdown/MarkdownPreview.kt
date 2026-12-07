package com.mipulse.ai.ui.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mipulse.ai.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

/** A slow parse cannot starve the first frame or be cancelled by every incoming token. */
@Composable
internal fun MarkdownPreview(source: String) {
    val latest by rememberUpdatedState(source)
    var document by remember { mutableStateOf<List<MdBlock>?>(null) }
    LaunchedEffect(Unit) {
        snapshotFlow { latest }.conflate().collect { snapshot ->
            document = withContext(Dispatchers.Default) { MarkdownDocument.parse(snapshot) }
        }
    }
    val current = document
    if (current == null) Text(source, color=TextPri) else MarkdownBlocks(current)
}

@Composable
private fun MarkdownBlocks(blocks: List<MdBlock>) {
    Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
        for (block in blocks) when (block) {
            is MdBlock.Prose -> {
                val style = when (block.heading) {
                    0 -> MaterialTheme.typography.bodyLarge
                    1 -> MaterialTheme.typography.headlineSmall
                    2 -> MaterialTheme.typography.titleLarge
                    else -> MaterialTheme.typography.titleMedium
                }
                Text(block.text, style=style, fontWeight=if (block.heading>0) FontWeight.Bold else null, color=TextPri)
            }
            is MdBlock.MarkdownFile -> Column(Modifier.fillMaxWidth().padding(vertical=4.dp)) {
                Text("Markdown 预览", style=MaterialTheme.typography.labelSmall, color=Blue)
                MarkdownBlocks(block.body)
            }
            is MdBlock.CodeBox -> Column(Modifier.fillMaxWidth().background(Surface1,RoundedCornerShape(8.dp)).padding(8.dp)) {
                if (block.language.isNotBlank()) Text(block.language, style=MaterialTheme.typography.labelSmall, color=Blue)
                Text(block.code, modifier=Modifier.horizontalScroll(rememberScrollState()), softWrap=false,
                    fontFamily=FontFamily.Monospace, style=MaterialTheme.typography.bodySmall, color=TextPri)
            }
            is MdBlock.Quote -> Column(Modifier.fillMaxWidth().background(Surface1,RoundedCornerShape(4.dp)).padding(start=12.dp,top=5.dp,bottom=5.dp,end=5.dp)) {
                MarkdownBlocks(block.body)
            }
            is MdBlock.ListBox -> Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
                block.items.forEachIndexed { i, children -> Row {
                    Text(block.start?.let { "${it+i}." } ?: "•",Modifier.padding(end=6.dp),color=Blue)
                    Column(Modifier.weight(1f)) { MarkdownBlocks(children) }
                } }
            }
            is MdBlock.Table -> Column(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                block.rows.forEachIndexed { index, row -> Row(Modifier.background(if(index==0) Surface1 else Surface2)) {
                    row.forEach { cell -> Text(cell,Modifier.width(128.dp).padding(6.dp), color=TextPri,
                        fontWeight=if(index==0) FontWeight.Bold else null) }
                } }
            }
            MdBlock.Rule -> HorizontalDivider(color=Line)
        }
    }
}
