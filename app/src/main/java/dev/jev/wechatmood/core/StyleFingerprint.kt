package dev.jev.wechatmood.core

import java.security.MessageDigest

/**
 * 说话习惯统计用的文本指纹。
 *
 * 只做归一化后取前 8 字节哈希，不保留原文：同一句话在「统计口吻」和「记录自生成」
 * 两处要能对上，但不该有第三份聊天正文落到磁盘上。
 *
 * 归一化刻意放过句末标点和空白差异 —— 用户常把候选微调一两个字再发出去，
 * 这种情况仍然算「言外生成的」，否则污染会从缝隙里漏回来。
 */
internal fun styleFingerprint(text: String): String {
    val normalized = text.trim()
        .replace(Regex("[\\s\\u3000]+"), "")
        .trimEnd('。', '.', '…', '!', '！', '?', '？', '~', '～', '、', ',', '，')
    if (normalized.isEmpty()) return ""
    return runCatching {
        MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
            .take(8).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }.getOrElse { normalized.hashCode().toString(16) }
}
