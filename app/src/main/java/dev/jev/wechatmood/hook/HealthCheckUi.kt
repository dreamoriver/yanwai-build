package dev.jev.wechatmood.hook

import android.app.Activity
import android.view.ViewGroup
import android.widget.LinearLayout
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.xposed.HookEntry

/**
 * 自检：把「言外现在能不能工作」拆成几件可以单独判断的事。
 *
 * 排查时最费时间的是分不清「模块没加载」「库没读通」「没进聊天页」还是「模型没配」，
 * 这四件事在日志里各占一行，用户看不到。这里逐项给出 ✓ / ✗ 和原因。
 *
 * 只查本地条件，不发任何网络请求：模型能不能连通要在设置页点检测，那是另一件事。
 */
internal class HealthCheckUi(private val activity: Activity) {
    private val kit = PanelKit(activity)
    private val theme = kit.theme

    private data class Item(val name: String, val ok: Boolean, val detail: String)

    fun show() {
        val dialog = kit.sheet()
        val root = kit.root()
        val column = kit.content(root)
        column.addView(kit.heading("自检"))
        column.addView(kit.caption("逐项确认言外在这个环境里能不能工作；✗ 的那一项下面写了原因").apply {
            setPadding(0, theme.dp(4), 0, theme.dp(8))
        })

        val items = collect()
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = theme.shape(theme.card, ReplyMetrics.RADIUS_CARD, theme.border)
        }
        items.forEachIndexed { index, item ->
            if (index > 0) card.addView(kit.divider(), LinearLayout.LayoutParams(-1, theme.dp(1).coerceAtLeast(1)))
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(theme.dp(14), theme.dp(10), theme.dp(14), theme.dp(10))
            }
            row.addView(theme.label((if (item.ok) "✓ " else "✗ ") + item.name,
                ReplyMetrics.TEXT_ITEM, if (item.ok) theme.accent else theme.error, bold = true))
            row.addView(theme.label(item.detail, ReplyMetrics.TEXT_CAPTION, theme.muted).apply {
                setPadding(0, theme.dp(2), 0, 0)
            })
            card.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        column.addView(card, LinearLayout.LayoutParams(-1, -2))

        val passed = items.count { it.ok }
        column.addView(kit.caption("通过 " + passed + " / " + items.size +
            "。模型能不能连通要在设置页点「检测」，这里只查本地条件").apply {
            setPadding(0, theme.dp(8), 0, 0)
        })
        column.addView(theme.action("关闭", primary = true) { dialog.dismiss() },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = theme.dp(10) })
        dialog.setContentView(root)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()
    }

    private fun collect(): List<Item> {
        val ready = HookEntry.moduleReady
        val db = runCatching { ReplyDatabaseHistory.isReady() }.getOrDefault(false)
        val talker = runCatching { MessageSniffer.currentReplyTalker() }.getOrNull()
        val settings = runCatching { ModulePrefs.replySettings() }.getOrNull()
        val configured = settings?.isConfigured == true
        return listOf(
            Item("模块注入", ready,
                if (ready) "微信主进程已加载言外模块"
                else "模块没加载：在 LSPosed 里确认作用域勾了微信，改完重启微信"),
            Item("聊天库", db,
                if (db) "已经拿到微信的聊天库句柄，历史与待回消息可读"
                else "没读到聊天库：先打开一次微信聊天再回来看；长时间 ✗ 说明微信版本可能变了"),
            Item("当前聊天", talker != null,
                if (talker != null) "已识别当前会话，可以在聊天页生成回复"
                else "当前不在可识别的聊天页：切进任意聊天再回来看"),
            Item("回复模型", configured,
                if (configured) "地址、模型名与 Key 都已保存"
                else "还没配置：进入「回复建议」填地址、模型名与 Key，保存后才能生成")
        )
    }
}
