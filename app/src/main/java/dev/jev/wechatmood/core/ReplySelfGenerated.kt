package dev.jev.wechatmood.core

import android.content.Context

/**
 * 记住「这句是言外生成的」。
 *
 * 用户把候选发出去以后，那条消息在库里就是 isSend=1，说话习惯统计会把它当成
 * 「我的口吻」继续学下去 —— 用得越久，生成的句子越像模型自己，越不像本人。
 *
 * 这里只存文本指纹（[styleFingerprint]），不存原文；统计口吻时按指纹剔除。
 * 存在微信进程的 SharedPreferences 里，跟着宿主走，不需要额外服务。
 */
object ReplySelfGenerated {
    private const val PREFS = "yanwai_self_generated"
    private const val KEY = "prints"
    /** 只留最近这么多条：更早的生成内容早已沉到 200 条统计窗口之外。 */
    private const val MAX = 400

    private val prints = LinkedHashSet<String>()
    @Volatile private var loaded = false
    /** 每次记录自增；样式画像的缓存键要带上它，否则剔除规则变了还在用旧结果。 */
    @Volatile var version: Int = 0
        private set

    private fun prefs() = ModulePrefs.appContext()?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        runCatching {
            val raw = prefs()?.getString(KEY, null) ?: return
            raw.split(',').filter { it.isNotBlank() }.takeLast(MAX).forEach { prints.add(it) }
        }.onFailure { MoodLog.w("SELF_GENERATED_LOAD_FAILED ${it.javaClass.simpleName}") }
    }

    /** 用户把某条候选填进聊天框时调用（复制不算：复制出去的正文没有被发出去，统计里不会出现）。 */
    fun mark(text: String) {
        val print = styleFingerprint(text)
        if (print.isEmpty()) return
        synchronized(this) {
            ensureLoaded()
            if (!prints.add(print)) return
            while (prints.size > MAX) prints.remove(prints.first())
            version++
            val snapshot = prints.joinToString(",")
            runCatching { prefs()?.edit()?.putString(KEY, snapshot)?.apply() }
            MoodLog.i("SELF_GENERATED_MARK size=${prints.size}")
        }
    }

    /** 统计口吻时传进 [dev.jev.wechatmood.reply.StyleProfileCache]，命中就不再当样本。 */
    fun snapshot(): Set<String> {
        synchronized(this) {
            ensureLoaded()
            return LinkedHashSet(prints)
        }
    }

    fun isGenerated(text: String): Boolean {
        val print = styleFingerprint(text)
        if (print.isEmpty()) return false
        return snapshot().contains(print)
    }

    /** 用户在设置里清空记录时用。 */
    @Synchronized
    fun clear() {
        prints.clear()
        loaded = true
        version++
        runCatching { prefs()?.edit()?.remove(KEY)?.apply() }
        MoodLog.i("SELF_GENERATED_CLEAR")
    }
}
