package dev.jev.wechatmood.voice

/**
 * 语音转写的轻量纠错。
 *
 * 微信给什么文本就用什么，模型读到的可能是「我想问一下这个包是那个」这种串词，
 * 一个字错，整句解读就可能跑偏。这里只做**确定是错误**的修正：
 * 不做同音字猜测、不改语序、不动可能的方言用词 —— 宁可少改，也不能把对的话改错。
 *
 * 需要模型级润色时另说：那要多一次请求，不该默认挂在每条语音上。
 */
internal object VoiceTextFix {
    /** ASR 明确不会输出正确的错词。每一条都是「这个词在正常中文里不成立」。 */
    private val WRONG = listOf(
        "在见" to "再见",
        "做天" to "昨天",
        "做晚" to "昨晚",
        "以经" to "已经",
        "因该" to "应该",
        "在次" to "再次",
        "那怕" to "哪怕"
        // 「今在」「明在」「做在」这类不收了：它们可能是「明天在…」「今天在…」的正常片段，
        // 改成「今早/明早」会把对的话改错。语音纠错宁少改，不能改错。
    )

    /** 叠字只收明确不成立的几个；「好好好」「哈哈哈」是正常表达，不能动。 */
    private val DOUBLED = listOf("的的" to "的", "了了" to "了", "在在" to "在", "就就" to "就")

    private val SPACES = Regex("[ \\t\\u3000]{2,}")

    fun apply(text: String): String {
        var out = text.trim()
        if (out.isEmpty()) return out
        for ((wrong, right) in WRONG) {
            if (out.contains(wrong)) out = out.replace(wrong, right)
        }
        for ((wrong, right) in DOUBLED) {
            if (out.contains(wrong)) out = out.replace(wrong, right)
        }
        // 中文之间被识别塞进来的多余空格压成一个：模型看到「我 想 问」会当成断句。
        out = SPACES.replace(out, " ")
        return out.trim()
    }
}
