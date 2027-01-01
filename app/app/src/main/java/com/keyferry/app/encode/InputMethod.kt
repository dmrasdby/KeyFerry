package com.keyferry.app.encode

/**
 * 两种脚本输入方式 + 三种「直接输入」方式，顺序：脚本串口、脚本U盘、GBK、Unicode、VUC。
 *
 * 🔴 为什么把原来的四档（CMD安装/CMD盘符/Helper运行 + 直接输入）收敛成三种：
 *    那三档「敲命令 → 写 U 盘 → 剪贴板粘贴」的摆渡方案已按用户要求整体删除，
 *    现在设备只做一件事——把 App 编码好的 ASCII 指令流逐字敲进电脑。
 *    区别只在「非 ASCII 字符怎么变成按键」，也就是本枚举的三种方法：
 *
 *      GBK     ：Alt + 小键盘十进制码，按目标机系统代码页 GBK(936) 解释。
 *      VUC     ：微软拼音 `vuc` + 十六进制码点 + 空格 上屏（免 Alt、免小键盘）。
 *      UNICODE ：Alt + 小键盘十进制码，按 Unicode 码点解释。
 *
 * 三者编码结果都是纯 ASCII，最终走同一个固件模板 `W400|{payload_direct}`。
 *
 * 🔴 IME 前提相反（这是没法合并成一种的根本原因）：
 *      · GBK / UNICODE 走 Alt 码 → 目标机须切到**英文输入法**。
 *      · VUC 走微软拼音 → 目标机须是**中文态 + 全拼 + V 模式开启**。
 */
enum class InputMethod(
    /** 存进 alt_enc 键的值（沿用旧键，兼容已有配置：gbk/ucs 老值照常识别）。 */
    val key: String,
    /** 显示名。 */
    val label: String,
    /** 一句话说明前提。 */
    val hint: String,
) {
    SCRIPT("script", "脚本串口", "电脑运行 KF-COM.BAT；整段粘贴最快"),
    UDISK("udisk", "脚本U盘", "电脑运行 KF-UFD.BAT；仅限允许U盘"),
    GBK("gbk", "GBK 简体", "英文输入法+小键盘；记事本/Word/微信(GBK)"),
    UNICODE("ucs", "Unicode", "英文输入法+小键盘；Word/写字板"),
    VUC("vuc", "VUC 拼音", "微软拼音中文态+全拼+V模式；免小键盘"),
    ;

    /** 把文本编码成「固件逐字敲」的 ASCII 指令流；超限/无法编码返回 null。 */
    fun encode(text: String, maxLen: Int): String? = when (this) {
        GBK -> DirectTypist.encode(text, AltEncoding.GBK, maxLen)
        UNICODE -> DirectTypist.encode(text, AltEncoding.UCS, maxLen)
        VUC -> VucEncoder.encode(text, maxLen)
        SCRIPT -> if (text.toByteArray(Charsets.UTF_8).size <= maxLen) text else null
        UDISK -> if (text.toByteArray(Charsets.UTF_8).size <= maxLen) text else null
    }

    companion object {
        val DEFAULT = SCRIPT
        fun fromKey(key: String?): InputMethod =
            entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}
