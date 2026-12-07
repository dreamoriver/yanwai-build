package dev.jev.wechatmood.hook

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.widget.TextView

/**
 * 界面共用的尺寸与字号。新面板一律引用这里，不再各自写数字：
 * 之前的统计窗口和转发摘要各写一套，圆角、触控高度、辅助字号很快就漂了。
 */
internal object ReplyMetrics {
    /** 圆角梯度：底部抽屉 > 面板 > 卡片 > 按钮。 */
    const val RADIUS_SHEET = 24
    const val RADIUS_PANEL = 22
    const val RADIUS_CARD = 14
    const val RADIUS_BUTTON = 12
    /** 触控高度下限，不再低于系统无障碍建议。 */
    const val TAP = 48
    /** 字号：标题 / 条目 / 正文 / 辅助。 */
    const val TEXT_TITLE = 18f
    const val TEXT_ITEM = 15f
    const val TEXT_BODY = 14f
    const val TEXT_CAPTION = 12f
    /** 底部面板遮罩浓度，和原有抽屉保持一致。 */
    const val DIM = 0.32f
}

/** Host-safe native styling; no module resource IDs or host theme-dependent input backgrounds. */
internal class ReplyTheme(private val context: Context) {
    private val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    /*
     * 暗色档按 Material 3 的色调阶梯（tone-based surface hierarchy）重做：
     * surfaceDim 6 → surface 10 → surfaceContainerLow 12 → High 16 → outline 22。
     * 原来那一套是墨绿调（#111B17 / #1C2A24），浮在微信的中性黑上面像贴上来的另一张纸，
     * 而且层级全靠 margin 硬分。现在底色中性、层次交给 tone，品牌绿只做强调。
     */
    val surface = color("#F6F8F7", "#0F1311")
    val card = color("#FFFFFF", "#191E1B")
    val ink = color("#111C18", "#E8EEEA")
    val muted = color("#5A6B63", "#96A49C")
    val accent = color("#1B6B57", "#34C68F")
    /** 主按钮上的字用纯白：深绿字压在亮绿底上显得闷，也不像"可按"。 */
    val onAccent = color("#FFFFFF", "#FFFFFF")
    val border = color("#DCE5E0", "#364039")
    val soft = color("#EDF3F0", "#212825")
    val error = color("#A32F39", "#FFB1B7")
    /** 与 res/values/colors.xml 的 status_success / status_warning 同值，宿主内没法读模块资源。 */
    val success = color("#1B6651", "#5FE0B0")
    val warning = color("#79520C", "#EFD08E")
    fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    private fun color(light: String, night: String) = Color.parseColor(if (dark) night else light)
    fun shape(fill: Int, radius: Int = ReplyMetrics.RADIUS_CARD, stroke: Int? = null) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat(); setColor(fill)
        if (stroke != null) setStroke(dp(1).coerceAtLeast(1), stroke)
    }

    /**
     * 贴底面板的形状：只给上面两个角圆角，底部贴边拉直。
     * 四角全圆的卡片贴在屏幕底会露出两条缝，看起来像浮在半空的方块；
     * M3 的 ModalBottomSheet 也是顶圆底直。
     */
    fun sheetShape(fill: Int, radius: Int = ReplyMetrics.RADIUS_SHEET) = GradientDrawable().apply {
        setColor(fill)
        // 顺序是 左上、右上、右下、左下。
        cornerRadii = floatArrayOf(
            dp(radius).toFloat(), dp(radius).toFloat(),
            dp(radius).toFloat(), dp(radius).toFloat(),
            0f, 0f,
            0f, 0f
        )
    }
    fun label(value: String, size: Float = ReplyMetrics.TEXT_BODY, color: Int = ink, bold: Boolean = false) = TextView(context).apply {
        text = value; textSize = size; setTextColor(color); setLineSpacing(dp(2).toFloat(), 1f)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }
    fun action(value: String, primary: Boolean = false, quiet: Boolean = false, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = value; textSize = ReplyMetrics.TEXT_BODY; gravity = Gravity.CENTER
            minHeight = dp(ReplyMetrics.TAP)
            val states = arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf())
            setTextColor(ColorStateList(states, intArrayOf(muted, if (primary) onAccent else accent)))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            isClickable = true; isFocusable = true
            background = RippleDrawable(ColorStateList.valueOf((accent and 0x00ffffff) or 0x22000000),
                shape(if (primary) accent else if (quiet) Color.TRANSPARENT else card,
                    ReplyMetrics.RADIUS_BUTTON, if (primary || quiet) null else border).apply {
                    setColor(ColorStateList(states, intArrayOf(if (quiet) Color.TRANSPARENT else soft,
                        if (primary) accent else if (quiet) Color.TRANSPARENT else card)))
                },
                shape(ink, ReplyMetrics.RADIUS_BUTTON))
            setOnClickListener { onClick() }
        }

    /**
     * 主操作（对应 M3 的 FilledButton）：实心主色 + 反色字 + 16sp 粗体 + 52dp 高。
     * 原来主按钮用的是浅薄荷绿配深绿字，明度高、饱和低，在深底上读起来像禁用态；
     * 换了色调阶梯之后主色本身够实，再靠字重和高度把它和旁边的文字链拉开。
     */
    fun filled(value: String, onClick: () -> Unit): TextView =
        action(value, primary = true, onClick = onClick).apply {
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            minHeight = dp(50)
            background = RippleDrawable(ColorStateList.valueOf((onAccent and 0x00ffffff) or 0x33000000),
                shape(accent, 16), shape(onAccent, 16))
        }

    /**
     * 小胶囊（对应 M3 的 AssistChip）：一行里并排的「当前选择」。
     * 原来身份和条数是两格等分的按钮、各自居中，中间留一道大裂缝，读起来像两个孤立 tab。
     */
    fun chip(value: String, onClick: () -> Unit): TextView =
        action(value, quiet = true, onClick = onClick).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            maxLines = 1
            val states = arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf())
            setTextColor(ColorStateList(states, intArrayOf(muted, ink)))
            setPadding(dp(11), dp(5), dp(11), dp(5))
            minHeight = dp(32)
            background = RippleDrawable(ColorStateList.valueOf((accent and 0x00ffffff) or 0x22000000),
                shape(soft, 16), shape(ink, 16))
        }
}
