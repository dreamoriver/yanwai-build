package dev.jev.wechatmood.hook

import android.content.Context
import android.content.res.Configuration

/**
 * 意图悬浮窗的配色。
 *
 * 原来这里是一组写死的浅色常量（白底 + 深蓝字），深色模式下就是一块白板贴在聊天页上，
 * 跟 2.9.309 之后的中性深灰面板完全不是一套。改成按宿主深浅自适应，取值和 ReplyTheme 对齐。
 */
internal object AnalysisPopupPalette {
    private fun dark(context: Context): Boolean =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES

    /** 不透明底与前景成对给，百分比之类的 span 才读得清。 */
    fun background(context: Context): Int = if (dark(context)) 0xFF191E1B.toInt() else 0xFFF8FAFC.toInt()
    fun foreground(context: Context): Int = if (dark(context)) 0xFFE8EEEA.toInt() else 0xFF182536.toInt()
    fun label(context: Context): Int = if (dark(context)) 0xFF34C68F.toInt() else 0xFF276555.toInt()
    fun border(context: Context): Int = if (dark(context)) 0xFF364039.toInt() else 0xFFDBE3EC.toInt()
}
