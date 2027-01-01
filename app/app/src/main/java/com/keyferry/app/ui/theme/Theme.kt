package com.keyferry.app.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** 大圆角与强调形状：Material 3 Expressive 观感，但只用稳定 Shapes API。 */
val KeyFerryShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(16.dp),
    medium = RoundedCornerShape(24.dp),
    large = RoundedCornerShape(32.dp),
)



/**
 * 应用主题：配色方案、深浅、是否跟随壁纸都由调用方传进来。
 *
 * 🔴 三个参数都不带默认值来源的「魔法」：MainActivity 从 DataStore 收集后传下来，
 * 所以设置页一改就重组、不需要重启 —— 这是主题实时切换的唯一通路。
 * 这里保留默认值只是为了预览/测试能直接调用。
 *
 * 动态配色优先于配色方案：系统给的是一整套完整配色，没法只借它的主色再套
 * 我们自己的容器色，硬叠只会得到半系统半品牌的杂色。要壁纸取色就整套用它，
 * 所以设置页在开启时会明确写「配色方案不生效」。
 */
@Composable
fun KeyFerryTheme(
    palette: KeyFerryPalette = KeyFerryPalette.BRAND,
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val colorScheme = when {
        // 低版本没有 dynamicLightColorScheme 的可用实现，先判版本再调，
        // 不能只靠 dynamicColor 开关 —— 开关的值是从 DataStore 读的，
        // 换机恢复数据时可能带着 true 落到 Android 11 上。
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        else -> palette.scheme(darkTheme)
    }
    MaterialTheme(
        colorScheme = colorScheme,
        typography = KeyFerryTypography,
        shapes = KeyFerryShapes,
        content = content,
    )
}
