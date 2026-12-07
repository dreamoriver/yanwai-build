package dev.jev.wechatmood.reply

/**
 * 把整份知识库裁成「本次对话真正相关的片段」。
 *
 * 动机：狗头军师全文 29.5–47K 字符，每次全量塞进 system 让单次输入轻松上两万 token。
 * 这里按当前对话的中文二元组做一次本地检索，只保留骨架 + 4 个高分段，
 * 目标 4.6K 字符以内，不联网、不引第三方依赖。
 */
object ReplyKnowledgeSelector {
    // 从 4200/4 段压到 2000/2 段，并取消「强制保留开头 1500 字」：
    // 参考资料是每次请求都要付的输入 token，也是「帮我回」慢的一半原因。
    // 比上游的 1600 略宽，因为我们要给关系类目标的必读段留预算。
    private const val MAX_CHARS = 2_000
    private const val MAX_SECTIONS = 2
    private const val MIN_SECTION_CHARS = 120
    private const val MIN_SCORE = 2

    fun select(knowledge: String, sample: String, mustKeep: List<String> = emptyList()): String {
        if (knowledge.length <= MAX_CHARS) return knowledge
        val all = sections(knowledge)
        // 必读段先占预算：关系类目标的方法在长库里按二元组几乎命中不了，只靠分数永远进不来。
        val forced = mustKeep.mapNotNull { anchor -> all.firstOrNull { it.startsWith(anchor) } }
        val keywords = keywords(sample)
        val scored = if (keywords.isEmpty()) emptyList() else all.filter { section -> forced.none { it == section } }
            .map { it to score(it, keywords) }
            .filter { it.second >= MIN_SCORE }
            .sortedByDescending { it.second }
            .take(MAX_SECTIONS)
            .map { it.first }
        val picked = forced + scored
        // 没命中就交空串：与其塞一段通用原则占预算，不如让 system 里的约束直接生效。
        if (picked.isEmpty()) return ""
        val builder = StringBuilder()
        var budget = MAX_CHARS
        for (text in picked) {
            if (budget <= MIN_SECTION_CHARS) break
            // 按 Char 砍会把 emoji 切成孤立代理，所以走 takeSafely。
            val chunk = text.takeSafely(minOf(text.length, budget))
            builder.append("\n\n").append(chunk)
            budget -= chunk.length
        }
        return builder.toString()
    }

    private fun sections(knowledge: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        for (line in knowledge.lineSequence()) {
            if ((line.startsWith("## ") || line.startsWith("### ")) && current.isNotEmpty()) {
                result += current.toString().trim()
                current.setLength(0)
            }
            current.append(line).append('\n')
        }
        if (current.isNotBlank()) result += current.toString().trim()
        return result.filter { it.length >= MIN_SECTION_CHARS }
    }

    /** 中文取二元组，拉丁取整词；忽略虚词与纯标点。 */
    private fun keywords(sample: String): Set<String> {
        val text = sample.take(4_000)
        val result = mutableSetOf<String>()
        var cjk = StringBuilder()
        var latin = StringBuilder()
        fun flushCjk() {
            val s = cjk.toString()
            for (i in 0 until s.length - 1) {
                val bigram = s.substring(i, i + 2)
                if (bigram.any { it in STOP_CHARS }) continue
                result += bigram
            }
            cjk = StringBuilder()
        }
        fun flushLatin() {
            if (latin.length >= 2) result += latin.toString()
            latin = StringBuilder()
        }
        for (ch in text) {
            when {
                ch.code in 0x4e00..0x9fff -> {
                    flushLatin()
                    cjk.append(ch)
                }
                ch.code < 128 && ch.isLetterOrDigit() -> {
                    if (cjk.isNotEmpty()) flushCjk()
                    latin.append(ch.lowercaseChar())
                }
                else -> {
                    if (cjk.isNotEmpty()) flushCjk()
                    flushLatin()
                }
            }
        }
        if (cjk.isNotEmpty()) flushCjk()
        flushLatin()
        return result
    }

    private fun score(section: String, keywords: Set<String>): Int =
        keywords.count { section.contains(it) }

    private val STOP_CHARS = "的了是我你他她它在和就都也很不没这那什么啊吧呢吗着过把被让给对说".toSet()
}
