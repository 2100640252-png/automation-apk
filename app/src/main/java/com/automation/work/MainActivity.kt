package com.automation.work

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Calendar

private val Bg = Color(0xFF0F172A)
private val SurfaceColor = Color(0xFF1E293B)
private val Accent = Color(0xFF14B8A6)
private val AccentDark = Color(0xFF0F766E)
private val MainText = Color(0xFFF1F5F9)
private val SubText = Color(0xFF94A3B8)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = Bg,
                    surface = SurfaceColor,
                    primary = Accent,
                    onBackground = MainText,
                    onSurface = MainText
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = Bg) {
                    AppScreen()
                }
            }
        }
    }
}

@Composable
private fun AppScreen() {
    val context = LocalContext.current
    var tab by remember { mutableIntStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            refresh++
        }
    }
    // 打开软件自动检测模型：缺失/部分下载/未校验时自动开始模型前台下载，
    // 不用等用户说 模型自检；加载安装在总控里做。
    LaunchedEffect("modelAutoDownload") {
        LocalModelManager.maybeAutoStartModelDownload(context)
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp)
    ) {
        Text(
            "坐标自动化",
            color = MainText,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.SansSerif
        )
        Text(
            "不识别控件，只记坐标。你点哪里，软件记哪里；执行时按坐标发送触摸事件。",
            color = SubText,
            fontSize = 13.sp
        )
        Spacer(Modifier.height(8.dp))
        StatusCard(context, refresh)
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TabButton("评论", tab == 0) { tab = 0 }
            TabButton("视频发布", tab == 1) { tab = 1 }
            TabButton("搜索", tab == 2) { tab = 2 }
            TabButton("助手消息", tab == 3) { tab = 3 }
            TabButton("预定", tab == 4) { tab = 4 }
            TabButton("连续发送", tab == 5) { tab = 5 }
            TabButton("日志", tab == 6) { tab = 6 }
        }
        Spacer(Modifier.height(10.dp))
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            when (tab) {
                0 -> CategoryPage(context, CoordCategory.COMMENT, refresh) { refresh++ }
                1 -> CategoryPage(context, CoordCategory.PUBLISH, refresh) { refresh++ }
                2 -> CategoryPage(context, CoordCategory.SEARCH, refresh) { refresh++ }
                3 -> CategoryPage(context, CoordCategory.ASSISTANT_MESSAGE, refresh) { refresh++ }
                4 -> SchedulePage(context, refresh) { refresh++ }
                5 -> CommentQueuePage(context, refresh) { refresh++ }
                else -> LogPage(context, refresh) { refresh++ }
            }
        }
    }
}

@Composable
private fun TabButton(label: String, selected: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) Accent else SurfaceColor,
            contentColor = if (selected) Color.White else MainText
        ),
        shape = RoundedCornerShape(10.dp)
    ) { Text(label, fontSize = 14.sp) }
}

@Composable
private fun StatusCard(context: Context, refresh: Int) {
    val connected = AutomationService.isConnected()
    Card(
        colors = CardDefaults.cardColors(containerColor = SurfaceColor),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                if (connected) "无障碍已连接" else "无障碍未连接",
                color = if (connected) Accent else Color(0xFFF87171),
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold
            )
            Text(AutomationService.statusLine, color = SubText, fontSize = 13.sp)
            Text(LearnedCommentStore.summary(context, "抖音"), color = SubText, fontSize = 12.sp)
            Text(LearnedCommentStore.summary(context, "快手"), color = SubText, fontSize = 12.sp)
            Spacer(Modifier.height(6.dp))
            var updateStatus by remember { mutableStateOf("更新：未检查") }
            var updateInfo by remember { mutableStateOf(UpdateInfo("更新：未检查")) }
            var downloading by remember { mutableStateOf(false) }
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            LaunchedEffect(downloading) {
                while (downloading) {
                    delay(500)
                    updateStatus = UpdateDownloadState.statusText
                    if (!UpdateDownloadState.running) downloading = false
                }
            }
            Text(updateStatus, color = SubText, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SmallAction("检查更新") {
                    updateStatus = "更新：检查中"
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { UpdateManager.check(context) }
                        updateInfo = result
                        updateStatus = result.statusText
                    }
                }
                SmallAction("下载安装更新") {
                    if (updateInfo.url.isBlank()) {
                        updateStatus = "更新：先检查更新"
                    } else if (UpdateManager.startDownload(context, updateInfo)) {
                        updateStatus = "更新：下载中 0%"
                        downloading = true
                    } else {
                        updateStatus = "更新：下载启动失败，看日志"
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SmallAction("开无障碍设置") {
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                SmallAction("打开自动化助手") {
                    context.startActivity(Intent(context, AssistantActivity::class.java))
                }
                val composeView = androidx.compose.ui.platform.LocalView.current
                var selfTestPassed by remember { mutableStateOf(false) }
                var expectingTap by remember { mutableStateOf(false) }
                var testCenter by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
                Button(
                    onClick = {
                        if (expectingTap) {
                            selfTestPassed = true
                            expectingTap = false
                            CoordStore.appendLog(context, "触碰自测通过：软件手势真实点中自测按钮")
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (selfTestPassed) Accent else Color(0xFF334155),
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.onGloballyPositioned { coords ->
                        val pos = coords.positionInWindow()
                        val loc = IntArray(2)
                        composeView.getLocationOnScreen(loc)
                        testCenter = androidx.compose.ui.geometry.Offset(
                            loc[0] + pos.x + coords.size.width / 2f,
                            loc[1] + pos.y + coords.size.height / 2f
                        )
                    }
                ) { Text(if (selfTestPassed) "自测已通过" else "自测目标按钮", fontSize = 13.sp) }
                SmallAction("开始触碰自测") {
                    val service = AutomationService.instance
                    if (service == null) {
                        Toast.makeText(context, "先开无障碍", Toast.LENGTH_SHORT).show()
                    } else {
                        selfTestPassed = false
                        expectingTap = true
                        service.runTouchSelfTestAt(testCenter.x.toInt(), testCenter.y.toInt())
                    }
                }
            }
        }
    }
}

@Composable
private fun SmallAction(label: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(containerColor = AccentDark, contentColor = Color.White),
        shape = RoundedCornerShape(8.dp)
    ) { Text(label, fontSize = 13.sp) }
}


@Composable
private fun CommentQueuePage(context: Context, refresh: Int, bump: () -> Unit) {
    var state by remember(refresh) { mutableStateOf(CommentQueueStore.load(context)) }
    var platform by remember { mutableStateOf("抖音") }
    var link by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var intervalText by remember(refresh) { mutableStateOf(state.intervalSeconds.toString()) }
    var editingId by remember { mutableStateOf<Long?>(null) }
    var showConfirm by remember { mutableStateOf(false) }

    fun persist(next: CommentQueueState) {
        state = next
        if (!CommentQueueStore.save(context, next)) {
            Toast.makeText(context, "队列保存失败，未读回确认", Toast.LENGTH_LONG).show()
        }
    }

    Text("连续发送队列", color = MainText, fontSize = 17.sp, fontWeight = FontWeight.Bold)
    Text(
        "自己添加链接和评论内容，确认后一条一条发：验证发送成功才进下一条，" +
            "失败/验证码/未验证立即停。已验证条目不重发，杀掉重开队列还在。",
        color = SubText, fontSize = 12.sp
    )
    Spacer(Modifier.height(6.dp))
    Text(state.progressText(), color = Accent, fontSize = 13.sp)
    Spacer(Modifier.height(8.dp))
    listOf("抖音", "快手", "小红书", "B站", "TikTok", "YouTube", "X/推特")
        .chunked(4).forEach { rowLabels ->
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        rowLabels.forEach { label ->
            Button(
                onClick = { platform = label },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (platform == label) Accent else SurfaceColor,
                    contentColor = Color.White
                ),
                shape = RoundedCornerShape(8.dp)
            ) { Text(label, fontSize = 13.sp) }
        }
    }
    }
    Spacer(Modifier.height(6.dp))
    OutlinedTextField(
        value = link,
        onValueChange = { link = it },
        label = { Text("视频链接（可空，空=当前视频）") },
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(6.dp))
    OutlinedTextField(
        value = content,
        onValueChange = { content = it },
        label = { Text("评论内容") },
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallAction(if (editingId == null) "添加到队列" else "保存修改") {
            if (content.isBlank()) {
                Toast.makeText(context, "先填评论内容", Toast.LENGTH_SHORT).show()
            } else {
                val now = System.currentTimeMillis()
                val next = if (editingId == null) {
                    state.copy(
                        items = state.items + CommentQueueItem(
                            id = now,
                            platform = platform,
                            link = link.trim(),
                            content = content.trim(),
                            updatedAtMillis = now
                        )
                    )
                } else {
                    state.copy(
                        items = state.items.map {
                            if (it.id == editingId) {
                                it.copy(
                                    platform = platform,
                                    link = link.trim(),
                                    content = content.trim(),
                                    status = QueueItemStatus.PENDING,
                                    failureReason = "",
                                    updatedAtMillis = now
                                )
                            } else {
                                it
                            }
                        }
                    )
                }
                persist(next)
                editingId = null
                link = ""
                content = ""
                Toast.makeText(context, "已保存到连续发送队列", Toast.LENGTH_SHORT).show()
            }
        }
        if (editingId != null) {
            SmallAction("取消编辑") {
                editingId = null
                link = ""
                content = ""
            }
        }
    }
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(
            value = intervalText,
            onValueChange = { intervalText = it.filter { ch -> ch.isDigit() }.take(4) },
            label = { Text("每条间隔（秒）") },
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = {
            val seconds = intervalText.toIntOrNull()?.coerceIn(1, 3600) ?: 5
            intervalText = seconds.toString()
            persist(state.copy(intervalSeconds = seconds))
            Toast.makeText(context, "间隔已保存：$seconds 秒", Toast.LENGTH_SHORT).show()
        }) { Text("保存间隔", fontSize = 12.sp) }
    }
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallAction("开始连续发送") {
            val blockMessage = state.startBlockMessage()
            if (blockMessage != null) {
                Toast.makeText(context, blockMessage, Toast.LENGTH_SHORT).show()
            } else {
                showConfirm = true
            }
        }
        SmallAction("暂停队列") { AutomationService.instance?.pauseCommentQueue() }
        SmallAction("停止队列") { AutomationService.instance?.stopCommentQueue() }
    }
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallAction("清除已完成") { persist(state.clearVerified()) }
        SmallAction("刷新状态") {
            state = CommentQueueStore.load(context)
            bump()
        }
    }
    if (showConfirm) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            title = { Text("确认开始连续发送") },
            text = {
                Text(
                    "${state.progressText()}。将从第一条待发送/失败条目开始，" +
                        "一条验证成功才进下一条，失败立即停。确认开始？"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showConfirm = false
                    val service = AutomationService.instance
                    if (service == null) {
                        Toast.makeText(context, "先开无障碍：自动化屏幕控制", Toast.LENGTH_LONG).show()
                    } else {
                        service.startCommentQueue()
                    }
                }) { Text("确认开始") }
            },
            dismissButton = {
                TextButton(onClick = { showConfirm = false }) { Text("取消") }
            }
        )
    }
    Spacer(Modifier.height(10.dp))
    if (state.items.isEmpty()) {
        Text("队列为空：选平台，填链接（可空）和评论内容，点添加到队列。", color = SubText, fontSize = 13.sp)
    }
    state.items.forEachIndexed { index, item ->
        Card(
            colors = CardDefaults.cardColors(containerColor = SurfaceColor),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
        ) {
            Column(modifier = Modifier.padding(10.dp)) {
                Text(
                    "第${index + 1}条 · ${item.platform} · ${item.status.label}",
                    color = if (item.status == QueueItemStatus.VERIFIED) Accent else MainText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
                Text("内容：${item.content}", color = MainText, fontSize = 13.sp)
                Text(
                    if (item.link.isBlank()) "链接：当前视频" else "链接：${item.link}",
                    color = SubText, fontSize = 12.sp
                )
                if (item.failureReason.isNotBlank()) {
                    Text("失败原因：${item.failureReason.take(200)}", color = Color(0xFFF87171), fontSize = 12.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    TextButton(onClick = {
                        editingId = item.id
                        platform = item.platform
                        link = item.link
                        content = item.content
                    }) { Text("编辑", fontSize = 12.sp) }
                    TextButton(onClick = { persist(state.move(item.id, -1)) }) {
                        Text("上移", fontSize = 12.sp)
                    }
                    TextButton(onClick = { persist(state.move(item.id, 1)) }) {
                        Text("下移", fontSize = 12.sp)
                    }
                    TextButton(onClick = {
                        persist(
                            state.withItem(
                                item.copy(
                                    status = QueueItemStatus.PENDING,
                                    failureReason = "",
                                    updatedAtMillis = System.currentTimeMillis()
                                )
                            )
                        )
                    }) { Text("重置待发送", fontSize = 12.sp) }
                    TextButton(onClick = { persist(state.remove(item.id)) }) {
                        Text("删除", fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun CategoryPage(context: Context, category: CoordCategory, refresh: Int, bump: () -> Unit) {
    var platform by remember(category) { mutableStateOf(CoordStore.platform(context, category)) }
    var text by remember(category, platform) { mutableStateOf(CoordStore.text(context, category, platform)) }
    var links by remember(category, platform) { mutableStateOf(CoordStore.links(context, category, platform)) }
    var steps by remember(category, platform, refresh) { mutableStateOf(CoordStore.loadSteps(context, category, platform)) }

    Text("${category.label}窗口", color = MainText, fontSize = 17.sp, fontWeight = FontWeight.Bold)
    if (category == CoordCategory.ASSISTANT_MESSAGE) {
        Text(
            "助手消息标点：选QQ或微信，依次标 搜索框点击、输入发送人（输入步模板填 {{recipient}}）、点联系人、输入消息（模板填 {{message}}）、点发送。标完回自动化助手确认发送。",
            color = SubText,
            fontSize = 12.sp
        )
    }
    Spacer(Modifier.height(6.dp))
    Text("平台（内置启动，保留）", color = SubText, fontSize = 13.sp)
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        PlatformRegistry.platforms.filter { it.supported }.forEach { info ->
            Button(
                onClick = {
                    platform = info.label
                    CoordStore.setPlatform(context, category, info.label)
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (platform == info.label) Accent else SurfaceColor,
                    contentColor = Color.White
                ),
                shape = RoundedCornerShape(8.dp)
            ) { Text(info.label, fontSize = 13.sp) }
        }
    }
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            CoordStore.setText(context, category, it, platform)
        },
        label = { Text(category.textLabel) },
        modifier = Modifier.fillMaxWidth()
    )
    if (category != CoordCategory.PUBLISH && category != CoordCategory.ASSISTANT_MESSAGE) {
        Spacer(Modifier.height(8.dp))
        Text("链接（顺着填，下一个空着就结束）", color = SubText, fontSize = 13.sp)
        val fields = links + listOf("")
        fields.forEachIndexed { index, value ->
            OutlinedTextField(
                value = value,
                onValueChange = { newValue ->
                    val next = links.toMutableList()
                    while (next.size <= index) next.add("")
                    next[index] = newValue
                    val trimmed = next.dropLastWhile { it.isBlank() }.toMutableList()
                    links = trimmed
                    CoordStore.setLinks(context, category, trimmed, platform)
                },
                label = { Text("链接 ${index + 1}") },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(4.dp))
        }
    }
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallAction("打开平台") { launchPlatform(context, platform) }
        if (category != CoordCategory.PUBLISH && category != CoordCategory.ASSISTANT_MESSAGE) {
            SmallAction("打开当前链接") {
                val link = CoordStore.currentLink(context, category, platform).orEmpty()
                if (link.isBlank()) {
                    Toast.makeText(context, "先填链接", Toast.LENGTH_SHORT).show()
                } else {
                    Thread {
                        val result = LinkResolver.openVideoLinkDetailed(context, link)
                        CoordStore.appendLog(context, "打开链接：成功=${result.success} 平台=${result.platform} 方式=${result.method} 原因=${result.reason}")
                    }.start()
                }
            }
        }
    }
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallAction("开始标点") {
            val service = AutomationService.instance
            if (service == null) {
                Toast.makeText(context, "先开无障碍", Toast.LENGTH_SHORT).show()
            } else {
                service.startRecording(category, platform)
                Toast.makeText(context, "全屏监控已开：滑动点击会被记录并模拟", Toast.LENGTH_LONG).show()
                launchPlatform(context, platform)
            }
        }
        SmallAction("执行") {
            val service = AutomationService.instance
            if (service == null) {
                Toast.makeText(context, "先开无障碍", Toast.LENGTH_SHORT).show()
            } else {
                service.executeCategory(category, platform)
            }
        }
        SmallAction("停止") { AutomationService.instance?.stopExecution() }
    }
    Spacer(Modifier.height(10.dp))
    var folders by remember(category, platform, refresh) { mutableStateOf(CoordStore.folders(context, category, platform)) }
    var selectedFolderId by remember(category, platform, refresh) { mutableStateOf(CoordStore.selectedFolderId(context, category, platform)) }
    val selectedFolder = folders.firstOrNull { it.id == selectedFolderId } ?: folders.first()
    Text("脚本夹（${CoordStore.scopeLabel(category, platform)}）", color = MainText, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        folders.forEach { folder ->
            Button(
                onClick = {
                    selectedFolderId = folder.id
                    CoordStore.setSelectedFolderId(context, category, folder.id, platform)
                    steps = CoordStore.loadFolderSteps(context, folder.id)
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (folder.id == selectedFolderId) Accent else SurfaceColor,
                    contentColor = Color.White
                ),
                shape = RoundedCornerShape(8.dp)
            ) { Text(folder.name, fontSize = 13.sp) }
        }
    }
    var folderNameDraft by remember(selectedFolderId) { mutableStateOf(selectedFolder.name) }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(
            value = folderNameDraft,
            onValueChange = { folderNameDraft = it },
            label = { Text("脚本夹名字") },
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = {
            CoordStore.renameFolder(context, category, selectedFolderId, folderNameDraft, platform)
            folders = CoordStore.folders(context, category, platform)
        }) { Text("重命名", fontSize = 12.sp) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallAction("新建脚本夹") {
            val folder = CoordStore.createFolder(context, category, "", platform)
            folders = CoordStore.folders(context, category, platform)
            selectedFolderId = folder.id
            steps = CoordStore.loadFolderSteps(context, folder.id)
        }
        SmallAction("删除脚本夹") {
            CoordStore.deleteFolder(context, category, selectedFolderId, platform)
            folders = CoordStore.folders(context, category, platform)
            selectedFolderId = CoordStore.selectedFolderId(context, category, platform)
            steps = CoordStore.loadFolderSteps(context, selectedFolderId)
        }
        SmallAction("粘贴动作") {
            val ok = CoordStore.pasteStepFromClipboard(context, selectedFolderId)
            Toast.makeText(context, if (ok) "已粘贴到${selectedFolder.name}" else "还没有复制动作", Toast.LENGTH_SHORT).show()
            steps = CoordStore.loadFolderSteps(context, selectedFolderId)
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("循环次数：${selectedFolder.repeatCount}", color = MainText, fontSize = 13.sp)
        SmallAction("-") {
            CoordStore.setFolderRepeat(context, category, selectedFolderId, selectedFolder.repeatCount - 1, platform)
            folders = CoordStore.folders(context, category, platform)
        }
        SmallAction("+") {
            CoordStore.setFolderRepeat(context, category, selectedFolderId, selectedFolder.repeatCount + 1, platform)
            folders = CoordStore.folders(context, category, platform)
        }
    }
    Spacer(Modifier.height(6.dp))
    Text("点位（标记完可改名，也可不改）", color = MainText, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    if (steps.isEmpty()) {
        Text("还没有点位。点开始标点，全屏监控会记录你的滑动和点击。", color = SubText, fontSize = 13.sp)
    }
    steps.forEachIndexed { index, step ->
        Card(
            colors = CardDefaults.cardColors(containerColor = SurfaceColor),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
        ) {
            Column(modifier = Modifier.padding(10.dp)) {
                Text("${index + 1}. ${step.describe()}", color = MainText, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = {
                        val next = steps.toMutableList()
                        val current = next.removeAt(index)
                        next.add(index, current.copy(name = "点${index + 1}"))
                        CoordStore.saveSteps(context, category, next, platform)
                        steps = next
                    }) { Text("恢复默认名", fontSize = 12.sp) }
                    TextButton(onClick = {
                        if (index > 0) {
                            val next = steps.toMutableList()
                            val tmp = next[index - 1]
                            next[index - 1] = next[index]
                            next[index] = tmp
                            CoordStore.saveSteps(context, category, next, platform)
                            steps = next
                        }
                    }) { Text("上移", fontSize = 12.sp) }
                    TextButton(onClick = {
                        if (index < steps.size - 1) {
                            val next = steps.toMutableList()
                            val tmp = next[index + 1]
                            next[index + 1] = next[index]
                            next[index] = tmp
                            CoordStore.saveSteps(context, category, next, platform)
                            steps = next
                        }
                    }) { Text("下移", fontSize = 12.sp) }
                    TextButton(onClick = {
                        CoordStore.copyStepToClipboard(context, step)
                        Toast.makeText(context, "已复制：${step.name}", Toast.LENGTH_SHORT).show()
                    }) { Text("复制", fontSize = 12.sp) }
                    TextButton(onClick = {
                        val next = steps.toMutableList()
                        next.removeAt(index)
                        CoordStore.saveSteps(context, category, next, platform)
                        steps = next
                    }) { Text("删除", fontSize = 12.sp) }
                }
                var nameDraft by remember(step.id) { mutableStateOf(step.name) }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = nameDraft,
                        onValueChange = { nameDraft = it },
                        label = { Text("名字（可不改）") },
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = {
                        val next = steps.toMutableList()
                        next[index] = step.copy(name = nameDraft.ifBlank { step.name })
                        CoordStore.saveSteps(context, category, next, platform)
                        steps = next
                        bump()
                    }) { Text("保存名", fontSize = 12.sp) }
                }
                if (step.action == StepAction.INPUT) {
                    var templateDraft by remember(step.id) { mutableStateOf(step.inputTemplate) }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = templateDraft,
                            onValueChange = { templateDraft = it },
                            label = { Text("输入模板：{{recipient}} 或 {{message}}，空则按顺序") },
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = {
                            val next = steps.toMutableList()
                            next[index] = step.copy(inputTemplate = templateDraft.trim())
                            CoordStore.saveSteps(context, category, next, platform)
                            steps = next
                            bump()
                        }) { Text("保存模板", fontSize = 12.sp) }
                    }
                }
            }
        }
    }
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallAction("加输入文字步") {
            CoordStore.addStep(
                context, category,
                CoordStep(CoordStore.newId(), CoordStore.nextDefaultName(context, category, platform), StepAction.INPUT),
                platform
            )
            steps = CoordStore.loadSteps(context, category, platform)
        }
        SmallAction("加等待步") {
            CoordStore.addStep(
                context, category,
                CoordStep(
                    CoordStore.newId(), CoordStore.nextDefaultName(context, category, platform),
                    StepAction.WAIT, durationMs = 1000L
                ),
                platform
            )
            steps = CoordStore.loadSteps(context, category, platform)
        }
        SmallAction("清空点位") {
            CoordStore.saveSteps(context, category, emptyList(), platform)
            steps = mutableListOf()
        }
    }
    Text("滑动步：在目标 App 悬浮窗里点“加滑动”，拖红点定起点和终点。", color = SubText, fontSize = 12.sp)
}


@Composable
private fun SchedulePage(context: Context, refresh: Int, bump: () -> Unit) {
    var tasks by remember(refresh) { mutableStateOf(ScheduleStore.tasks(context)) }
    var selectedTaskId by remember { mutableStateOf(tasks.firstOrNull()?.id ?: -1L) }
    val selectedTask = tasks.firstOrNull { it.id == selectedTaskId } ?: tasks.firstOrNull()

    Text("预定任务", color = MainText, fontSize = 17.sp, fontWeight = FontWeight.Bold)
    Text("一个任务只属于一个窗口和一个平台；可同时设置多个任务一起倒计时。", color = SubText, fontSize = 13.sp)
    Text(ScheduleManager.exactAlarmStatusText(context), color = Accent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallAction("新建预定任务") {
            val task = ScheduleStore.createTask(context)
            tasks = ScheduleStore.tasks(context)
            selectedTaskId = task.id
        }
        SmallAction("刷新") { tasks = ScheduleStore.tasks(context) }
    }
    Spacer(Modifier.height(8.dp))
    if (tasks.isEmpty()) {
        Text("还没有预定任务。点新建预定任务后配置窗口、平台、时间和脚本。", color = SubText, fontSize = 13.sp)
    }
    tasks.forEach { task ->
        Card(
            colors = CardDefaults.cardColors(containerColor = SurfaceColor),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
        ) {
            Column(modifier = Modifier.padding(10.dp)) {
                Text("${task.name} · ${CoordStore.scopeLabel(task.category, task.platform)}", color = MainText, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text("预定时间：${ScheduleStore.formatTime(task.triggerAtMillis)} · ${ScheduleStore.countdownText(task.triggerAtMillis)}", color = SubText, fontSize = 12.sp)
                Text("状态：${task.status} ${task.lastResult}", color = SubText, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallAction(if (selectedTask?.id == task.id) "已选择" else "选择") { selectedTaskId = task.id }
                    SmallAction(if (task.enabled) "暂停" else "开始预定") {
                        val updated = task.copy(enabled = !task.enabled, status = if (!task.enabled) "倒计时中" else "已暂停")
                        ScheduleStore.saveTask(context, updated)
                        if (updated.enabled) ScheduleManager.schedule(context, updated) else ScheduleManager.cancel(context, updated.id)
                        tasks = ScheduleStore.tasks(context)
                    }
                }
            }
        }
    }

    val task = selectedTask ?: return
    Spacer(Modifier.height(10.dp))
    Text("编辑：${task.name}", color = MainText, fontSize = 15.sp, fontWeight = FontWeight.Bold)

    var name by remember(task.id) { mutableStateOf(task.name) }
    var category by remember(task.id) { mutableStateOf(task.category) }
    var platform by remember(task.id) { mutableStateOf(task.platform) }
    var dayOffset by remember(task.id) { mutableStateOf(dayOffsetFromToday(task.triggerAtMillis)) }
    var hour by remember(task.id) { mutableStateOf(Calendar.getInstance().apply { timeInMillis = task.triggerAtMillis }.get(Calendar.HOUR_OF_DAY)) }
    var minute by remember(task.id) { mutableStateOf(Calendar.getInstance().apply { timeInMillis = task.triggerAtMillis }.get(Calendar.MINUTE)) }
    var second by remember(task.id) { mutableStateOf(Calendar.getInstance().apply { timeInMillis = task.triggerAtMillis }.get(Calendar.SECOND)) }
    var text by remember(task.id) { mutableStateOf(task.text) }
    var link by remember(task.id) { mutableStateOf(task.link) }
    var repeat by remember(task.id) { mutableStateOf(task.repeatCount) }
    var attachmentUri by remember(task.id) { mutableStateOf(task.attachmentUri) }
    var attachmentName by remember(task.id) { mutableStateOf(task.attachmentName) }
    var attachmentMime by remember(task.id) { mutableStateOf(task.attachmentMime) }
    var attachmentSize by remember(task.id) { mutableStateOf(task.attachmentSize) }
    var sourceCategory by remember(task.id) { mutableStateOf(CoordCategory.COMMENT) }
    var sourcePlatform by remember(task.id) { mutableStateOf(task.platform) }
    var steps by remember(task.id, refresh) { mutableStateOf(CoordStore.loadScheduleSteps(context, task.id)) }

    fun triggerAt(): Long {
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, dayOffset)
        cal.set(Calendar.HOUR_OF_DAY, hour)
        cal.set(Calendar.MINUTE, minute)
        cal.set(Calendar.SECOND, second)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    fun buildTask(enabled: Boolean, status: String): ScheduledTask = task.copy(
        name = name.ifBlank { task.name },
        category = category,
        platform = platform,
        triggerAtMillis = triggerAt(),
        enabled = enabled,
        status = status,
        text = text,
        link = link,
        attachmentUri = attachmentUri,
        attachmentName = attachmentName,
        attachmentMime = attachmentMime,
        attachmentSize = attachmentSize,
        repeatCount = repeat
    )

    fun save(start: Boolean): Boolean {
        val at = triggerAt()
        if (start && !ScheduleStore.isFutureWithinSevenDays(at)) {
            Toast.makeText(context, "预定时间必须是未来 7 天内", Toast.LENGTH_LONG).show()
            return false
        }
        val updated = buildTask(enabled = if (start) true else task.enabled, status = if (start) "倒计时中" else task.status)
        ScheduleStore.saveTask(context, updated)
        if (updated.enabled) ScheduleManager.schedule(context, updated)
        tasks = ScheduleStore.tasks(context)
        bump()
        return true
    }

    val attachmentLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            attachmentUri = uri.toString()
            attachmentMime = context.contentResolver.getType(uri).orEmpty()
            val info = queryAttachmentInfo(context, uri)
            attachmentName = info.first
            attachmentSize = info.second
            CoordStore.appendLog(context, "预定任务附件已选择：${attachmentName.ifBlank { uri.toString() }} 类型=${attachmentMime.ifBlank { "未知" }} 大小=${formatFileSize(attachmentSize)}，软件不设文件大小上限")
        }
    }

    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("任务名字") }, modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(8.dp))
    Text("窗口", color = SubText, fontSize = 13.sp)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        CoordCategory.values().filter { it != CoordCategory.ASSISTANT_MESSAGE }.forEach { item ->
            Button(
                onClick = { category = item },
                colors = ButtonDefaults.buttonColors(containerColor = if (category == item) Accent else SurfaceColor, contentColor = Color.White),
                shape = RoundedCornerShape(8.dp)
            ) { Text(item.label, fontSize = 13.sp) }
        }
    }
    Spacer(Modifier.height(8.dp))
    Text("平台", color = SubText, fontSize = 13.sp)
    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        PlatformRegistry.platforms.filter { it.supported }.forEach { info ->
            Button(
                onClick = { platform = info.label },
                colors = ButtonDefaults.buttonColors(containerColor = if (platform == info.label) Accent else SurfaceColor, contentColor = Color.White),
                shape = RoundedCornerShape(8.dp)
            ) { Text(info.label, fontSize = 13.sp) }
        }
    }
    Spacer(Modifier.height(8.dp))
    Text("预定时间：${ScheduleStore.formatTime(triggerAt())} · ${ScheduleStore.countdownText(triggerAt())}", color = MainText, fontSize = 13.sp)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SmallAction("今天") { dayOffset = 0 }
        SmallAction("明天") { dayOffset = 1 }
        SmallAction("日期-") { dayOffset = (dayOffset - 1).coerceIn(0, 7) }
        SmallAction("日期+") { dayOffset = (dayOffset + 1).coerceIn(0, 7) }
        Text("+${dayOffset}天", color = MainText, fontSize = 13.sp)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SmallAction("时-") { hour = (hour - 1 + 24) % 24 }
        SmallAction("时+") { hour = (hour + 1) % 24 }
        SmallAction("分-") { minute = (minute - 1 + 60) % 60 }
        SmallAction("分+") { minute = (minute + 1) % 60 }
        SmallAction("秒-") { second = (second - 1 + 60) % 60 }
        SmallAction("秒+") { second = (second + 1) % 60 }
        Text(String.format("%02d:%02d:%02d", hour, minute, second), color = MainText, fontSize = 13.sp)
    }
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(value = text, onValueChange = { text = it }, label = { Text(category.textLabel) }, modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(value = link, onValueChange = { link = it }, label = { Text("链接（可空，空则打开平台）") }, modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(8.dp))
    Text(if (attachmentUri.isBlank()) "附件：无，可选择文件/视频/图片，软件不设大小上限" else "附件：${attachmentName.ifBlank { attachmentUri }} · ${attachmentMime.ifBlank { "未知类型" }} · ${formatFileSize(attachmentSize)}", color = SubText, fontSize = 12.sp)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallAction("选择附件") { attachmentLauncher.launch(arrayOf("*/*")) }
        SmallAction("清除附件") { attachmentUri = ""; attachmentName = ""; attachmentMime = ""; attachmentSize = -1L }
        SmallAction("循环-") { repeat = (repeat - 1).coerceIn(1, 20) }
        SmallAction("循环+") { repeat = (repeat + 1).coerceIn(1, 20) }
        Text("循环 $repeat", color = MainText, fontSize = 13.sp)
    }
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallAction("保存") { if (save(false)) Toast.makeText(context, "已保存", Toast.LENGTH_SHORT).show() }
        SmallAction("开始预定") { if (save(true)) Toast.makeText(context, "预定已开始，倒计时中", Toast.LENGTH_SHORT).show() }
        SmallAction("暂停") {
            val updated = buildTask(enabled = false, status = "已暂停")
            ScheduleStore.saveTask(context, updated)
            ScheduleManager.cancel(context, updated.id)
            tasks = ScheduleStore.tasks(context)
        }
        SmallAction("删除") {
            ScheduleStore.deleteTask(context, task.id)
            tasks = ScheduleStore.tasks(context)
            selectedTaskId = tasks.firstOrNull()?.id ?: -1L
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallAction("立即执行") {
            if (save(false)) {
                val service = AutomationService.instance
                val saved = ScheduleStore.task(context, task.id)
                if (service == null) Toast.makeText(context, "先开无障碍", Toast.LENGTH_SHORT).show()
                else if (saved != null) service.executeScheduledTask(saved)
            }
        }
        SmallAction("配置标点") {
            if (save(false)) {
                val service = AutomationService.instance
                if (service == null) {
                    Toast.makeText(context, "先开无障碍", Toast.LENGTH_SHORT).show()
                } else {
                    service.startRecordingForSchedule(task.id, category, platform)
                    Toast.makeText(context, "预定任务标点已开：全屏监控记录并模拟", Toast.LENGTH_LONG).show()
                    if (link.isNotBlank()) {
                        Thread {
                            val result = LinkResolver.openVideoLinkDetailed(context, link)
                            CoordStore.appendLog(context, "预定任务配置打开链接：成功=${result.success} 平台=${result.platform} 原因=${result.reason}")
                        }.start()
                    } else {
                        launchPlatform(context, platform)
                    }
                }
            }
        }
        SmallAction("打开平台") { launchPlatform(context, platform) }
    }
    Spacer(Modifier.height(10.dp))
    Text("复制脚本夹到预定任务", color = MainText, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        CoordCategory.values().filter { it != CoordCategory.ASSISTANT_MESSAGE }.forEach { item ->
            Button(
                onClick = { sourceCategory = item },
                colors = ButtonDefaults.buttonColors(containerColor = if (sourceCategory == item) Accent else SurfaceColor, contentColor = Color.White),
                shape = RoundedCornerShape(8.dp)
            ) { Text(item.label, fontSize = 12.sp) }
        }
    }
    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        PlatformRegistry.platforms.filter { it.supported }.forEach { info ->
            Button(
                onClick = { sourcePlatform = info.label },
                colors = ButtonDefaults.buttonColors(containerColor = if (sourcePlatform == info.label) Accent else SurfaceColor, contentColor = Color.White),
                shape = RoundedCornerShape(8.dp)
            ) { Text(info.label, fontSize = 12.sp) }
        }
    }
    val sourceFolder = CoordStore.selectedFolder(context, sourceCategory, sourcePlatform)
    Text("来源：${CoordStore.scopeLabel(sourceCategory, sourcePlatform)}/${sourceFolder.name}", color = SubText, fontSize = 12.sp)
    SmallAction("复制该脚本夹到任务") {
        if (save(false)) {
            val count = CoordStore.copyFolderStepsToSchedule(context, task.id, sourceFolder.id)
            steps = CoordStore.loadScheduleSteps(context, task.id)
            Toast.makeText(context, "已复制 $count 步到预定任务", Toast.LENGTH_SHORT).show()
        }
    }
    Spacer(Modifier.height(10.dp))
    Text("预定任务点位：${steps.size} 步", color = MainText, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    if (steps.isEmpty()) Text("还没有点位。可以配置标点，或复制脚本夹。", color = SubText, fontSize = 13.sp)
    steps.forEachIndexed { index, step ->
        Card(colors = CardDefaults.cardColors(containerColor = SurfaceColor), shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Column(modifier = Modifier.padding(10.dp)) {
                Text("${index + 1}. ${step.describe()}", color = MainText, fontSize = 13.sp)
                TextButton(onClick = {
                    val next = steps.toMutableList(); next.removeAt(index)
                    CoordStore.saveScheduleSteps(context, task.id, next); steps = next
                }) { Text("删除", fontSize = 12.sp) }
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallAction("加输入步") {
            CoordStore.addScheduleStep(context, task.id, CoordStep(CoordStore.newId(), CoordStore.nextScheduleDefaultName(context, task.id), StepAction.INPUT))
            steps = CoordStore.loadScheduleSteps(context, task.id)
        }
        SmallAction("加等待步") {
            CoordStore.addScheduleStep(context, task.id, CoordStep(CoordStore.newId(), CoordStore.nextScheduleDefaultName(context, task.id), StepAction.WAIT, durationMs = 1000L))
            steps = CoordStore.loadScheduleSteps(context, task.id)
        }
        SmallAction("清空点位") { CoordStore.saveScheduleSteps(context, task.id, emptyList()); steps = mutableListOf() }
    }
}

private fun dayOffsetFromToday(triggerAtMillis: Long): Int {
    val start = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
    val target = Calendar.getInstance().apply {
        timeInMillis = triggerAtMillis
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
    val diff = ((target.timeInMillis - start.timeInMillis) / 86400000L).toInt()
    return diff.coerceIn(0, 7)
}

private fun queryAttachmentInfo(context: Context, uri: Uri): Pair<String, Long> {
    var name = uri.lastPathSegment.orEmpty()
    var size = -1L
    runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0) name = cursor.getString(nameIndex).orEmpty()
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
            }
        }
    }
    return name to size
}

private fun formatFileSize(size: Long): String {
    if (size < 0) return "大小未知"
    if (size < 1024) return "${size}B"
    if (size < 1024 * 1024) return "${size / 1024}KB"
    if (size < 1024 * 1024 * 1024) return "${size / (1024 * 1024)}MB"
    return "${size / (1024 * 1024 * 1024)}GB"
}

@Composable
private fun LogPage(context: Context, refresh: Int, bump: () -> Unit) {
    val log = remember(refresh) { CoordStore.readLog(context) }
    Text("日志", color = MainText, fontSize = 17.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallAction("复制日志") {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("log", log))
            Toast.makeText(context, "日志已复制", Toast.LENGTH_SHORT).show()
        }
        SmallAction("清空日志") {
            CoordStore.clearLog(context)
            bump()
        }
    }
    Spacer(Modifier.height(8.dp))
    Text(if (log.isBlank()) "暂无日志" else log, color = SubText, fontSize = 12.sp)
}

private fun launchPlatform(context: Context, platform: String) {
    val pkg = PlatformRegistry.packageFor(platform)
    if (pkg.isBlank()) {
        Toast.makeText(context, "平台未内置：$platform", Toast.LENGTH_SHORT).show()
        CoordStore.appendLog(context, "打开平台失败：未内置平台 $platform")
        return
    }
    val intent = context.packageManager.getLaunchIntentForPackage(pkg)
    if (intent == null) {
        Toast.makeText(context, "$platform 未安装", Toast.LENGTH_SHORT).show()
        CoordStore.appendLog(context, "打开平台失败：$platform 未安装（$pkg）；下一步：安装后重试")
        return
    }
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
    CoordStore.appendLog(context, "已打开平台：$platform（$pkg）")
}


