package com.keyferry.app

import android.Manifest
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.keyferry.app.backup.AutoBackup
import com.keyferry.app.data.Settings as AppSettings
import com.keyferry.app.ui.navigation.AppNav
import com.keyferry.app.ui.theme.KeyFerryPalette
import com.keyferry.app.ui.theme.KeyFerryTheme
import com.keyferry.app.ui.theme.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var permissionsGranted by mutableStateOf(false)
    private var reduceMotion by mutableStateOf(false)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            permissionsGranted = result.values.all { it }
        }

    private var motionObserver: ContentObserver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // edge-to-edge：系统栏透明，内容侧自己用 insets padding 避开
        WindowCompat.setDecorFitsSystemWindows(window, false)
        checkAndRequestPermissions()

        // 「减少动态效果」改成 ContentObserver 响应式，运行中改系统设置也能生效
        reduceMotion = systemReduceMotion()
        motionObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { reduceMotion = systemReduceMotion() }
        }.also {
            contentResolver.registerContentObserver(
                Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, it
            )
        }

        setContent {
            // 🔴 主题三项在这里从 DataStore 收集，而不是在 KeyFerryTheme 里读一次：
            // 设置页改完 → DataStore 发新值 → 这里重组 → 整棵树换色，不用重启。
            val context = LocalContext.current
            val settings = remember { AppContainer.get(context).settings }
            val paletteKey by settings.themePalette.collectAsState(initial = AppSettings.DEFAULT_THEME_PALETTE)
            val modeKey by settings.themeMode.collectAsState(initial = AppSettings.DEFAULT_THEME_MODE)
            val dynamicColor by settings.themeDynamic.collectAsState(initial = AppSettings.DEFAULT_THEME_DYNAMIC)
            // 系统深浅单独取一次：用户选「始终浅色/深色」时它只是输入，不是结果。
            val systemDark = isSystemInDarkTheme()
            val darkTheme = ThemeMode.fromKey(modeKey).isDark(systemDark)

            KeyFerryTheme(
                palette = KeyFerryPalette.fromKey(paletteKey),
                darkTheme = darkTheme,
                dynamicColor = dynamicColor,
            ) {
                // 🔴 状态栏/导航栏图标要跟「最终深浅」走，不能再用 isSystemInDarkTheme()：
                // 系统深色 + 用户选「始终浅色」时，按系统判断会把白图标压在浅背景上。
                val view = LocalView.current
                DisposableEffect(darkTheme) {
                    WindowInsetsControllerCompat(window, view).apply {
                        isAppearanceLightStatusBars = !darkTheme
                        isAppearanceLightNavigationBars = !darkTheme
                    }
                    onDispose { }
                }
                Surface(Modifier.fillMaxSize()) {
                    AppNav(
                        permissionsGranted = permissionsGranted,
                        onRequestPermissions = { checkAndRequestPermissions() },
                        reduceMotion = reduceMotion,
                    )
                }
            }
        }
    }

    /** 从系统设置页授权回来要自动刷新，不能只在 onCreate 检查一次 */
    override fun onResume() {
        super.onResume()
        checkAndRequestPermissions()
        // 自动备份：回前台时补跑到期任务并校正闹钟（不阻塞界面）。
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { AutoBackup.onAppForeground(applicationContext) }
        }
    }

    private fun systemReduceMotion(): Boolean =
        Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

    private fun requiredPermissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()

    private fun checkAndRequestPermissions() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            permissionsGranted = true
        } else {
            permissionsGranted = false
            // onResume 也会走到这里；只在 onCreate 首次主动弹，之后交给引导页按钮，
            // 避免用户每次切回来都被系统权限框打断
            if (!permissionPromptShown) {
                permissionPromptShown = true
                permissionLauncher.launch(missing.toTypedArray())
            }
        }
    }

    private var permissionPromptShown = false

    override fun onDestroy() {
        motionObserver?.let { contentResolver.unregisterContentObserver(it) }
        motionObserver = null
        super.onDestroy()
    }
}
