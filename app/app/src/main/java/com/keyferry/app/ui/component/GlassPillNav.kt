package com.keyferry.app.ui.component

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 药丸形液态玻璃导航栏（oil-ui 方向：安静的玻璃工具）。
 *
 * v0.9.3 修复（真机审查 P1）：
 * - Compose 原生没有 backdrop blur（graphicsLayer 的 RenderEffect 会把胶囊自身
 *   连图标文字一起糊掉，不是背景模糊），故按评审的降级方案：冷调高对比
 *   磨砂渐变 + 顶部高光描边 + 投影 + 与底色拉开明度差的滑块
 * - 玻璃底色改成与页面 Surface 有明度差的冷调，浅色主题下不再白叠白
 * - 显式 contentAlignment = TopStart、Row.fillMaxHeight()，修复滑块与图标错位
 * - 标签 12.sp + maxLines=1，窄屏大字不再折行冲破胶囊
 * - 滑块与底色拉开明度差，选中态边界清楚
 */
@Composable
fun GlassPillNav(
    items: List<NavItem>,
    selected: Int,
    onSelect: (Int) -> Unit,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier,
) {
    val shape = CircleShape
    val cs = MaterialTheme.colorScheme
    val isDark = cs.background.luminance() < 0.5f

    // 🔴 颜色全部取自 MaterialTheme.colorScheme（2026-12-11 修「Tab 栏不跟主题配色」）。
    //    之前这里写死了一套靛蓝（#4C5AA0 / #B9C6F0 等），
    //    设置里换配色方案、开壁纸取色，药丸都还是那块靛蓝，与页面格格不入。
    //
    //    现在：
    //      玻璃底 = surfaceContainer（调色板把它设成 surfaceVariant，卡片同色）
    //      描边   = outlineVariant（主题的轮廓色，深浅都成立）
    //      滑块   = primaryContainer（跟随主色）
    //      选中字 = onPrimaryContainer，未选中 = onSurfaceVariant
    //    动态取色（壁纸）时这套角色同样被系统填满，所以两种模式都对。

    val glassFill = Brush.verticalGradient(
        listOf(
            cs.surfaceContainer.copy(alpha = 0.94f),
            cs.surfaceContainerHigh.copy(alpha = 0.97f),
        )
    )
    // 顶部亮、底部淡的描边，做出玻璃边缘的高光感
    val rim = Brush.verticalGradient(
        listOf(
            cs.outlineVariant.copy(alpha = if (isDark) 0.60f else 0.95f),
            cs.outlineVariant.copy(alpha = if (isDark) 0.25f else 0.45f),
        )
    )
    val sliderFill = Brush.verticalGradient(
        listOf(
            cs.primaryContainer,
            cs.primaryContainer.copy(alpha = 0.88f),
        )
    )
    val activeTone = cs.onPrimaryContainer
    val idleTone = cs.onSurfaceVariant

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth(0.78f)   // 左右收窄（紧凑），不改高度
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .height(64.dp)
            .shadow(
                elevation = 16.dp,
                shape = shape,
                ambientColor = cs.scrim.copy(alpha = 0.20f),
                spotColor = cs.scrim.copy(alpha = 0.26f),
            )
            .clip(shape)
            .background(glassFill)
            .border(width = 1.dp, brush = rim, shape = shape),
        contentAlignment = Alignment.TopStart,
    ) {
        val cellWidth = maxWidth / items.size
        val indicatorX by animateDpAsState(
            targetValue = cellWidth * selected,
            animationSpec = if (reduceMotion) snap()
            else spring(dampingRatio = 0.86f, stiffness = 340f),
            label = "pill_indicator",
        )

        // 单块连续滑动的选中底板
        Box(
            Modifier
                .offset(x = indicatorX)
                .width(cellWidth)
                .fillMaxHeight()
                .padding(horizontal = 8.dp, vertical = 7.dp)
                .clip(CircleShape)
                .background(sliderFill)
                .border(0.6.dp, cs.onPrimaryContainer.copy(alpha = 0.12f), CircleShape)
        )

        Row(
            Modifier.fillMaxWidth().fillMaxHeight(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items.forEachIndexed { i, item ->
                val interaction = remember { MutableInteractionSource() }
                val pressed by interaction.collectIsPressedAsState()
                val scale by animateFloatAsState(
                    targetValue = if (pressed && !reduceMotion) 0.96f else 1f,
                    animationSpec = if (reduceMotion) snap()
                    else spring(dampingRatio = 0.85f, stiffness = 390f),
                    label = "nav_press",
                )
                val active = i == selected
                val tone = if (active) activeTone else idleTone

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(shape)
                        .clickable(interactionSource = interaction, indication = null) {
                            onSelect(i)
                        }
                        .semantics { contentDescription = item.label }
                        .graphicsLayer { scaleX = scale; scaleY = scale },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = null,
                        tint = tone,
                        // 图标整体下移 1.5dp：Column 垂直居中时，
                        // 文字的行高比字形高，视觉重心偏下，
                        // 图标看起来就「偏上」。只挪图标，文字位置不动。
                        // offset 放在 size 外层：语义是「整个 22dp 盒子下移」，
                        // 不会出现内容画出自身布局边界。
                        // 3dp 是与 12.sp 标签行高实测配出来的补偿值 ——
                        // Column 垂直居中时，文字行盒比字形高、重心偏下，
                        // 不补这一下图标看起来就「偏上」。改字号要跟着调。
                        modifier = Modifier.offset(y = 3.dp).size(22.dp),
                    )
                    Text(
                        item.label,
                        fontSize = 12.sp,
                        maxLines = 1,
                        textAlign = TextAlign.Center,
                        color = tone,
                    )
                }
            }
        }
    }
}

private fun Color.luminance(): Float =
    0.2126f * red + 0.7152f * green + 0.0722f * blue

data class NavItem(val label: String, val icon: ImageVector)
