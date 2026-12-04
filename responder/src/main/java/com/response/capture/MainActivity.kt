package com.response.capture

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private val CaptureBg = Color(0xFF0F172A)
private val CaptureSurface = Color(0xFF1E293B)
private val CaptureText = Color(0xFFF1F5F9)
private val CaptureSubText = Color(0xFF94A3B8)
private val CaptureAccent = Color(0xFF2DD4BF)
private val CaptureWarn = Color(0xFFFBBF24)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { CaptureScreen() }
    }
}

@Composable
private fun CaptureScreen() {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            refresh++
        }
    }
    var listening by remember { mutableStateOf(CaptureLog.isListening(context)) }
    val serviceOn = CaptureService.instance != null
    val automationInstalled = remember(refresh) {
        runCatching {
            context.packageManager.getPackageInfo("com.automation.work", 0)
            true
        }.getOrDefault(false)
    }
    val logText = remember(refresh) { CaptureLog.log(context) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Text("响应器", color = CaptureText, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text(
            "响应器只捕捉点位：自动化请求时扫描页面，找到评论点、输入点、发送点回传给自动化。响应器不点击、不发送。",
            color = CaptureSubText,
            fontSize = 13.sp
        )
        Spacer(Modifier.height(10.dp))
        Card(
            colors = CardDefaults.cardColors(containerColor = CaptureSurface),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("连接状态", color = CaptureText, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Text(
                    if (serviceOn) "响应器服务：已开启" else "响应器服务：未开启（下一步：点开无障碍设置，开启响应器捕捉服务）",
                    color = if (serviceOn) CaptureAccent else CaptureWarn,
                    fontSize = 13.sp
                )
                Text(
                    "自动化：${if (automationInstalled) "已安装" else "未安装（下一步：安装自动化APK）"}",
                    color = CaptureSubText, fontSize = 13.sp
                )
                Text(
                    "监听：${if (listening) "已开启，等待自动化捕捉请求" else "已暂停，不响应捕捉请求"}",
                    color = CaptureSubText, fontSize = 13.sp
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }) { Text("开无障碍设置") }
                    Button(onClick = {
                        listening = !listening
                        CaptureLog.setListening(context, listening)
                        CaptureLog.append(context, if (listening) "响应器监听已开启" else "响应器监听已暂停")
                    }) { Text(if (listening) "暂停监听" else "开启监听") }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text("捕捉日志", color = CaptureText, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Card(
            colors = CardDefaults.cardColors(containerColor = CaptureSurface),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    logText.ifBlank { "暂无日志。自动化发出捕捉请求后，捕捉结果会记录在这里。" },
                    color = CaptureSubText,
                    fontSize = 12.sp
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Button(onClick = { CaptureLog.clear(context) }) { Text("清空日志") }
    }
}
