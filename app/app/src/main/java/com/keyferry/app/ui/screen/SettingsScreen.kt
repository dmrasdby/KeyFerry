package com.keyferry.app.ui.screen

import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.keyferry.app.AppContainer
import com.keyferry.app.R
import com.keyferry.app.TestSamples
import com.keyferry.app.encode.InputMethod
import com.keyferry.app.share.ShareSender
import com.keyferry.app.transport.Transport
import com.keyferry.app.transport.BleTransport
import com.keyferry.app.BuildConfig
import com.keyferry.app.encode.AltEncoding
import com.keyferry.app.data.Settings
import com.keyferry.app.ui.component.ChoiceRow
import com.keyferry.app.ui.component.NumberRow
import com.keyferry.app.ui.component.SectionCard
import com.keyferry.app.ui.component.InputMethodDropdown
import com.keyferry.app.ui.theme.KeyFerryPalette
import com.keyferry.app.ui.theme.ThemeMode
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 设置页：一级 5 个分组入口，点进去才是详情；日志在设置内部（不占底部 Tab）。
 *
 * 2026-12-13 整合（7 组 → 5 组，用户要求「选项有点杂乱，整合重排」）：
 * - 「键盘输入」= 换行方式、按键间隔、特殊按键延迟、长度上限 —— 都是「怎么敲」。
 * - 「诊断」= 一个「测试」框（输入方式 + 测试文本 + 发送按钮）+ 日志：排障动作放一处。
 *   输入方式在首页和诊断两处都有（同一个 alt_enc）：首页日常切换，诊断逐种方法试。
 * - 「高级」只剩「重置所有设置」，并入「关于」底部，少一个一级入口。
 * - 「设备」内部保持三个 SectionCard（状态灯 / 访问控制 / WiFi 配网），自带小标题即分区。
 * - 换行方式：四个选项收进同一张卡片、两行两列展示，去掉原来第二行空 label 的观感问题。
 *
 * 历史（保留供排查）：
 * v0.9.3 修复（真机审查 P0/P1）：BackHandler 拦截系统返回，二级页按返回回到一级；
 * 设置项接 Settings(DataStore) 写方法，切页不丢并下发设备 CFG；去掉与「连接」Tab 重复的链路分组。
 *
 * 🔴 刻意不放：UTF-8 BOM 开关、日志正文开关、ESP32 AP 链路、便携包路径。
 */
private enum class SettingsGroup(
    val title: String,
    val desc: String,
    val icon: ImageVector,
    val isAction: Boolean = false,
) {
    /* 顺序：外观、设备、输入、录入脚本、备份、诊断、关于。
     * 「录入脚本」是动作项（点击即以当前输入方式把脚本 BAT 输出到电脑），不进入详情页。 */
    APPEARANCE("外观", "配色方案、深浅模式、壁纸取色", Icons.Filled.Home),
    DEVICE("设备", "状态灯、访问密钥、WiFi", Icons.Filled.Build),
    KEYBOARD("输入", "换行方式、按键间隔、特殊按键延迟、长度上限", Icons.Filled.Create),
    SCRIPT_RECORD("录入脚本", "生成串口脚本 KF-COM.BAT", Icons.Filled.Send),
    BACKUP("备份与恢复", "加密备份、WebDAV、恢复", Icons.Filled.Create),
    DIAG("诊断", "测试发送、排查日志", Icons.Filled.List),
    ABOUT("关于", "版本、边界、重置所有设置", Icons.Filled.Info),
}

@Composable
fun SettingsScreen(
    snackbar: SnackbarHostState,
    scope: CoroutineScope,
    reduceMotion: Boolean,
    /** 为 true 时直接打开「设备」分组（首页「需密钥」跳转用）。 */
    openDeviceKey: Boolean = false,
    /** 已经跳转过一次就复位，避免每次进设置都强制展开。 */
    onConsumed: () -> Unit = {},
) {
    var open by remember { mutableStateOf<SettingsGroup?>(null) }
    LaunchedEffect(openDeviceKey) {
        if (openDeviceKey) { open = SettingsGroup.DEVICE; onConsumed() }
    }

    // 系统返回先回一级
    BackHandler(enabled = open != null) { open = null }

    AnimatedContent(
        targetState = open,
        transitionSpec = {
            if (reduceMotion) {
                fadeIn(tween(0)) togetherWith fadeOut(tween(0))
            } else {
                val forward = targetState != null
                val enter = slideInHorizontally(tween(250, easing = FastOutSlowInEasing)) {
                    if (forward) it / 4 else -it / 4
                } + fadeIn(tween(250, easing = FastOutSlowInEasing))
                val exit = slideOutHorizontally(tween(250, easing = LinearOutSlowInEasing)) {
                    if (forward) -it / 6 else it / 6
                } + fadeOut(tween(250, easing = LinearOutSlowInEasing))
                enter togetherWith exit
            }
        },
        label = "settings_level",
    ) { group ->
        if (group == null) GroupIndex(onOpen = { open = it })
        else GroupDetail(group, onBack = { open = null }, snackbar, scope)
    }
}

@Composable
private fun GroupIndex(onOpen: (SettingsGroup) -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("设置", style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.padding(bottom = 8.dp))
        SettingsGroup.entries.forEach { group ->
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp)
                    .clip(MaterialTheme.shapes.medium)
                    .clickable { onOpen(group) }
                    .padding(horizontal = 14.dp, vertical = 12.dp)
                    .semantics { contentDescription = group.title },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(end = 12.dp),
                ) { Icon(group.icon, null, modifier = Modifier.padding(8.dp)) }
                Column(Modifier.weight(1f)) {
                    Text(group.title, style = MaterialTheme.typography.titleMedium)
                    Text(group.desc, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.Filled.KeyboardArrowRight, null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** 设置写入本地 DataStore 后同步下发设备；失败用 Snackbar 告知，不留「假设置」。 */
private fun applySetting(
    scope: CoroutineScope,
    snackbar: SnackbarHostState,
    apply: suspend () -> Unit,
) {
    scope.launch {
        val r = runCatching { apply() }
        if (r.isFailure) snackbar.showSnackbar("下发设备失败：${r.exceptionOrNull()?.message}")
    }
}

/** 外观设置只落本机 DataStore，不下发设备（主题和固件没有任何关系）。失败照样提示，不静默。 */
private fun saveLocal(
    scope: CoroutineScope,
    snackbar: SnackbarHostState,
    apply: suspend () -> Unit,
) {
    scope.launch {
        runCatching { apply() }.onFailure {
            snackbar.showSnackbar("保存外观设置失败：${it.message}")
        }
    }
}

@Composable
private fun GroupDetail(
    group: SettingsGroup,
    onBack: () -> Unit,
    snackbar: SnackbarHostState,
    scope: CoroutineScope,
) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回设置") }
            Text(group.title, style = MaterialTheme.typography.headlineSmall)
        }
        Box(Modifier.weight(1f)) {
            when (group) {
                SettingsGroup.SCRIPT_RECORD -> ScriptRecordDetail(scope, snackbar)
                SettingsGroup.BACKUP -> DetailScroll { BackupDetail(scope, snackbar) }
                SettingsGroup.KEYBOARD -> DetailScroll { KeyboardDetail(scope, snackbar) }
                SettingsGroup.APPEARANCE -> DetailScroll { AppearanceDetail(scope, snackbar) }
                SettingsGroup.DEVICE -> DetailScroll { DeviceDetail(scope, snackbar) }
                SettingsGroup.DIAG -> DetailScroll { DiagDetail(snackbar, scope) }
                SettingsGroup.ABOUT -> DetailScroll { AboutDetail(scope, snackbar) }
            }
        }
    }
}

/** 普通设置详情页的滚动容器：页头固定，正文自己滚。 */
@Composable
private fun DetailScroll(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

/**
 * 外观页：配色方案 / 深浅模式 / 壁纸取色 / 实时预览。
 *
 * 🔴 所有项都只写本机 DataStore。MainActivity 收集同一个流喂给 KeyFerryTheme，
 * 所以这里一点击，整棵树立刻换色 —— 不需要重启，也不需要手动刷新。
 */
@Composable
private fun AppearanceDetail(scope: CoroutineScope, snackbar: SnackbarHostState) {
    val ctx = LocalContext.current
    val settings = remember { AppContainer.get(ctx).settings }
    val paletteKey by settings.themePalette.collectAsState(initial = Settings.DEFAULT_THEME_PALETTE)
    val modeKey by settings.themeMode.collectAsState(initial = Settings.DEFAULT_THEME_MODE)
    val dynamic by settings.themeDynamic.collectAsState(initial = Settings.DEFAULT_THEME_DYNAMIC)
    val palette = KeyFerryPalette.fromKey(paletteKey)
    // 版本判断放在这里而不是 Theme.kt：界面要知道「能不能点」，主题只要知道「生不生效」。
    val dynamicSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    SectionCard("配色方案") {
        Text(
            "六套方案，各有浅色/深色。默认青碧。点一下立即生效。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // 手写两列网格：FlowRow 在当前 BOM 里还是 experimental 注解，不能用。
        KeyFerryPalette.entries.chunked(2).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { p ->
                    PaletteTile(
                        palette = p,
                        selected = p == palette,
                        onClick = {
                            saveLocal(scope, snackbar) { settings.setString("theme_palette", p.key) }
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
        Text(
            "当前：${palette.label} · ${palette.desc}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    SectionCard("深浅模式") {
        ChoiceRow(
            label = "深浅",
            options = ThemeMode.entries.map { it.key },
            selected = modeKey,
            optionLabel = { ThemeMode.fromKey(it).label },
            desc = "跟随系统会随手机深色模式切换。",
        ) { v ->
            saveLocal(scope, snackbar) { settings.setString("theme_mode", v) }
        }
    }

    SectionCard("壁纸取色") {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("跟随壁纸取色", style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (dynamicSupported) "Android 12 及以上：系统按壁纸生成整套配色"
                    else "本机不支持：需要 Android 12（API 31）及以上",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = dynamicSupported && dynamic,
                onCheckedChange = { v ->
                    saveLocal(scope, snackbar) { settings.setBool("theme_dynamic", v) }
                },
                enabled = dynamicSupported,
            )
        }
        Text(
            if (dynamicSupported) {
                "开启后整套配色取自壁纸，会覆盖上面的方案。"
            } else {
                "需要 Android 12 及以上，本机不支持。上面的配色方案不受影响。"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    SectionCard("实时预览") {
        Text(
            "当前方案在浅色/深色下的真实取值。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PalettePreview("浅色", remember(palette) { palette.scheme(isDark = false) })
        PalettePreview("深色", remember(palette) { palette.scheme(isDark = true) })
        if (dynamicSupported && dynamic) {
            Text(
                "⚠️ 已开启壁纸取色：实际界面用的是系统配色，上面两块只代表所选方案本身" +
                    "（关掉壁纸取色后就是它）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 录入脚本页：把内置的 KF-COM.BAT 脚本「敲」进电脑的记事本。
 *
 * 2026-12-13 整体重建（用户要求：删掉「文件名」展示栏；底部不要「发送」标题，只留两个按钮）：
 * - 结构从「怎么用 / 文件名 / 脚本内容 / 发送」四张同构卡，收成「三步引导 → 脚本正文 → 动作」三段。
 * - 主角是脚本正文（等宽代码面），主动作是「发送脚本」；「发送文件名」降为次要动作。
 * - 固定文件名 KF-COM.BAT 不再单独占一张卡，改写进步骤与按钮里。
 * - 设备正在敲字时，动作区换成单个「停止输出」，不再两个按钮都写「发送中」。
 *
 * 录入方式固定 GBK（不受首页「输入方式」影响）；脚本已纯 ASCII，
 *    每字符 1 次 HID 按键，不用 Alt 码 / 数字小键盘 / NumLock，记事本直接敲最快。
 */
@Composable
private fun ScriptRecordDetail(scope: CoroutineScope, snackbar: SnackbarHostState) {
    val ctx = LocalContext.current
    val container = remember { AppContainer.get(ctx) }
    val scriptText = remember {
        runCatching {
            ctx.resources.openRawResource(R.raw.kf_script_bat).use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrDefault("")
    }
    var sendingName by remember { mutableStateOf(false) }
    var sendingScript by remember { mutableStateOf(false) }
    var typing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            val bt = container.ble as? BleTransport
            if (bt != null) { runCatching { bt.readStatusOnce() }; typing = bt.currentStatus().busy }
            delay(600)
        }
    }
    val busy = typing || sendingName || sendingScript

    /** 发送一段文本（录入方式固定 GBK；脚本纯 ASCII 时逐字直敲）。 */
    fun sendOne(text: String, mark: (Boolean) -> Unit) {
        mark(true)
        scope.launch {
            runCatching { ShareSender.send(ctx, text, InputMethod.GBK) }
            mark(false)
        }
    }
    fun stopOutput() {
        scope.launch {
            runCatching { container.links.ensureConnected().sendCommand("""{"c":"cancel"}""") }
        }
        sendingName = false
        sendingScript = false
    }

    var showFull by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        // 正文区：可滚动；底部动作固定，长脚本也不会把按钮顶出屏幕。
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(top = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // ① 三步引导：把原来一段流水文字拆成可扫的步骤。
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("生成 KF-COM.BAT", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "仅脚本串口模式使用；脚本U盘模式无需录入，脚本在U盘目录下。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    StepLine(1, "使用电脑记事本保存脚本内容。")
                    StepLine(2, "另存为 KF-COM.BAT（ANSI / UTF-8 均可）")
                }
            }

            // ② 脚本正文：本页主角，等宽代码预览；完整内容点「查看完整脚本」。
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("脚本内容", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "KF-COM.BAT · 纯 ASCII",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            "${scriptText.length} 字符",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.background,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Text(
                            scriptText,
                            maxLines = 5,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { showFull = true }) { Text("查看完整脚本") }
                    }
                }
            }
        }

        // ③ 固定动作区：不再有「发送」标题，只留两个按钮本身。
        Column(
            Modifier.fillMaxWidth().padding(top = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small))
            }
            if (typing) {
                Button(
                    onClick = { stopOutput() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                ) { Text("停止输出") }
            } else {
                Button(
                    onClick = { sendOne(scriptText) { sendingScript = it } },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                ) { Text(if (sendingScript) "发送脚本中…" else "发送脚本") }
                FilledTonalButton(
                    onClick = { sendOne(ScriptRecordFileName) { sendingName = it } },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                ) { Text(if (sendingName) "发送文件名中…" else "发送文件名 KF-COM.BAT") }
            }
        }
    }

    if (showFull) {
        AlertDialog(
            onDismissRequest = { showFull = false },
            title = { Text("脚本内容（KF-COM.BAT）") },
            text = {
                Text(
                    scriptText,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = { showFull = false }) { Text("关闭") }
            },
        )
    }
}

/** 三步引导里的一行：圆形序号 + 一句说明。 */
@Composable
private fun StepLine(number: Int, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.size(24.dp),
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("$number", style = MaterialTheme.typography.labelLarge)
            }
        }
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

/** 录入脚本用的固定文件名（脚本串口方案）。 */
private const val ScriptRecordFileName = "KF-COM.BAT"

/** 配色方块：色块固定用该方案的浅色版画，深色界面上也能看清颜色本身。 */
@Composable
private fun PaletteTile(
    palette: KeyFerryPalette,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // 六块小卡片各建一次 ColorScheme 没必要，按方案 remember 住。
    val scheme = remember(palette) { palette.scheme(isDark = false) }
    Card(
        modifier = modifier
            .clickable(onClick = onClick)
            .semantics { contentDescription = "配色方案：${palette.label}" },
        shape = MaterialTheme.shapes.small,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.background),
        border = BorderStroke(
            width = if (selected) 2.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.outlineVariant,
        ),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(scheme.primary, scheme.secondary, scheme.tertiary, scheme.primaryContainer)
                    .forEach { c -> Box(Modifier.size(18.dp).clip(CircleShape).background(c)) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = selected, onClick = null)
                Text(palette.label, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            }
        }
    }
}

/**
 * 预览块：色块 + 正文 + 按钮样例。
 *
 * 颜色全部来自传入的 ColorScheme，不读 MaterialTheme —— 只有这样才能同时把
 * 浅色和深色两套并排展示，而不是只能看到当前那一种。
 */
@Composable
private fun PalettePreview(label: String, scheme: ColorScheme) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = scheme.background,
        contentColor = scheme.onBackground,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(
                    scheme.primary, scheme.primaryContainer,
                    scheme.secondary, scheme.secondaryContainer,
                    scheme.tertiary, scheme.surfaceVariant,
                ).forEach { c -> Box(Modifier.size(26.dp).clip(CircleShape).background(c)) }
            }
            Text(
                "摆渡键盘：中文直接搬到电脑。",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onBackground,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = { },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = scheme.primary,
                        contentColor = scheme.onPrimary,
                    ),
                    modifier = Modifier.semantics { contentDescription = "按钮样例，仅用于预览" },
                ) { Text("按钮样例") }
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = scheme.secondaryContainer,
                    contentColor = scheme.onSecondaryContainer,
                ) {
                    Text(
                        "容器样例",
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

/**
 * 键盘输入设置：输入方式 / 换行方式 / 按键间隔 / 特殊按键延迟 / 长度上限。
 *
 * 这些项都是「怎么把内容敲进电脑」的一部分，放在同一个分组里，避免原来
 * 「输入方式埋在测试里、节奏单独一组」的割裂。输入方式不放这里 —— 首页和诊断已有。
 */
@Composable
private fun KeyboardDetail(scope: CoroutineScope, snackbar: SnackbarHostState) {
    val ctx = LocalContext.current
    val settings = remember { AppContainer.get(ctx).settings }
    val keyDelay by settings.keyDelay.collectAsState(initial = Settings.DEFAULT_KEY_DELAY)
    val maxLen by settings.maxLen.collectAsState(initial = Settings.DEFAULT_MAX_LEN)
    val newlineMode by settings.newlineMode.collectAsState(initial = Settings.DEFAULT_NEWLINE_MODE)
    val specialDelay by settings.specialDelay.collectAsState(initial = Settings.DEFAULT_SPECIAL_DELAY)

    SectionCard("换行方式") {
        val nlLabel: (String) -> String = { k -> when (k) {
            "shift_enter" -> "Shift+回车"
            "ctrl_enter" -> "Ctrl+回车"
            "alt_enter" -> "Alt+回车"
            else -> "回车"
        } }
        val nlPick: (String) -> Unit = { k ->
            applySetting(scope, snackbar) {
                settings.setString("newline_mode", k)
                AppContainer.get(ctx).links.ensureConnected()
                    .setConfig("newline_mode", k).getOrThrow()
            }
        }
        Text("换行用什么键", style = MaterialTheme.typography.bodyLarge)
        ChoiceRow(
            label = "",
            options = listOf("enter", "shift_enter"),
            selected = newlineMode,
            optionLabel = nlLabel,
            onPick = nlPick,
        )
        ChoiceRow(
            label = "",
            options = listOf("ctrl_enter", "alt_enter"),
            selected = newlineMode,
            optionLabel = nlLabel,
            onPick = nlPick,
        )
        Text(
            "回车=发送的软件（微信/钉钉等）选 Shift+回车；Word/记事本等用回车即可。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    SectionCard("按键速度") {
        NumberRow(
            label = "按键间隔",
            value = keyDelay.toString(),
            unit = "毫秒",
            min = 0,
            max = 2000,
            desc = "每个字之间的停顿；太小会丢字，太大会变慢。",
        ) { v ->
            v.toIntOrNull()?.let {
                applySetting(scope, snackbar) {
                    settings.setInt("key_delay", it)
                    AppContainer.get(ctx).links.ensureConnected().setConfig("key_delay", it.toString()).getOrThrow()
                }
            }
        }
    }

    SectionCard("特殊按键延迟") {
        NumberRow(
            label = "特殊按键后等待",
            value = specialDelay.toString(),
            unit = "毫秒",
            min = 0,
            max = 2000,
            desc = "特殊键后停顿，太短可能丢键。",
        ) { v ->
            v.toIntOrNull()?.let {
                applySetting(scope, snackbar) {
                    settings.setInt("special_delay", it)
                    AppContainer.get(ctx).links.ensureConnected().setConfig("special_delay", it.toString()).getOrThrow()
                }
            }
        }
    }

    SectionCard("长度上限") {
        NumberRow(
            label = "内容长度上限",
            value = maxLen.toString(),
            unit = "字节",
            min = 1,
            max = 8192,
            desc = "单次发送上限，超出直接拒绝。",
        ) { v ->
            v.toIntOrNull()?.let {
                applySetting(scope, snackbar) {
                    settings.setInt("max_len", it)
                    AppContainer.get(ctx).links.ensureConnected().setConfig("max_len", it.toString()).getOrThrow()
                }
            }
        }
    }
}

@Composable
private fun DeviceDetail(scope: CoroutineScope, snackbar: SnackbarHostState) {
    val ctx = LocalContext.current
    val settings = remember { AppContainer.get(ctx).settings }
    val led by settings.led.collectAsState(initial = Settings.DEFAULT_LED)

    // BLE 连接（原「连接」Tab 2026-12-12 并入设置）
    val container = remember { AppContainer.get(ctx) }

    // ---- 访问密钥 / WiFi（2026-12-12 新增）----
    val ctrlKey by settings.ctrlKey.collectAsState(initial = "")
    val wifiSsid by settings.wifiSsid.collectAsState(initial = "")
    val wifiPass by settings.wifiPass.collectAsState(initial = "")
    val wifiEn by settings.wifiEn.collectAsState(initial = false)
    var keyInput by remember { mutableStateOf("") }
    var ssidInput by remember { mutableStateOf<String?>(null) }
    var passInput by remember { mutableStateOf<String?>(null) }
    var devIp by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        while (true) {
            devIp = (container.ble as? BleTransport)?.currentStatus()?.ip ?: devIp
            kotlinx.coroutines.delay(2000)
        }
    }

    SectionCard("状态灯") {
        NumberRow(
            label = "亮度",
            value = led.toString(),
            unit = "0–255",
            min = 0,
            max = 255,
            desc = "0 熄灭，255 最亮。灯色：暗红=USB 未识别，暗蓝=待连接，" +
                "暗青=已连上，亮琥珀=正在打字。",
        ) { v ->
            v.toIntOrNull()?.let {
                applySetting(scope, snackbar) {
                    settings.setInt("led", it)
                    AppContainer.get(ctx).links.ensureConnected().setConfig("led", it.toString()).getOrThrow()
                }
            }
        }
    }

    SectionCard("访问控制（密钥）") {
        // 设备侧真实状态（来自 STATUS.locked / authed），与本地密钥分开显示，
        // 避免「本地以为设了、其实设备没设」这种不一致。
        val devSt = (container.ble as? BleTransport)?.currentStatus()
        Text(
            buildString {
                append(if (ctrlKey.isEmpty()) "本地：未设密钥" else "本地：已设密钥")
                append("　设备：")
                append(
                    when {
                        devSt == null -> "未知（未连接）"
                        devSt.locked && devSt.authed -> "已上锁（已认证）"
                        devSt.locked -> "已上锁（未认证）"
                        else -> "未上锁"
                    }
                )
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            label = { Text("新密钥（设置或修改）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    val k = keyInput.trim()
                    if (k.isEmpty()) {
                        scope.launch { snackbar.showSnackbar("密钥不能为空") }
                    } else scope.launch {
                        // 🔴 设备已上锁时不能 setkey（固件要求先认证），此时输入的是「已有密钥」，
                        //    应做认证而不是设置；只有设备未上锁时才设置新密钥。
                        val r = runCatching {
                            // 确保已连接（原来直接拿 ble，未连接时 readStatusOnce 必然失败）
                            val t = container.links.ensureConnected()
                            val bt = t as? BleTransport ?: error("未连接设备")
                            bt.readStatusOnce()
                            val lockedNow = bt.currentStatus().locked
                            if (lockedNow) {
                                // 已上锁：用输入的密钥认证，正确即通过
                                bt.authWith(k).getOrThrow()
                            } else {
                                // 未上锁：设置新密钥，再认证
                                bt.sendCommand(JSONObject().put("c", "setkey").put("k", k).toString())
                                    .getOrThrow()
                                bt.authWith(k).getOrThrow()
                            }
                            settings.setString("ctrl_key", k)
                        }
                        keyInput = ""
                        snackbar.showSnackbar(
                            if (r.isSuccess) "密钥已生效，已连接"
                            else "失败：${r.exceptionOrNull()?.message ?: "请检查密钥是否正确"}")
                    }
                },
                modifier = Modifier.weight(1f),
            ) { Text("设置/修改") }
            Button(
                onClick = {
                    scope.launch {
                        val r = runCatching {
                            container.links.ensureConnected()
                                .sendCommand("""{"c":"delkey"}""").getOrThrow()
                            settings.setString("ctrl_key", "")
                        }
                        snackbar.showSnackbar(
                            if (r.isSuccess) "密钥已删除" else "删除失败：${r.exceptionOrNull()?.message}")
                    }
                },
                modifier = Modifier.weight(1f),
            ) { Text("删除密钥") }
        }
        Text(
            "忘记只能重刷(擦NVS)恢复。",
            style = MaterialTheme.typography.bodySmall,
        )
    }

    SectionCard("WiFi 网络") {
        Text(
            "给 ESP32 配网（仅配置/烧录）。",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
            value = ssidInput ?: wifiSsid,
            onValueChange = { ssidInput = it },
            label = { Text("WiFi 名称（SSID）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = passInput ?: wifiPass,
            onValueChange = { passInput = it },
            label = { Text("WiFi 密码") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("启用 WiFi", modifier = Modifier.weight(1f))
            Switch(
                checked = wifiEn,
                onCheckedChange = { v ->
                    scope.launch {
                        val r = runCatching {
                            settings.setBool("wifi_en", v)
                            container.links.ensureConnected()
                                .sendCommand(JSONObject().put("c", "wifi_en")
                                    .put("v", if (v) "1" else "0").toString()).getOrThrow()
                        }
                        snackbar.showSnackbar(
                            if (!r.isSuccess) "失败：${r.exceptionOrNull()?.message}"
                            else if (v) "WiFi 已开" else "WiFi 已关")
                    }
                },
            )
        }
        Button(
            onClick = {
                val ssid = (ssidInput ?: wifiSsid).trim()
                val pass = passInput ?: wifiPass
                if (ssid.isEmpty()) {
                    scope.launch { snackbar.showSnackbar("WiFi 名称不能为空") }
                } else scope.launch {
                    val r = runCatching {
                        ((container.ble as? BleTransport)?.provisionWifi(ssid, pass)
                            ?: Result.failure<Unit>(IllegalStateException("BLE 未就绪"))).getOrThrow()
                        settings.setString("wifi_ssid", ssid)
                        settings.setString("wifi_pass", pass)
                    }
                    snackbar.showSnackbar(
                        if (r.isSuccess) "已下发，设备正在连 WiFi" else "配网失败：${r.exceptionOrNull()?.message}")
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("保存并配网") }
        Text(
            "设备 IP：${if (devIp.isBlank() || devIp == "0.0.0.0") "未连上 / 未启用" else devIp}",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** 项目主页；「关于」页点这行会用浏览器打开，换仓库只改这一处。 */
private const val ProjectRepoUrl = "https://github.com/dmrasdby/KeyFerry"

/** 关于页：版本 + 目标机与功能边界 + 重置所有设置（「高级」并入此处）。 */
@Composable
private fun AboutDetail(scope: CoroutineScope, snackbar: SnackbarHostState) {
    val ctx = LocalContext.current
    val settings = remember { AppContainer.get(ctx).settings }
    var confirmReset by remember { mutableStateOf(false) }

    SectionCard("版本") {
        Text("KeyFerry v${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodyLarge)
        Text(
            ProjectRepoUrl,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.clickable {
                runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ProjectRepoUrl))) }
            },
        )
        Text(
            "目标机：Win8 以上（免驱 HID 键盘，无 U 盘）。\n" +
                "GBK/Unicode 用 Alt 码（Win11 新版记事本 Alt 码有 bug，建议经典 notepad.exe）；" +
                "VUC 用微软拼音（Win10/11 稳定，Win8 不确定）。",
            style = MaterialTheme.typography.bodySmall,
        )
    }

    SectionCard("重置所有设置") {
        Text(
            "恢复本机默认值。常用文本和日志不受影响。",
            style = MaterialTheme.typography.bodyMedium,
        )
        Button(
            onClick = { confirmReset = true },
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
            ),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("重置所有设置") }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("确认重置所有设置？") },
            text = {
                Text(
                    "所有设置会立刻恢复默认值，包括输入方式、换行方式、长度上限和按键间隔。" +
                        "这一步不能撤销；常用文本和日志不会被动。"
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmReset = false
                        scope.launch {
                            val r = runCatching { settings.resetToDefaults() }
                            runCatching { com.keyferry.app.backup.AutoBackup.reschedule(ctx) }
                            snackbar.showSnackbar(
                                if (r.isSuccess) "已恢复本机默认设置"
                                else "重置失败：${r.exceptionOrNull()?.message}"
                            )
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) { Text("重置") }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) { Text("取消") }
            },
        )
    }
}

/**
 * 诊断：「测试」框（输入方式 + 测试文本 + 发送按钮）+ 日志。
 * 输入方式在这里放一份，方便逐种方法各测一遍（与首页同源同一个 alt_enc）。
 */
@Composable
private fun DiagDetail(snackbar: SnackbarHostState, scope: CoroutineScope) {
    TestSection(snackbar, scope)
    LogDetail(snackbar, scope)
}

@Composable
private fun TestSection(snackbar: SnackbarHostState, scope: CoroutineScope) {
    val ctx = LocalContext.current
    val container = remember { AppContainer.get(ctx) }
    val altEncKey by container.settings.altEnc.collectAsState(initial = Settings.DEFAULT_ALT_ENC)
    val method = InputMethod.fromKey(altEncKey)
    // 显示即所发：与发送用同一份 forMethod 结果，等宽显示，不改动任何字符。
    val testText = remember(altEncKey) { TestSamples.forMethod(ctx, method) }

    var sending by remember { mutableStateOf(false) }
    var typing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            val bt = container.ble as? BleTransport
            if (bt != null) {
                runCatching { bt.readStatusOnce() }
                typing = bt.currentStatus().busy
            }
            delay(600)
        }
    }
    val active = sending || typing

    SectionCard("测试") {
        InputMethodDropdown(
            selected = method,
            modifier = Modifier.fillMaxWidth(),
            showLabel = true,
            onPick = { m ->
                scope.launch {
                    container.settings.setString("alt_enc", m.key)
                    val want = if (m == InputMethod.UDISK) "msc" else "cdc"
                    runCatching { container.links.ensureConnected().sendCommand("""{"c":"usb_mode","v":"$want"}""") }
                }
            },
        )
        Text(
            "显示即所发（当前：${method.label}）：",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            testText,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                if (typing) {
                    scope.launch {
                        runCatching { container.links.ensureConnected().sendCommand("""{"c":"cancel"}""") }
                        snackbar.showSnackbar("已请求停止输出")
                    }
                    return@Button
                }
                if (sending) return@Button
                sending = true
                scope.launch {
                    val outcome = ShareSender.send(ctx, testText)
                    sending = false
                    snackbar.showSnackbar(
                        when (outcome) {
                            is ShareSender.Outcome.Sent -> "已发送全部测试项（${method.label}）"
                            is ShareSender.Outcome.Rejected -> "被拒绝：${outcome.reason}"
                            is ShareSender.Outcome.Failed -> "失败：${outcome.reason}"
                        }
                    )
                }
            },
            enabled = !sending,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(if (active) "发送中（点击停止）" else "写入全部测试项并发送") }
    }
}
