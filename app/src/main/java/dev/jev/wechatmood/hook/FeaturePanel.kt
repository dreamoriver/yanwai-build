package dev.jev.wechatmood.hook

import android.app.Activity
import android.app.Dialog
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import dev.jev.wechatmood.core.RelationFactBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「附加」入口弹出的功能面板。
 *
 * 第一层只留三件事：帮我回、统计、关系。档案、待办、温度、总览、时间线收进「关系」二级：
 * 一个弹窗里既有当前聊天又有全部会话，行数一多名字就互相打架，也看不出哪些是全局的。
 */
internal class FeaturePanel(
    private val activity: Activity,
    private val talker: String?,
    private val replyAvailable: Boolean,
    private val factsAvailable: Boolean,
    private val onReply: () -> Unit,
    private val onStats: () -> Unit,
    private val onFacts: () -> Unit,
    private val onTodos: () -> Unit,
) {
    private val kit = PanelKit(activity)
    /** 「更多工具」的展开状态：从二级面板返回时保持原样，不用重新点开。 */
    private var moreExpandedLast = false
    private val theme = kit.theme

    private fun badgeView(): TextView = theme.label("", ReplyMetrics.TEXT_CAPTION, theme.accent, bold = true).apply {
        setPadding(theme.dp(7), theme.dp(2), theme.dp(7), theme.dp(2))
        background = theme.shape(theme.surface, ReplyMetrics.RADIUS_BUTTON, theme.accent)
        visibility = android.view.View.GONE
    }

    private fun setBadge(view: TextView?, value: Int) {
        if (view == null) return
        if (value <= 0) {
            view.visibility = android.view.View.GONE
        } else {
            view.text = value.toString()
            view.visibility = android.view.View.VISIBLE
        }
    }

    /** 缓存是上一次进聊天写的；打开面板时再读一次本地库，避免要开关几次才出数字。 */
    private fun refreshBadge(layer: CoroutineScope, onCounts: (dev.jev.wechatmood.reply.ChatBadge) -> Unit = {}) {
        val current = talker ?: return
        layer.launch {
            val badge = withContext(Dispatchers.IO) {
                runCatching { RelationFactBridge.badge(activity, current) }.getOrNull()
            } ?: return@launch
            if (activity.isFinishing || activity.isDestroyed) return@launch
            RelationBadge.update(activity, current, badge.due, badge.open, badge.timed)
            onCounts(badge)
        }
    }

    fun show() {
        val dialog = Dialog(activity)
        val layer = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val body = body()
        body.addView(kit.handleBar(), LinearLayout.LayoutParams(-1, -2))
        body.addView(kit.titleBlock("言外",
            when {
                talker == null -> "当前聊天尚未识别，部分功能不可用"
                talker.endsWith("@chatroom") -> "群聊 · 功能只在微信里生效"
                else -> "私聊 · 功能只在微信里生效"
            }
        ), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = theme.dp(14) })

        val group = talker?.endsWith("@chatroom") == true
        val current = talker
        val factsBadge = badgeView()
        val todosBadge = badgeView()

        // 第一层只放「这个聊天」的两件常事，其余全部收进下面的折叠。
        // 以前是 面板 → 关系 → 功能 三层，找一个东西要先想清楚它在哪个夹层里，
        // 那才是「内容太多」的来源：项数不多，是层级多。
        val main = card()
        var first = true
        /**
         * 打开二级面板：先关掉本面板，再打开二级；二级关掉后自动回到这里。
         *
         * 原来是两个 Dialog 叠着——按返回只关掉上层，下层虽然还在但窗口状态已经乱了，
         * 用户看到的就是「返回直接回了聊天页」。改成关一级再开二级，返回由 PanelNav 接回。
         */
        fun openSecondary(action: () -> Unit) {
            dialog.dismiss()
            PanelNav.arm { if (!activity.isFinishing && !activity.isDestroyed) show() }
            action()
        }
        // keep：子面板盖在这一层上面，关掉子面板就回到这里；只有切回回复抽屉时才销毁。
        fun mainRow(title: String, subtitle: String, action: () -> Unit, badge: TextView? = null, keep: Boolean = true) {
            if (!first) main.addView(kit.divider(), LinearLayout.LayoutParams(-1, theme.dp(1).coerceAtLeast(1)))
            main.addView(kit.listRow(title, subtitle, badgeView = badge) {
                if (keep) openSecondary(action) else { dialog.dismiss(); action() }
            }, LinearLayout.LayoutParams(-1, -2))
            first = false
        }

        if (replyAvailable) {
            // 找话题不另开一行：抽屉里本来就有「找找话题」按钮，两个入口进同一个地方只会让人犯嘀咕。
            mainRow("帮我回", "生成 3–5 条候选，找话题也在里面", onReply, keep = false)
        }
        if (factsAvailable && current != null) {
            mainRow(if (group) "群待办" else "待办", "带时间的约定与重要日期", onTodos, todosBadge)
            mainRow(if (group) "群聊纪要" else "关系档案", "整理过的事实，可移出或补一条", onFacts, factsBadge)
        }
        if (main.childCount > 0) body.addView(main, LinearLayout.LayoutParams(-1, -2))

        // 折叠区：原来的「关系」二级页整层搬到这里，跨会话的两项单独标出来。
        // 注意：这里不能给 more 自己设 GONE。折叠开关现在控制的是外层 moreContainer，
        // 卡片自己再 GONE 一次，展开后就只剩后面单独成卡的「跨所有会话」（2.9.293 实测踩过）。
        val more = card()
        var firstMore = true
        fun moreRow(title: String, subtitle: String, action: () -> Unit) {
            if (!firstMore) more.addView(kit.divider(), LinearLayout.LayoutParams(-1, theme.dp(1).coerceAtLeast(1)))
            more.addView(kit.listRow(title, subtitle) {
                openSecondary(action)
            }, LinearLayout.LayoutParams(-1, -2))
            firstMore = false
        }

        if (current != null) {
            moreRow(if (group) "群聊统计" else "聊天统计", "消息量、活跃成员与时段", onStats)
        }
        if (factsAvailable && current != null) {
            // 关系温度已并入「待办」页顶部：它只有「悬着的约定 / 上次联系」两句话，
            // 单独开一页太薄，和待办本来就是同一批数据。
            // 历史纪要并入关系时间线：两边查的是同一批 digest，时间线里点「纪要」那一条就能看全文。
            moreRow("关系时间线", "这个聊天的档案、纪要与情绪按时间排", { RelationTimelineUi(activity, current).show() })
            // 状态直接写在副标题里：不点进去也知道关口吻画像了没有。
            val styleOn = dev.jev.wechatmood.core.ModulePrefs.styleProfileEnabled()
            moreRow("说话习惯", "口吻画像 · " + if (styleOn) "已开启" else "已关闭", {
                StyleProfileUi(activity, current).show()
            })
        }
        // 自检不依赖当前聊天，放在「这个聊天」那几条之后、跨会话之前。
        moreRow("自检", "模块、读库、聊天识别与模型配置逐项确认", { HealthCheckUi(activity).show() })
        // 「全部会话」原来是一行绿色分组标题，夹在卡片中间太抢眼，像突然冒出第二个标题。
        // 改成独立小卡片 + 灰色说明：跨会话的东西本来就该跟当前聊天的分开摆。
        var globalCard: LinearLayout? = null
        run {
            val g = card()
            var firstGlobal = true
            fun globalRow(title: String, subtitle: String, action: () -> Unit, keep: Boolean = true) {
                if (!firstGlobal) g.addView(kit.divider(), LinearLayout.LayoutParams(-1, theme.dp(1).coerceAtLeast(1)))
                g.addView(kit.listRow(title, subtitle) {
                    if (keep) openSecondary(action) else { dialog.dismiss(); action() }
                }, LinearLayout.LayoutParams(-1, -2))
                firstGlobal = false
            }
            // 待回消息本来就是跨会话的：放在「这个聊天」的工具堆里会让人以为是当前这一个。
            // 它点一行会跳到别的聊天，所以面板要先关掉，否则会盖在聊天页上。
            globalRow("待回消息", "对方最后一条还没接的会话，按最久没回排", {
                ConversationInboxUi(activity, null).show()
            }, keep = false)
            if (factsAvailable) {
                globalRow("关系总览", "所有会话的待办按到期时间排", { RelationOverviewUi(activity).show() })
                globalRow("搜档案与纪要", "跨所有会话找一句话，点一下复制", { GlobalSearchUi(activity).show() })
            }
            globalCard = g
        }

        val moreContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = android.view.View.GONE
        }
        // 和下面那张「跨所有会话」形成对照：这里是只作用于当前这个聊天的工具。
        moreContainer.addView(kit.caption(if (group) "本次群聊 · 只作用于这个群" else "本次私聊 · 只作用于这个人").apply {
            setPadding(0, 0, 0, theme.dp(6))
        }, LinearLayout.LayoutParams(-1, -2))
        moreContainer.addView(more, LinearLayout.LayoutParams(-1, -2))
        globalCard?.let { g ->
            moreContainer.addView(kit.caption("跨所有会话").apply {
                setPadding(0, theme.dp(10), 0, theme.dp(4))
            }, LinearLayout.LayoutParams(-1, -2))
            moreContainer.addView(g, LinearLayout.LayoutParams(-1, -2))
        }

        // 展开状态跨面板保留：从二级面板返回时不用重新点开「更多工具」。
        var moreExpanded = moreExpandedLast
        // 折叠开关是次要控件：原来用主色加粗居中，比页面标题还显眼。
        val moreToggle = theme.label("", 13f, theme.muted).apply {
            gravity = Gravity.CENTER
            setPadding(0, theme.dp(12), 0, theme.dp(12))
            text = if (moreExpanded) "收起 ▴" else "更多工具 ▾"
            if (moreExpanded) {
                if (main.childCount > 0) main.visibility = android.view.View.GONE
                moreContainer.visibility = android.view.View.VISIBLE
            }
            setOnClickListener {
                moreExpanded = !moreExpanded
                moreExpandedLast = moreExpanded
                if (main.childCount > 0) {
                    main.visibility = if (moreExpanded) android.view.View.GONE else android.view.View.VISIBLE
                }
                moreContainer.visibility = if (moreExpanded) android.view.View.VISIBLE else android.view.View.GONE
                text = if (moreExpanded) "收起 ▴" else "更多工具 ▾"
            }
        }
        body.addView(moreToggle, LinearLayout.LayoutParams(-1, -2))
        body.addView(moreContainer, LinearLayout.LayoutParams(-1, -2))

        body.addView(kit.textAction("关闭") { dialog.dismiss() },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(6) })
        present(dialog, body, layer)
        if (factsAvailable && current != null) {
            refreshBadge(layer) { badge ->
                setBadge(todosBadge, badge.timed)
                setBadge(factsBadge, badge.open)
            }
        }
    }

    private fun body(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(theme.dp(20), theme.dp(6), theme.dp(20), theme.dp(14))
        // 贴底面板：顶圆底直，和 M3 的 ModalBottomSheet 一致。
        background = theme.sheetShape(theme.surface, ReplyMetrics.RADIUS_SHEET)
    }

    private fun card(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = theme.shape(theme.card, ReplyMetrics.RADIUS_CARD, theme.border)
    }

    private fun present(dialog: Dialog, body: LinearLayout, layer: CoroutineScope) {
        // 兜底：小屏上内容仍可能超过屏幕。套一层滚动，至少「关闭」能滚出来，
        // 不会只露一小截卡在屏幕下沿。
        val scroll = android.widget.ScrollView(activity).apply {
            // 内容少于屏幕时不要拉伸，否则面板圆角背景会被拉到整屏高。
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            addView(body, LinearLayout.LayoutParams(-1, -2))
        }
        dialog.setContentView(scroll)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(ReplyMetrics.DIM)
        }
        dialog.setOnShowListener {
            dialog.window?.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.setOnDismissListener { layer.cancel() }
        dialog.show()
    }
}
