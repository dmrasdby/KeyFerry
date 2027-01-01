package com.keyferry.app.ui.component

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

/**
 * 密码输入框：默认掩码。仅 [canReveal] 为 true（首次输入、尚未保存）时显示眼睛按钮，
 * 可切换本次输入明文；保存完成后传 false，按钮消失并强制掩码。
 * 图标自绘，不依赖 material-icons-extended（项目离线构建只用 icons-core）。
 */
@Composable
fun PasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    canReveal: Boolean = true,
) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(canReveal) {
        if (!canReveal) visible = false
    }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        visualTransformation =
            if (canReveal && visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = if (canReveal) {
            {
                IconButton(onClick = { visible = !visible }) {
                    Icon(
                        imageVector = if (visible) EyeOffIcon else EyeIcon,
                        contentDescription = if (visible) "隐藏密码" else "显示密码",
                    )
                }
            }
        } else null,
        modifier = modifier.fillMaxWidth(),
    )
}

private val EyeIcon: ImageVector = ImageVector.Builder(
    name = "Eye",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    path(
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.8f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ) {
        moveTo(1.8f, 12f)
        curveTo(4.4f, 7.4f, 7.9f, 5.2f, 12f, 5.2f)
        curveTo(16.1f, 5.2f, 19.6f, 7.4f, 22.2f, 12f)
        curveTo(19.6f, 16.6f, 16.1f, 18.8f, 12f, 18.8f)
        curveTo(7.9f, 18.8f, 4.4f, 16.6f, 1.8f, 12f)
        close()
        moveTo(15f, 12f)
        curveTo(15f, 13.66f, 13.66f, 15f, 12f, 15f)
        curveTo(10.34f, 15f, 9f, 13.66f, 9f, 12f)
        curveTo(9f, 10.34f, 10.34f, 9f, 12f, 9f)
        curveTo(13.66f, 9f, 15f, 10.34f, 15f, 12f)
        close()
    }
}.build()

private val EyeOffIcon: ImageVector = ImageVector.Builder(
    name = "EyeOff",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    path(
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.8f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ) {
        moveTo(1.8f, 12f)
        curveTo(4.4f, 7.4f, 7.9f, 5.2f, 12f, 5.2f)
        curveTo(16.1f, 5.2f, 19.6f, 7.4f, 22.2f, 12f)
        curveTo(19.6f, 16.6f, 16.1f, 18.8f, 12f, 18.8f)
        curveTo(7.9f, 18.8f, 4.4f, 16.6f, 1.8f, 12f)
        close()
        moveTo(15f, 12f)
        curveTo(15f, 13.66f, 13.66f, 15f, 12f, 15f)
        curveTo(10.34f, 15f, 9f, 13.66f, 9f, 12f)
        curveTo(9f, 10.34f, 10.34f, 9f, 12f, 9f)
        curveTo(13.66f, 9f, 15f, 10.34f, 15f, 12f)
        close()
        moveTo(3.2f, 3.2f)
        lineTo(20.8f, 20.8f)
    }
}.build()
