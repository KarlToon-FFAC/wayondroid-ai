package com.hexadecinull.vineos.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private const val CLIPBOARD_PREVIEW_LENGTH = 160

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GuestClipboardDialog(
    items: List<String>,
    loaded: Boolean?,
    saving: Boolean,
    onRetryLoad: () -> Unit,
    onTransfer: (push: Boolean) -> Unit,
    onCollect: (fromPhone: Boolean) -> Unit,
    onDeliver: (toPhone: Boolean, text: String) -> Unit,
    onRemove: (text: String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    var confirmClear by remember { mutableStateOf(false) }
    val canEdit = loaded == true && !saving
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空中转站？") },
            text = { Text("将永久删除此实例中转站里的所有条目。") },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        onClear()
                    },
                    enabled = canEdit,
                ) { Text("清空") }
            },
        )
        return
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("剪贴板中转站") },
        text = {
            LazyColumn(
                modifier = Modifier.heightIn(max = 400.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("支持 64 KiB 以内的纯文本与链接，已标记为敏感的内容除外。复制会覆盖目标剪贴板。")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(onClick = { onTransfer(true) }) { Text("手机 → 内嵌系统") }
                            FilledTonalButton(onClick = { onTransfer(false) }) { Text("内嵌系统 → 手机") }
                        }
                        HorizontalDivider()
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(onClick = { onCollect(true) }, enabled = canEdit) { Text("从手机收取") }
                            FilledTonalButton(onClick = { onCollect(false) }, enabled = canEdit) { Text("从内嵌系统收取") }
                        }
                        when {
                            loaded == null -> Text("正在读取中转站…")
                            !loaded -> {
                                Text("未能读取中转站")
                                TextButton(onClick = onRetryLoad) { Text("重试") }
                            }
                            saving -> Text("正在保存更改…")
                            else -> Text(
                                "条目保留至手动移除、删除实例或清除应用数据。",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
                if (loaded == true) {
                    items(items) { text ->
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            HorizontalDivider()
                            val preview = text.take(CLIPBOARD_PREVIEW_LENGTH).trimEnd { it.isWhitespace() || it.isHighSurrogate() }
                            val truncated = text.length > CLIPBOARD_PREVIEW_LENGTH
                            Text(
                                text = when {
                                    preview.isEmpty() -> if (truncated) "（开头为空白）…" else "（空白文本）"
                                    truncated -> "$preview…"
                                    else -> preview
                                },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(onClick = { onDeliver(true, text) }, enabled = canEdit) { Text("复制到手机") }
                                TextButton(onClick = { onDeliver(false, text) }, enabled = canEdit) { Text("复制到内嵌系统") }
                                TextButton(onClick = { onRemove(text) }, enabled = canEdit) { Text("删除") }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = if (loaded != true || items.isEmpty()) null else {
            { TextButton(onClick = { confirmClear = true }, enabled = canEdit) { Text("清空中转站") } }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
