package com.hexadecinull.vineos.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.hexadecinull.vineos.domain.GuestMicMonitor
import kotlinx.coroutines.delay
import kotlin.math.log10

@Composable
internal fun GuestMicDialog(instanceId: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var prefer by remember { mutableStateOf(GuestMicMonitor.preferHeadset(context)) }
    var reading by remember(instanceId) { mutableStateOf(GuestMicMonitor.reading(instanceId)) }
    var retrying by remember { mutableStateOf(false) }
    LaunchedEffect(instanceId) {
        while (true) {
            reading = GuestMicMonitor.reading(instanceId)
            delay(300)
        }
    }
    LaunchedEffect(retrying) {
        if (retrying) {
            delay(2500)
            retrying = false
        }
    }
    val granted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    val peak = reading?.peak ?: 0
    val level by animateFloatAsState(
        targetValue = if (peak == 0) 0f else (1f + log10(peak / 32767f) / 3f).coerceIn(0.01f, 1f),
        label = "Microphone level",
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("麦克风") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(reading?.input ?: "当前未收音", style = MaterialTheme.typography.titleMedium)
                LinearProgressIndicator(progress = { level }, modifier = Modifier.fillMaxWidth())
                Text(when {
                    !granted -> "请在手机设置中允许 Wayondroid 使用麦克风"
                    retrying -> "正在重新连接耳机…"
                    else -> reading?.state ?: "请先开启语音或录音，再查看输入电平。"
                })
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text("优先使用蓝牙耳机", modifier = Modifier.weight(1f))
                    Switch(checked = prefer, onCheckedChange = {
                        prefer = it
                        GuestMicMonitor.preferHeadset(context, it)
                        retrying = it && reading != null
                    })
                }
                Text(
                    if (prefer) "请确认耳机已开启通话音频。说话时若电平一直为零，可重新连接耳机或关闭此选项。"
                    else "使用手机系统默认输入设备。耳机仍可用于播放。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        dismissButton = {
            if (prefer && reading != null && granted) {
                TextButton(enabled = !retrying, onClick = {
                    GuestMicMonitor.retry()
                    retrying = true
                }) { Text("重连耳机麦克风") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
