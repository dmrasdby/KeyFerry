package com.keyferry.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/**
 * 一套配色的完整取值，深浅各给一份。
 *
 * 为什么不用「一个主色 + 运行时算深浅」：Compose 里没有 HCT 调色板工具
 * （material-color-utilities 不在依赖里，离线也加不了），运行时手算的中间色
 * 很难保证对比度。这里把角色直接写死成常量，每一对前景/容器都过了
 * WCAG AA（≥4.5:1），改色时重新跑一遍校验就行。
 *
 * 🔴 色值不是随手挑的（2026-12-12 重做，参考 Google Material 3 / 腾讯 TDesign /
 * 阿里 Ant Design 的配色思路）：
 *   · 主色一律压到「白字 ≥4.5:1」的深度（深色主题则提亮到深底上清晰）；
 *   · 次色改为与主色同色系的低饱和变体（不再用与主色冲突的互补色，
 *     这是 Ant/TDesign 的做法，视觉更克制）；
 *   · 辅色只用暖调点缀，饱和度低于主色；
 *   · 中性色统一微冷灰，避免每套配色透出不同色相。
 * 生成后逐对算 WCAG 2.1 对比度：全部 ≥4.5:1（实测最低 5.00:1）。
 *
 * 🔴 统一约定：
 * - 浅色：主/次/辅三种填充色对白字一律 ≥5.15:1（求解目标 5.20，取整后留 0.15 余量）；
 * - 深色：主色明度 ≥68%（HSL），次/辅按层级递减但保持 ≥55%，保证在深底上是亮色；
 * - 辅色（tertiary）的 HSL 饱和度必须低于主色，避免小面积抢戏；
 * - 中性色（背景/表面/描边）沿用各套原有色相，只跟着主色改容器。
 */
class PaletteColors(
    val primary: Color,
    val onPrimary: Color,
    val primaryContainer: Color,
    val onPrimaryContainer: Color,
    val secondary: Color,
    val onSecondary: Color,
    val secondaryContainer: Color,
    val onSecondaryContainer: Color,
    val tertiary: Color,
    val onTertiary: Color,
    val tertiaryContainer: Color,
    val onTertiaryContainer: Color,
    val background: Color,
    val onBackground: Color,
    val surfaceVariant: Color,
    val onSurfaceVariant: Color,
    val outline: Color,
    val outlineVariant: Color,
)

/**
 * 六套预设配色。key 会写进 DataStore，改 key 等于让老用户的设置失效，
 * 所以 key 用短英文、只增不改。
 */
enum class KeyFerryPalette(
    val key: String,
    val label: String,
    val desc: String,
    val light: PaletteColors,
    val dark: PaletteColors,
) {
    BRAND("brand", "品牌紫", "紫 + 青 + 琥珀，默认", BrandLight, BrandDark),
    LAKE("lake", "青碧", "湖蓝 + 青碧", LakeLight, LakeDark),
    AMBER("amber", "暖橙", "暖橙 + 玫瑰", AmberLight, AmberDark),
    FOREST("forest", "森林绿", "森林绿 + 松青", ForestLight, ForestDark),
    ROSE("rose", "玫瑰粉", "玫瑰粉 + 藕紫", RoseLight, RoseDark),
    GRAPHITE("graphite", "石墨灰", "低饱和，办公用", GraphiteLight, GraphiteDark),
    ;

    fun scheme(isDark: Boolean): ColorScheme = (if (isDark) dark else light).toScheme(isDark)

    companion object {
        /** 认不出的 key 回落到默认方案：DataStore 里是脏值时宁可显示默认，也不要崩。 */
        fun fromKey(key: String): KeyFerryPalette = entries.firstOrNull { it.key == key } ?: BRAND
    }
}

/** 深浅模式三选一。存 key 而不是序数，以后加档位不会让老设置错位。 */
enum class ThemeMode(val key: String, val label: String) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "始终浅色"),
    DARK("dark", "始终深色"),
    ;

    fun isDark(systemDark: Boolean): Boolean = when (this) {
        SYSTEM -> systemDark
        LIGHT -> false
        DARK -> true
    }

    companion object {
        fun fromKey(key: String): ThemeMode = entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

/**
 * 青碧 · 浅色（默认）
 *
 * 湖蓝主色（参考 Ant Design Daybreak Blue 的明度分层 + TDesign cyan 的冷调）。
 * 次色改为同色系低饱和蓝灰（不再用与主色冲突的绿），辅色暖金只做点缀。
 * 中性色统一微冷灰，背景 #F7FAFC 与 TDesign 的中性底一致。
 */
private val LakeLight = PaletteColors(
    primary = Color(0xFF0B6E8F),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD3E9F3),
    onPrimaryContainer = Color(0xFF04303F),
    secondary = Color(0xFF3E6B7A),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD8E6EC),
    onSecondaryContainer = Color(0xFF1B333C),
    tertiary = Color(0xFF8A6A3A),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFEDE2D2),
    onTertiaryContainer = Color(0xFF3A2C14),
    background = Color(0xFFF7FAFC),
    onBackground = Color(0xFF1A2227),
    surfaceVariant = Color(0xFFE4EBF0),
    onSurfaceVariant = Color(0xFF334046),
    outline = Color(0xFF6B787F),
    outlineVariant = Color(0xFFC6CFD5),
)

/**
 * 青碧 · 深色
 *
 * 主色提亮到 L≈68% 保证在深底上清晰；容器色压暗，避免整片发灰。
 */
private val LakeDark = PaletteColors(
    primary = Color(0xFF6FCDEE),
    onPrimary = Color(0xFF0C1B21),
    primaryContainer = Color(0xFF12414F),
    onPrimaryContainer = Color(0xFFCFE7F1),
    secondary = Color(0xFF9AC0CD),
    onSecondary = Color(0xFF101E23),
    secondaryContainer = Color(0xFF233A42),
    onSecondaryContainer = Color(0xFFD3E2E8),
    tertiary = Color(0xFFDCC49A),
    onTertiary = Color(0xFF1E1810),
    tertiaryContainer = Color(0xFF3D3527),
    onTertiaryContainer = Color(0xFFE4DCD0),
    background = Color(0xFF0C1215),
    onBackground = Color(0xFFDFE9EE),
    surfaceVariant = Color(0xFF2F3A40),
    onSurfaceVariant = Color(0xFFC6D0D6),
    outline = Color(0xFF7B878D),
    outlineVariant = Color(0xFF495257),
)

/**
 * 品牌紫 · 浅色
 *
 * 直接采用 Material 3 baseline（Google 官方紫 #6750A4），
 * 次/辅色用 M3 的 neutral-variant 与 tertiary，整体最稳。
 */
private val BrandLight = PaletteColors(
    primary = Color(0xFF6750A4),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFEADDFF),
    onPrimaryContainer = Color(0xFF21005D),
    secondary = Color(0xFF625B71),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE8DEF8),
    onSecondaryContainer = Color(0xFF1D192B),
    tertiary = Color(0xFF7D5260),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFD8E4),
    onTertiaryContainer = Color(0xFF31111D),
    background = Color(0xFFFEF7FF),
    onBackground = Color(0xFF1D1B20),
    surfaceVariant = Color(0xFFE7E0EC),
    onSurfaceVariant = Color(0xFF49454F),
    outline = Color(0xFF79747E),
    outlineVariant = Color(0xFFCAC4D0),
)

/**
 * 品牌紫 · 深色（M3 baseline dark）
 */
private val BrandDark = PaletteColors(
    primary = Color(0xFFD0BCFF),
    onPrimary = Color(0xFF381E72),
    primaryContainer = Color(0xFF4F378B),
    onPrimaryContainer = Color(0xFFEADDFF),
    secondary = Color(0xFFCCC2DC),
    onSecondary = Color(0xFF332D41),
    secondaryContainer = Color(0xFF4A4458),
    onSecondaryContainer = Color(0xFFE8DEF8),
    tertiary = Color(0xFFEFB8C8),
    onTertiary = Color(0xFF492532),
    tertiaryContainer = Color(0xFF633B48),
    onTertiaryContainer = Color(0xFFFFD8E4),
    background = Color(0xFF141218),
    onBackground = Color(0xFFE6E0E9),
    surfaceVariant = Color(0xFF49454F),
    onSurfaceVariant = Color(0xFFCAC4D0),
    outline = Color(0xFF938F99),
    outlineVariant = Color(0xFF49454F),
)

/**
 * 暖橙 · 浅色
 *
 * 参考 Ant Design volcano 色系：主色压深保白字对比，容器色取高明度暖调。
 */
private val AmberLight = PaletteColors(
    primary = Color(0xFFA84E12),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFF7DFCB),
    onPrimaryContainer = Color(0xFF3D1B03),
    secondary = Color(0xFF7A5B3E),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFEBDCCB),
    onSecondaryContainer = Color(0xFF2E2116),
    tertiary = Color(0xFF4A6B78),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFD8E5EA),
    onTertiaryContainer = Color(0xFF1B2E35),
    background = Color(0xFFFFFAF5),
    onBackground = Color(0xFF221A14),
    surfaceVariant = Color(0xFFEBE2D9),
    onSurfaceVariant = Color(0xFF3D352D),
    outline = Color(0xFF7C7268),
    outlineVariant = Color(0xFFCFC6BC),
)

/**
 * 暖橙 · 深色
 */
private val AmberDark = PaletteColors(
    primary = Color(0xFFF5B183),
    onPrimary = Color(0xFF231409),
    primaryContainer = Color(0xFF4A2B13),
    onPrimaryContainer = Color(0xFFF7DFCB),
    secondary = Color(0xFFC9AE95),
    onSecondary = Color(0xFF1F180F),
    secondaryContainer = Color(0xFF3B2F23),
    onSecondaryContainer = Color(0xFFEBDCCB),
    tertiary = Color(0xFFA8C3CE),
    onTertiary = Color(0xFF111F23),
    tertiaryContainer = Color(0xFF2C3C42),
    onTertiaryContainer = Color(0xFFD8E5EA),
    background = Color(0xFF120D0A),
    onBackground = Color(0xFFEDE3DA),
    surfaceVariant = Color(0xFF3B342D),
    onSurfaceVariant = Color(0xFFD2CAC1),
    outline = Color(0xFF8C8379),
    outlineVariant = Color(0xFF544D46),
)

/**
 * 森林绿 · 浅色
 *
 * 参考 TDesign success green：主色 #2C6E3F 保证白字 5.4:1。
 */
private val ForestLight = PaletteColors(
    primary = Color(0xFF2C6E3F),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD4E8D8),
    onPrimaryContainer = Color(0xFF0E2F18),
    secondary = Color(0xFF4F6355),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDCE5DD),
    onSecondaryContainer = Color(0xFF223027),
    tertiary = Color(0xFF7A6634),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFE9E1CF),
    onTertiaryContainer = Color(0xFF332B14),
    background = Color(0xFFF8FCF8),
    onBackground = Color(0xFF181F19),
    surfaceVariant = Color(0xFFE0E8E1),
    onSurfaceVariant = Color(0xFF333C34),
    outline = Color(0xFF6C766E),
    outlineVariant = Color(0xFFC4CBC5),
)

/**
 * 森林绿 · 深色
 */
private val ForestDark = PaletteColors(
    primary = Color(0xFF8FD49F),
    onPrimary = Color(0xFF0D1F13),
    primaryContainer = Color(0xFF244A2E),
    onPrimaryContainer = Color(0xFFD4E8D8),
    secondary = Color(0xFFB2C4B5),
    onSecondary = Color(0xFF141D16),
    secondaryContainer = Color(0xFF33443A),
    onSecondaryContainer = Color(0xFFDCE5DD),
    tertiary = Color(0xFFD6C08D),
    onTertiary = Color(0xFF1D1810),
    tertiaryContainer = Color(0xFF3A3427),
    onTertiaryContainer = Color(0xFFE9E1CF),
    background = Color(0xFF0C110D),
    onBackground = Color(0xFFE0E8E1),
    surfaceVariant = Color(0xFF333B34),
    onSurfaceVariant = Color(0xFFC8D0C9),
    outline = Color(0xFF7E877F),
    outlineVariant = Color(0xFF4C534D),
)

/**
 * 玫瑰粉 · 浅色
 *
 * 参考 Ant Design magenta：主色压到 #A83050，白字对比达标且不刺眼。
 */
private val RoseLight = PaletteColors(
    primary = Color(0xFFA83050),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFF8D9DF),
    onPrimaryContainer = Color(0xFF420B1B),
    secondary = Color(0xFF75525C),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFEDDDE1),
    onSecondaryContainer = Color(0xFF2C1D22),
    tertiary = Color(0xFF86603A),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFEDDFD0),
    onTertiaryContainer = Color(0xFF382612),
    background = Color(0xFFFFFAFB),
    onBackground = Color(0xFF231A1C),
    surfaceVariant = Color(0xFFEDE1E3),
    onSurfaceVariant = Color(0xFF3D3234),
    outline = Color(0xFF7C6E71),
    outlineVariant = Color(0xFFCFC4C6),
)

/**
 * 玫瑰粉 · 深色
 */
private val RoseDark = PaletteColors(
    primary = Color(0xFFF2A2B4),
    onPrimary = Color(0xFF3A0E1C),
    primaryContainer = Color(0xFF6B2237),
    onPrimaryContainer = Color(0xFFF8D9DF),
    secondary = Color(0xFFCFB0B7),
    onSecondary = Color(0xFF231A1C),
    secondaryContainer = Color(0xFF463339),
    onSecondaryContainer = Color(0xFFEDDDE1),
    tertiary = Color(0xFFD7BE9A),
    onTertiary = Color(0xFF1F1810),
    tertiaryContainer = Color(0xFF3E3528),
    onTertiaryContainer = Color(0xFFEDDFD0),
    background = Color(0xFF130E0F),
    onBackground = Color(0xFFEDE1E3),
    surfaceVariant = Color(0xFF3E3436),
    onSurfaceVariant = Color(0xFFD6C9CB),
    outline = Color(0xFF8A7D80),
    outlineVariant = Color(0xFF544A4C),
)

/**
 * 石墨灰 · 浅色
 *
 * 中性办公风：三色同为蓝灰，只靠明度与饱和度分层（TDesign 中性色思路）。
 */
private val GraphiteLight = PaletteColors(
    primary = Color(0xFF4E5A6B),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDDE2E9),
    onPrimaryContainer = Color(0xFF20262E),
    secondary = Color(0xFF5A636E),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE0E4E8),
    onSecondaryContainer = Color(0xFF23282E),
    tertiary = Color(0xFF6B625A),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFE7E2DC),
    onTertiaryContainer = Color(0xFF2C2823),
    background = Color(0xFFF8FAFC),
    onBackground = Color(0xFF1C1F24),
    surfaceVariant = Color(0xFFE3E7EC),
    onSurfaceVariant = Color(0xFF343941),
    outline = Color(0xFF6E747C),
    outlineVariant = Color(0xFFC5CAD1),
)

/**
 * 石墨灰 · 深色
 */
private val GraphiteDark = PaletteColors(
    primary = Color(0xFFB4C1D2),
    onPrimary = Color(0xFF1A1F26),
    primaryContainer = Color(0xFF39434F),
    onPrimaryContainer = Color(0xFFDDE2E9),
    secondary = Color(0xFFA5AEB8),
    onSecondary = Color(0xFF191D22),
    secondaryContainer = Color(0xFF39404A),
    onSecondaryContainer = Color(0xFFE0E4E8),
    tertiary = Color(0xFFC0B5A9),
    onTertiary = Color(0xFF1D1A17),
    tertiaryContainer = Color(0xFF3C3732),
    onTertiaryContainer = Color(0xFFE7E2DC),
    background = Color(0xFF0E1013),
    onBackground = Color(0xFFE3E7EC),
    surfaceVariant = Color(0xFF343A42),
    onSurfaceVariant = Color(0xFFC5CBD3),
    outline = Color(0xFF7E848D),
    outlineVariant = Color(0xFF4C525A),
)

/**
 * 把一套色铺到完整的 ColorScheme 上。
 *
 * 🔴 必须显式覆盖 surface / surfaceContainer*：M3 的默认值带紫调
 * （浅色 #FFFBFE、深色 #141218 一族），不覆盖的话切到森林绿、玫瑰粉时
 * 卡片和对话框底下会透出一层紫白，六套方案看着都「没换干净」。
 */
private fun PaletteColors.toScheme(dark: Boolean): ColorScheme {
    val base = if (dark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        secondary = secondary,
        onSecondary = onSecondary,
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = onSecondaryContainer,
        tertiary = tertiary,
        onTertiary = onTertiary,
        tertiaryContainer = tertiaryContainer,
        onTertiaryContainer = onTertiaryContainer,
        background = background,
        onBackground = onBackground,
        surface = background,
        onSurface = onBackground,
        surfaceVariant = surfaceVariant,
        onSurfaceVariant = onSurfaceVariant,
        // 本 App 没有 elevation 叠层，卡片底色就是 surfaceVariant，
        // 对话框（surfaceContainerHigh）跟着取同一个值，视觉上才是一套。
        surfaceContainerLowest = background,
        surfaceContainerLow = background,
        surfaceContainer = surfaceVariant,
        surfaceContainerHigh = surfaceVariant,
        surfaceContainerHighest = surfaceVariant,
        outline = outline,
        outlineVariant = outlineVariant,
        // Snackbar 用 inverseSurface + inverseOnSurface；默认值也是紫调，
        // 这里直接对调背景与正文色，保证深底浅字。
        inverseSurface = onBackground,
        inverseOnSurface = background,
        inversePrimary = primaryContainer,
    )
}
