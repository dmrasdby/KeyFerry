package com.keyferry.app

import android.content.Context
import com.keyferry.app.encode.InputMethod

/**
 * 内置测试文本（按输入方式各一份，三者都"显示即所发"）：
 *   · keyferry_test_gbk.txt     GBK 可表示的半角/中文（不含 ♥、€、BMP 外、emoji）
 *   · keyferry_test.txt         UNICODE 用半角通用（尾部在代码里追加生僻/emoji）
 *   · keyferry_test_vuc.txt     纯中文/全角（VUC：微软拼音 vuc 只对非 ASCII 有效）
 *
 * 读取只在点「测试」按钮时发生一次；正文只经发送链路，绝不进日志。
 */
object TestSamples {

    // UNICODE 在通用文本后追加「生僻/BMP外」「emoji」两类（RichEdit 系程序可能正确，记事本通常不对，正是要观察的）。
    private const val UNICODE_TAIL =
        "16 生僻/BMP外 龘 𠮷 㐀\n" +
            "17 emoji 😀 👍 🎉\n" +
            "===== 结束 ====="

    private fun load(context: Context, resId: Int): String =
        context.resources.openRawResource(resId).use {
            it.readBytes().toString(Charsets.UTF_8)
        }.trimEnd('\n')

    fun forMethod(context: Context, method: InputMethod): String = when (method) {
        // GBK：专用 GBK 可表示文本（自带【结束】/无 BMP 外字符，避免出现 ?）。
        InputMethod.GBK -> load(context, R.raw.keyferry_test_gbk)
        // VUC：纯中文/全角（自带【结束】）。
        InputMethod.VUC -> load(context, R.raw.keyferry_test_vuc)
        // UNICODE：半角通用 + 生僻/emoji 尾巴。
        InputMethod.UNICODE -> load(context, R.raw.keyferry_test) + "\n" + UNICODE_TAIL
        // SCRIPT：脚本模式整段粘贴，用通用文本即可（含中文/英文/换行）。
        InputMethod.SCRIPT -> load(context, R.raw.keyferry_test)
        // UDISK：U盘模式写 KF.txt，同样用通用文本。
        InputMethod.UDISK -> load(context, R.raw.keyferry_test)
    }
}
