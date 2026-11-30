package dev.jev.wechatmood.reply

import dev.jev.wechatmood.core.AnalysisCacheDatabase
import dev.jev.wechatmood.core.MoodLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 一条关系事实。只保存用户本人或模型从聊天里明确看到的内容，
 * 不做推断；[confidence] 只是模型的自我评估，界面不和它较真。
 */
data class RelationMeta(val lastAt: Long = 0, val lastMessageId: Long = 0)

data class RelationFact(
    val kind: String,
    val text: String,
    val evidenceTime: Long = 0,
    val updatedAt: Long = 0,
    val source: String = "auto",
    val confidence: Double = 0.6,
    /** 稳定标识；从旧版 JSON 迁移出来的条目按内容派生，反复读取不会换 id。 */
    val id: String = "",
    val status: String = STATUS_ACTIVE,
    /** 约定、重要日期的绝对时间；0 表示这条没有时间语义，不能进待办。 */
    val occurredAt: Long = 0,
    /** 依据消息的 localId；0 表示只知道批次，不知道具体哪条。 */
    val sourceChatMessageId: Long = 0,
    /** 模型说这条替换了档案里的哪条旧事实（原句）；只在合并时用，不写库。 */
    val replaces: String = "",
) {
    val isOpen: Boolean get() = status == STATUS_ACTIVE
    val isTimed: Boolean get() = kind in TIMED_KINDS

    /** 空 id 也能给出一个可用的稳定标识，避免同一条事实被当成两条。 */
    val factId: String get() = id.takeIf { it.matches(ID_PATTERN) } ?: derivedId(kind, text, occurredAt)

    fun encode(): JSONObject = JSONObject().put("kind", kind).put("text", text)
        .put("evidence_time", evidenceTime).put("updated_at", updatedAt)
        .put("source", source).put("confidence", confidence)
        .put("id", factId).put("status", status)
        .put("occurred_at", occurredAt).put("source_chat_message_id", sourceChatMessageId)

    fun hint(): String = text

    companion object {
        val KINDS = listOf("工作", "城市", "家人", "喜好", "忌口", "宠物", "重要日期", "约定", "称呼")

        /** 这两类必须带绝对时间才有用；时间变了，旧条直接作废而不是并存。 */
        val TIMED_KINDS = setOf("约定", "重要日期")

        const val STATUS_ACTIVE = "active"
        const val STATUS_DONE = "done"
        const val STATUS_CANCELLED = "cancelled"
        const val STATUS_SUPERSEDED = "superseded"
        val STATUSES = setOf(STATUS_ACTIVE, STATUS_DONE, STATUS_CANCELLED, STATUS_SUPERSEDED)

        /** 手动能改的只有这三种；superseded 是自动合并的结论，手改会让待办和档案对不上。 */
        val MANUAL_STATUSES = setOf(STATUS_ACTIVE, STATUS_DONE, STATUS_CANCELLED)

        const val MAX_TEXT = 60
        internal val ID_PATTERN = Regex("[0-9a-f]{16}")

        /**
         * 内容派生 id：同一句话永远得到同一个 id，迁移和重复提交都不会产生新条目。
         * 时间型条目把日期也算进去：周六改到周日是另一件事，两条要能同时存在（旧的标 superseded）。
         */
        internal fun derivedId(kind: String, text: String, occurredAt: Long = 0): String {
            val salt = if (kind in TIMED_KINDS && occurredAt > 0) FactTimes.dayKey(occurredAt) else ""
            val source = kind + "\u0000" + text.filter { it.isLetterOrDigit() } + "\u0000" + salt
            return MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }.take(16)
        }

        fun decode(json: JSONObject): RelationFact? {
            val kind = json.optString("kind").trim()
            val text = json.optString("text").trim()
            if (kind !in KINDS || text.isBlank()) return null
            if (text.length > MAX_TEXT) {
                // 整条丢弃是设计（宁可少一条也不截半句），但要留痕，否则用户只看到「没整理出东西」。
                dev.jev.wechatmood.core.MoodLog.w("RELATION_FACT_TOO_LONG kind=" + kind + " len=" + text.length)
                return null
            }
            val confidence = json.optDouble("confidence", 0.6).takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.6
            val status = json.optString("status").takeIf { it in STATUSES } ?: STATUS_ACTIVE
            val occurredAt = json.optLong("occurred_at", 0).coerceAtLeast(0)
            val id = json.optString("id").trim().takeIf { it.matches(ID_PATTERN) } ?: derivedId(kind, text, occurredAt)
            return RelationFact(kind, text, json.optLong("evidence_time", 0), json.optLong("updated_at", 0),
                json.optString("source", "auto").takeIf { it == "manual" } ?: "auto", confidence,
                id = id,
                status = status,
                occurredAt = occurredAt,
                sourceChatMessageId = json.optLong("source_chat_message_id", 0).coerceAtLeast(0))
        }

        /**
         * 类型的中文名。
         *
         * 库里（[KINDS]）存的就是中文，但旧数据、剪贴板导入和模型返回都出现过英文键或空值；
         * 与其让每个界面各自兜底、把空白当类型显示，不如在这里一次收口。
         * 认不出的中文类型原样返回：以后新加类型不必改这里也能显示。
         */
        fun kindLabel(kind: String): String {
            val raw = kind.trim()
            return when (raw.lowercase()) {
                "event", "other" -> "事件"
                "timed", "appointment", "plan", "promise" -> "约定"
                "preference", "like", "hobby" -> "喜好"
                "date", "important_date", "birthday", "anniversary" -> "重要日期"
                "work", "job" -> "工作"
                "city", "location" -> "城市"
                "family", "relation" -> "家人"
                "diet", "avoid", "taboo" -> "忌口"
                "pet" -> "宠物"
                "nickname", "address" -> "称呼"
                else -> raw.ifEmpty { "事件" }
            }
        }
    }
}

/** 模型给的相对时间（周五、下周三）在抽取当刻换算成绝对时间，之后不再依赖自然语言。 */
object FactTimes {
    private val PATTERNS = listOf(
        "yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mmXXX",
        "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd'T'HH:mm", "yyyy-MM-dd HH:mm", "yyyy-MM-dd")

    fun parseLocal(text: String): Long {
        val raw = text.trim()
        if (raw.isEmpty() || raw.length > 40) return 0
        // 模型有时会把时间写成 UTC（结尾 Z）或带显式偏移。这种串再按本机时区读一次，
        // 「今天 15:00」就被存成「今天 07:00」，一进库立刻算逾期，提醒永远带着「（已过）」。
        // 带偏移的按偏移换算；结尾是 Z 的补成 +00:00；其余仍按本机时区解释。
        val normalized = if (raw.endsWith("z", ignoreCase = true)) raw.dropLast(1) + "+00:00" else raw
        for (pattern in PATTERNS) {
            val format = SimpleDateFormat(pattern, Locale.CHINA).apply {
                isLenient = false
                timeZone = TimeZone.getDefault()
            }
            val parsed = runCatching { format.parse(normalized) }.getOrNull() ?: continue
            return parsed.time
        }
        return 0
    }

    fun formatLocal(value: Long, pattern: String = "yyyy-MM-dd HH:mm"): String =
        SimpleDateFormat(pattern, Locale.CHINA).format(Date(value))

    fun dayKey(value: Long): String = formatLocal(value, "yyyy-MM-dd")

    /** 抽取时只说了日期会写成 00:00；这种条目的“几点”是假的，界面不该显示成零点。 */
    fun hasClock(value: Long): Boolean {
        if (value <= 0) return false
        val calendar = Calendar.getInstance().apply { timeInMillis = value }
        return calendar.get(Calendar.HOUR_OF_DAY) != 0 || calendar.get(Calendar.MINUTE) != 0
    }

    fun startOfDay(value: Long): Long = Calendar.getInstance().apply {
        timeInMillis = value
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    /** 今日／明日／昨天，其余写日期；只到日的不补 00:00。 */
    fun label(value: Long, now: Long = System.currentTimeMillis()): String {
        if (value <= 0) return "时间未知"
        val days = ((startOfDay(value) - startOfDay(now)) / 86_400_000L).toInt()
        val day = when (days) {
            0 -> "今天"
            1 -> "明天"
            -1 -> "昨天"
            else -> formatLocal(value, "MM-dd E")
        }
        return if (hasClock(value)) day + " " + formatLocal(value, "HH:mm") else day
    }

    /** 只说到日的条目，到当天结束才算过期，不能拿 00:00 和现在比。 */
    fun overdue(value: Long, now: Long = System.currentTimeMillis()): Boolean {
        if (value <= 0) return false
        return if (hasClock(value)) value < now else startOfDay(value) < startOfDay(now)
    }

    fun sameDay(left: Long, right: Long): Boolean {
        if (left <= 0 || right <= 0) return left == right
        val a = Calendar.getInstance().apply { timeInMillis = left }
        val b = Calendar.getInstance().apply { timeInMillis = right }
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
    }
}

/** 一次提醒涉及的联系人：哈希键用于读写档案，talker 只用于点通知时进对那个聊天。 */
data class DueContact(val key: String, val talker: String?, val name: String, val facts: List<RelationFact>)

/**
 * 到期条目的筛选与写法。
 *
 * 放在这里而不是通知类里，是为了能脱离 Android 环境做单元测试：
 * 只到日的条目在当天结束前不算过期，过期和今天的都算「现在该管」。
 */
object RelationDue {
    /** 通知里最多展开三条，避免一条通知占满整屏。 */
    const val MAX_ITEMS = 3

    /** 逾期超过这么多天就不再天天弹，降成三天一档。 */
    const val STALE_DAYS = 3

    /**
     * 逾期超过这么多天就不再弹提醒，条目本身仍留在待办里。
     *
     * 生日、纪念日这类一次性的日期过去之后 overdue 恒真，原来会每三天弹一次直到手动标完成；
     * 两周足够覆盖「忘了回一句」的场景，再往后就是噪音。
     */
    const val GIVE_UP_DAYS = 14

    /** 通知/角标用：在 [select] 的基础上丢掉逾期太久的一次性日期。 */
    fun notifiable(facts: List<RelationFact>, now: Long = System.currentTimeMillis()): List<RelationFact> =
        select(facts, now).filter { it.occurredAt <= 0 || daysLate(it.occurredAt, now) <= GIVE_UP_DAYS }

    fun select(facts: List<RelationFact>, now: Long = System.currentTimeMillis()): List<RelationFact> =
        facts.filter { it.isOpen && it.isTimed && it.occurredAt > 0 }
            .filter {
                FactTimes.overdue(it.occurredAt, now) ||
                    FactTimes.sameDay(it.occurredAt, now) ||
                    dueTomorrow(it.occurredAt, now)
            }
            .sortedBy { it.occurredAt }

    /**
     * 提前一晚报：前一天 20:00 之后，把明天的约定也放进提醒。
     *
     * 很多人不会在约定当天再打开微信；只在当天早上提醒，等于事后才说。
     * 只提前一晚，不再往前扩，避免待办天天挂着「还有三天」。
     */
    private fun dueTomorrow(value: Long, now: Long): Boolean {
        if (value <= 0) return false
        val today = FactTimes.startOfDay(now)
        if (FactTimes.startOfDay(value) != today + 86_400_000L) return false
        return now >= today + LEAD_HOUR * 3_600_000L
    }

    /** 提前提醒从晚上八点开始，和大多数人的下班时间对齐。 */
    private const val LEAD_HOUR = 20

    /**
     * 逾期天数：只到日期的条目按整天算，当天到期不算逾期。
     * 用来给提醒降频，不参与文案。
     */
    fun daysLate(value: Long, now: Long): Int {
        if (value <= 0) return 0
        val end = if (FactTimes.hasClock(value)) now else FactTimes.startOfDay(now)
        val start = if (FactTimes.hasClock(value)) value else FactTimes.startOfDay(value)
        return ((end - start) / 86_400_000L).toInt().coerceAtLeast(0)
    }

    /**
     * 通知指纹：同一批同一档只提醒一次。
     *
     * 原来指纹里只有日期，一条拖着没做的约定会每天重新提醒一次。现在整批都逾期超过
     * [STALE_DAYS] 天时改用三天一档，跨档才再弹；只要还有今天到期的条目，仍按天提醒。
     */
    fun stampKey(facts: List<RelationFact>, now: Long = System.currentTimeMillis()): String {
        val ids = facts.map { it.factId }.sorted().joinToString(",")
        val stale = facts.isNotEmpty() && facts.all { daysLate(it.occurredAt, now) >= STALE_DAYS }
        val window = if (stale) {
            val day = FactTimes.startOfDay(now) / 86_400_000L
            "b" + (day / STALE_DAYS)
        } else FactTimes.dayKey(now)
        return window + "|" + ids
    }

    /** 通知里的一行：时间（过期会注明）+ 内容，不再只说「1 条约会今天到期」。 */
    fun line(fact: RelationFact, now: Long = System.currentTimeMillis()): String {
        val suffix = if (FactTimes.overdue(fact.occurredAt, now)) "（已过）" else ""
        return FactTimes.label(fact.occurredAt, now) + suffix + " · " + fact.text
    }
}

/** 聊天标题圆点与附加面板用：今天要处理几条、更远处几条、全部开放几条、待办几条。 */
data class ChatBadge(val due: Int, val future: Int, val open: Int = due + future,
    val timed: Int = due + future)

/**
 * 全局搜索的一条命中。
 *
 * 故意不带 contactKey：搜索结果只需要「这是谁的什么事」，点一下复制正文，不涉及写回，
 * 也就不该把内部哈希键带到界面上。
 * [kind] 对事实是中文类型名（见 [RelationFact.kindLabel]），对纪要固定是 [DIGEST_KIND]。
 */
data class SearchHit(
    val contactName: String,
    val talker: String,
    val text: String,
    val kind: String,
    /** 事实是 updated_at，纪要是 created_at：两边时间口径不同，界面上都只当「什么时候的事」。 */
    val at: Long,
) {
    companion object {
        /** 一次最多回这么多条：再多也没人往下翻，还会把面板拖慢。 */
        const val MAX = 200

        /** 纪要表没有 kind 列，用这个标记和事实区分，界面据此显示「纪要」。 */
        const val DIGEST_KIND = "纪要"
    }
}

/**
 * 事实存储：一条事实一行，[payload] 存完整对象，其余列只用于查询与排序。
 *
 * 不存原始聊天，只存提炼后的短句；同一件事合并成一条，时间型条目时间变了就把旧的标成 superseded。
 * 旧版 `relation_facts`（每联系人一行 JSON）只读保留，首次打开时迁移一次。
 */
class RelationFactStore(private val db: AnalysisCacheDatabase,
    private val now: () -> Long = System::currentTimeMillis) : Closeable {
    /** 整批替换要串行：并发整理和手动添加同时跑，旧列表会把刚写进去的条目盖掉。 */
    private val writeLock = Any()
    /** 无时间约定的保留天数：太短会误伤「下周再说」这类还没来得及补时间的条目。 */
    private val undatedExpireDays = 30L
    /** 情绪表上次清理到哪一天；按天节流，避免每次分析都全表扫一遍。 */
    private var lastEmotionPruneDay: String? = null

    init {
        db.execute("CREATE TABLE IF NOT EXISTS relation_facts (contact_key TEXT PRIMARY KEY NOT NULL, payload TEXT NOT NULL)")
        db.execute("CREATE TABLE IF NOT EXISTS relation_meta (contact_key TEXT PRIMARY KEY NOT NULL, last_at INTEGER NOT NULL, last_message_id INTEGER NOT NULL)")
        ensureItemsTable()
        db.execute("CREATE INDEX IF NOT EXISTS relation_fact_items_contact ON relation_fact_items(contact_key, status, updated_at)")
        db.execute("CREATE TABLE IF NOT EXISTS relation_fact_migrations (contact_key TEXT PRIMARY KEY NOT NULL, migrated_at INTEGER NOT NULL)")
        // 彻底删除的条目记在这里：光删行不够，下次抽取还会抽出同一句话、同一个派生 id。
        db.execute("CREATE TABLE IF NOT EXISTS relation_fact_tombstones (contact_key TEXT NOT NULL, fact_id TEXT NOT NULL, " +
            "deleted_at INTEGER NOT NULL, PRIMARY KEY(contact_key, fact_id))")
        // 哈希键换不回聊天对象，提醒要点进那个聊天就得单独记一份；只在本机，不参与上传或分析。
        db.execute("CREATE TABLE IF NOT EXISTS relation_contact_dir (contact_key TEXT PRIMARY KEY NOT NULL, " +
            "talker TEXT NOT NULL, name TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL)")
        // 存下来的 AI 转述：只有模型结论，没有聊天素材；每会话最多 DigestArchive.MAX_PER_CONTACT 条。
        db.execute("CREATE TABLE IF NOT EXISTS group_digests (contact_key TEXT NOT NULL, digest_id TEXT NOT NULL, " +
            "created_at INTEGER NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(contact_key, digest_id))")
        db.execute("CREATE INDEX IF NOT EXISTS group_digests_contact ON group_digests(contact_key, created_at DESC)")
        // 情绪日聚合：只存标签和次数，不存任何原文；留 90 天。
        db.execute("CREATE TABLE IF NOT EXISTS emotion_day (session TEXT NOT NULL, day_key TEXT NOT NULL, " +
            "speaker TEXT NOT NULL, label TEXT NOT NULL, count INTEGER NOT NULL, updated_at INTEGER NOT NULL, " +
            "PRIMARY KEY(session, day_key, speaker, label))")
        // 旧库只有 talker 一列：补上名字，失败说明已经补过。
        runCatching { db.execute("ALTER TABLE relation_contact_dir ADD COLUMN name TEXT NOT NULL DEFAULT ''") }
        migrateLegacy()
    }

    /**
     * 条目表主键必须是 (contact_key, fact_id)。
     * 旧版只用 fact_id 作全库主键，A 和 B 都存「城市 / 住在杭州」时写 B 会挤掉 A；
     * 发现旧结构就地重建并搬运数据，索引由 init 里统一重建。
     */
    private fun ensureItemsTable() {
        val existing = runCatching {
            db.query("SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'relation_fact_items'")
        }.getOrNull()
        // 上次迁移在 RENAME 之后被打断时，数据只剩在这张孤儿表里：下面重建出空表就等于档案静默丢失。
        val orphan = legacyExists()
        if (existing == null) {
            transaction {
                db.execute(CREATE_ITEMS)
                if (orphan) moveLegacyItems(replace = true)
            }
            return
        }
        val normalized = existing.replace(" ", "").lowercase()
        if ("primarykey(contact_key,fact_id)" in normalized) {
            // 新表已经建好、但数据还留在 legacy 里：补搬一次，已有的行优先，只补缺的。
            if (orphan) transaction { moveLegacyItems(replace = false) }
            return
        }
        MoodLog.i("RELATION_FACT_ITEMS_MIGRATE legacy_primary=fact_id")
        // 四句必须同事务：中途失败会留下孤儿 legacy 表，或重建完的空表把旧条目盖掉。
        transaction {
            db.execute("ALTER TABLE relation_fact_items RENAME TO relation_fact_items_legacy")
            db.execute(CREATE_ITEMS)
            moveLegacyItems(replace = true)
        }
        MoodLog.i("RELATION_FACT_ITEMS_MIGRATED")
    }

    private fun legacyExists(): Boolean = runCatching {
        db.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'relation_fact_items_legacy'") != null
    }.getOrDefault(false)

    /** 把 legacy 表搬进新结构再删表；调用方负责套事务。[replace] 为 false 时已写进新表的行优先。 */
    private fun moveLegacyItems(replace: Boolean) {
        db.execute("INSERT OR " + (if (replace) "REPLACE" else "IGNORE") + " INTO relation_fact_items(fact_id, contact_key, status, kind, occurred_at, updated_at, payload) " +
            "SELECT fact_id, contact_key, status, kind, occurred_at, updated_at, payload FROM relation_fact_items_legacy")
        db.execute("DROP TABLE relation_fact_items_legacy")
        MoodLog.i("RELATION_FACT_ITEMS_LEGACY_RECOVERED replace=$replace")
    }

    /** 写回整批条目：删旧、插新、更新进度在同一个事务里，进程中途被杀不会留下空档案。 */
    private fun transaction(block: () -> Unit) {
        db.execute("BEGIN IMMEDIATE")
        try {
            block()
            db.execute("COMMIT")
        } catch (error: Throwable) {
            runCatching { db.execute("ROLLBACK") }
            throw error
        }
    }

    /** 旧版一行 JSON 拆成多条；迁移过的联系人记下来，不重复处理。 */
    private fun migrateLegacy() {
        val keys = runCatching { db.queryRows("SELECT contact_key FROM relation_facts") }.getOrDefault(emptyList())
        var contacts = 0
        var migrated = 0
        for (contactKey in keys) {
            if (db.query("SELECT 1 FROM relation_fact_migrations WHERE contact_key = ?", listOf(contactKey)) != null) continue
            val payload = db.query("SELECT payload FROM relation_facts WHERE contact_key = ?", listOf(contactKey))
            if (payload != null) {
                runCatching { JSONArray(payload) }.getOrNull()?.let { array ->
                    val facts = (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(RelationFact::decode) }
                    facts.forEach { upsert(contactKey, it) }
                    migrated += facts.size
                }
            }
            db.execute("INSERT OR REPLACE INTO relation_fact_migrations(contact_key, migrated_at) VALUES(?, ?)",
                listOf(contactKey, now().toString()))
            contacts++
        }
        // 只记条数，不记内容：日志会被导出。
        if (contacts > 0) MoodLog.i("RELATION_FACT_MIGRATED contacts=$contacts facts=$migrated")
    }

    private fun upsert(contactKey: String, fact: RelationFact) = synchronized(writeLock) {
        db.execute("INSERT OR REPLACE INTO relation_fact_items(fact_id, contact_key, status, kind, occurred_at, updated_at, payload) " +
            "VALUES(?, ?, ?, ?, ?, ?, ?)",
            listOf(fact.factId, contactKey, fact.status, fact.kind, fact.occurredAt.toString(),
                fact.updatedAt.toString(), fact.encode().toString()))
    }

    /** 上次提取的时间与最后一条消息，用来控制自动提取的频率。 */
    fun meta(key: ReplyContactKey): RelationMeta {
        val payload = db.query("SELECT last_at || ':' || last_message_id FROM relation_meta WHERE contact_key = ?",
            listOf(key.value)) ?: return RelationMeta()
        val parts = payload.split(':')
        return RelationMeta(parts.getOrNull(0)?.toLongOrNull() ?: 0, parts.getOrNull(1)?.toLongOrNull() ?: 0)
    }

    fun saveMeta(key: ReplyContactKey, meta: RelationMeta) {
        db.execute("INSERT OR REPLACE INTO relation_meta(contact_key, last_at, last_message_id) VALUES(?, ?, ?)",
            listOf(key.value, meta.lastAt.toString(), meta.lastMessageId.toString()))
    }

    /** 当前有效的事实；提示词注入和档案列表都用这个。 */
    fun list(key: ReplyContactKey): List<RelationFact> = rows(key, "status = 'active'")

    /** 含已作废、已完成，用于合并和排查。 */
    fun listAll(key: ReplyContactKey): List<RelationFact> = rows(key, null)

    /**
     * 聊天标题的小圆点用：这个会话有没有今天要处理的事、还有没有更远的待办。
     *
     * 只读本地库，不请求模型；talker 到 key 的映射来自整理时写下的 contact_dir，
     * 没有档案时返回 null，界面据此不显示圆点。
     */
    fun badge(talker: String, now: Long = System.currentTimeMillis()): ChatBadge? {
        if (talker.isBlank()) return null
        val key = contactKeyForTalker(talker) ?: return null
        val all = listAll(ReplyContactKey(key))
        val open = all.count { it.isOpen }
        val timed = all.filter { it.isOpen && it.isTimed && it.occurredAt > 0 }
        if (timed.isEmpty()) return ChatBadge(0, 0, open, 0)
        val due = timed.count { RelationDue.select(listOf(it), now).isNotEmpty() }
        return ChatBadge(due, timed.size - due, open, timed.size)
    }

    private fun contactKeyForTalker(talker: String): String? =
        db.query("SELECT contact_key FROM relation_contact_dir WHERE talker = ?", listOf(talker))
            ?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }

    /**
     * 读也进同一把 [writeLock]：整表写回是「先删、再逐条插回」，
     * 不加锁的读方会在这个窗口里看到空档案或半份档案。
     */
    private fun rows(key: ReplyContactKey, filter: String?): List<RelationFact> = synchronized(writeLock) {
        val where = if (filter == null) "contact_key = ?" else "contact_key = ? AND $filter"
        db.queryRows("SELECT payload FROM relation_fact_items WHERE $where ORDER BY updated_at DESC", listOf(key.value))
            .mapNotNull { payload -> runCatching { RelationFact.decode(JSONObject(payload)) }.getOrNull() }
    }

    /**
     * 「读全量 → 合并 → 整表写回」必须在同一把锁里完成。
     *
     * 分三步各拿一次锁时，自动整理用的是锁外读到的旧快照，写回会把用户刚在通知栏或面板里
     * 标的完成/彻底删除覆盖回来（条目重新变 active，又进待办和通知）。合并逻辑本身在内存里跑，
     * 不碰数据库，所以放在锁内代价可以接受。
     */
    fun mutate(key: ReplyContactKey, block: (List<RelationFact>) -> List<RelationFact>): List<RelationFact> =
        synchronized(writeLock) {
            val next = block(listAll(key))
            replace(key, next)
            next
        }

    /** 整体替换该联系人；传入的列表已经由 [RelationFacts.merge] 合并与裁剪。 */
    fun replace(key: ReplyContactKey, facts: List<RelationFact>) = synchronized(writeLock) {
        val ignored = ignored(key)
        transaction {
            db.execute("DELETE FROM relation_fact_items WHERE contact_key = ?", listOf(key.value))
            facts.filter { it.factId !in ignored }.forEach { upsert(key.value, it) }
        }
    }

    /**
     * 导出全部联系人的条目：旧版档案留在 App 的库里，微信进程启动时取走并写进自己的库。
     * 只读，不改动任何状态。
     */
    fun exportAll(): JSONObject {
        val root = JSONObject()
        db.queryRows("SELECT DISTINCT contact_key FROM relation_fact_items").forEach { contactKey ->
            if (!contactKey.matches(Regex("[0-9a-f]{64}"))) return@forEach
            val array = JSONArray()
            rows(ReplyContactKey(contactKey), null).forEach { array.put(it.encode()) }
            if (array.length() > 0) root.put(contactKey, array)
        }
        return root
    }

    /** 被彻底删除过的 fact_id；自动抽取写回时据此过滤，避免同一件事实反复复活。 */
    fun ignored(key: ReplyContactKey): Set<String> = runCatching {
        db.queryRows("SELECT fact_id FROM relation_fact_tombstones WHERE contact_key = ?", listOf(key.value)).toSet()
    }.getOrDefault(emptySet())

    /**
     * 彻底删除一条：删行并留下忽略标记。
     * 返回 false 表示这条已经不在（可能刚被重新整理过），界面应刷新而不是假装成功。
     */
    /** 写一条转述；超过上限时删掉最旧的，别让历史纪要把档案库撑大。 */
    /**
     * 写一条转述。
     *
     * 同一时段、同一天只留最新一条：写新的之前顺手清掉同槽的旧行。
     * 旧版按「文本 + 时段末尾时间」派生 id，同一个「今天 00:00 到现在」可能已经堆了几条。
     */
    /** 档案目录里的联系人，最近整理过的排在前面。 */
    fun contacts(limit: Int = 200): List<ContactRow> =
        db.queryRows("SELECT contact_key || '|' || talker || '|' || name FROM relation_contact_dir " +
            "ORDER BY updated_at DESC LIMIT ?", listOf(limit.coerceIn(1, 500).toString()))
            .mapNotNull { row ->
                val parts = row.split('|', limit = 3)
                if (parts.size < 3) null else ContactRow(parts[0], parts[1], parts[2])
            }

    /**
     * 跨会话搜档案事实与历史纪要（全局搜索的唯一入口）。
     *
     * 两个表结构不一样：事实有 status，纪要没有；排序键也不一样（updated_at / created_at）。
     * 所以分两条查询各取前 limit 条，再在内存里按时间合并——比拼 UNION 好读，
     * 也不会因为两边列数、列义对不齐而写错。
     *
     * payload 是 JSON 文本，整段 LIKE 就能命中里面的事实句子和纪要正文，
     * 不必为了搜索再拆一张全文表；名字和 talker 只有目录表有，
     * 用 LEFT JOIN 兜住「有档案但从没记过名字」的旧数据，那种行的名字是空串，由界面显示「未知会话」。
     */
    fun searchAll(query: String, limit: Int = 60): List<SearchHit> {
        val keyword = query.trim()
        // 空串一次库都不查：LIKE '%%' 会把整库拉出来，空输入框也没有搜索语义。
        if (keyword.isEmpty()) return emptyList()
        val capped = limit.coerceIn(1, SearchHit.MAX)
        // % 和 _ 是 LIKE 的通配符，用户搜「100%」时不该命中全部条目：先转义成普通字符。
        // 关键字一律走 ? 绑定，不拼进 SQL 文本，避免引号把语句截断。
        val escaped = keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val pattern = "%" + escaped + "%"
        val params = listOf(pattern, capped.toString())
        val facts = db.queryRows(
            "SELECT IFNULL(d.name, '') || char(31) || IFNULL(d.talker, '') || char(31) || i.payload " +
                "FROM relation_fact_items i LEFT JOIN relation_contact_dir d ON d.contact_key = i.contact_key " +
                "WHERE i.status = 'active' AND i.payload LIKE ? ESCAPE '\\' " +
                "ORDER BY i.updated_at DESC LIMIT ?",
            params).mapNotNull { decodeHit(it, keyword, digest = false) }
        val digests = db.queryRows(
            "SELECT IFNULL(d.name, '') || char(31) || IFNULL(d.talker, '') || char(31) || g.payload " +
                "FROM group_digests g LEFT JOIN relation_contact_dir d ON d.contact_key = g.contact_key " +
                "WHERE g.payload LIKE ? ESCAPE '\\' " +
                "ORDER BY g.created_at DESC, g.rowid DESC LIMIT ?",
            params).mapNotNull { decodeHit(it, keyword, digest = true) }
        // 两边各自有序，合并后再整体排一次，保证「最近整理过的」永远在最上面。
        return (facts + digests).sortedByDescending { it.at }.take(capped)
    }

    /**
     * 一行查询结果拆成 [SearchHit]。
     *
     * 分隔符用 char(31)（单元分隔符）：人名里基本不可能出现，而 payload 放在最后一列、
     * 只按前两个分隔符切，于是即使 JSON 正文里真带了分隔符也不会把名字切坏。
     * 解析不出正文的行直接跳过，脏数据不该让整次搜索失败。
     *
     * 这里还要再筛一次正文：LIKE 打的是整段 JSON，"kind"、"text"、"auto" 这些字段名和取值
     * 同样会命中，不筛就会出现「搜了词却看不到词」的行；纪要的时段标签（range）也算正文的一部分。
     * 代价是某个词只出现在字段名上时结果可能少于 limit，这比给出驴唇不对马嘴的条目好。
     */
    private fun decodeHit(row: String, keyword: String, digest: Boolean): SearchHit? {
        val parts = row.split(SEPARATOR, limit = 3)
        if (parts.size < 3) return null
        val payload = runCatching { JSONObject(parts[2]) }.getOrNull() ?: return null
        val text = payload.optString("text").trim()
        if (text.isEmpty()) return null
        if (!text.contains(keyword, ignoreCase = true) &&
            !payload.optString("range").contains(keyword, ignoreCase = true)) return null
        val at = if (digest) payload.optLong("created_at", 0) else payload.optLong("updated_at", 0)
        val kind = if (digest) SearchHit.DIGEST_KIND else payload.optString("kind").trim()
        return SearchHit(parts[0], parts[1], text, kind, at)
    }

    /**
     * 记一次情绪判定。
     *
     * Android 9 的 SQLite 不支持 upsert，所以先 INSERT OR IGNORE 再 UPDATE。
     * 顺手清掉 90 天前的行：只留计数，删了不影响任何档案。
     */
    fun recordEmotion(session: String, label: String, speaker: String,
        now: Long = System.currentTimeMillis()) = synchronized(writeLock) {
        if (session.isBlank() || label.isBlank()) return@synchronized
        val day = FactTimes.dayKey(now)
        db.execute("INSERT OR IGNORE INTO emotion_day(session, day_key, speaker, label, count, updated_at) " +
            "VALUES(?,?,?,?,0,?)", listOf(session, day, speaker, label, now.toString()))
        db.execute("UPDATE emotion_day SET count = count + 1, updated_at = ? " +
            "WHERE session = ? AND day_key = ? AND speaker = ? AND label = ?",
            listOf(now.toString(), session, day, speaker, label))
        // 清理按天做一次就够：每次分析都全表 DELETE 没有意义，这条表还没有 day_key 索引。
        val cutoff = FactTimes.dayKey(now - EmotionTrend.KEEP_DAYS * 24L * 3600_000L)
        if (lastEmotionPruneDay != cutoff) {
            lastEmotionPruneDay = cutoff
            db.execute("DELETE FROM emotion_day WHERE day_key < ?", listOf(cutoff))
        }
    }

    fun emotionDays(session: String, days: Int = 30, now: Long = System.currentTimeMillis()): List<EmotionDay> {
        if (session.isBlank()) return emptyList()
        val cutoff = FactTimes.dayKey(now - days.coerceIn(1, EmotionTrend.KEEP_DAYS) * 24L * 3600_000L)
        return db.queryRows("SELECT day_key || '|' || label || '|' || count || '|' || speaker " +
            "FROM emotion_day WHERE session = ? AND day_key >= ? ORDER BY day_key DESC", listOf(session, cutoff))
            .mapNotNull { row ->
                val parts = row.split('|', limit = 4)
                if (parts.size < 3) null
                else EmotionDay(parts[0], parts[1], parts[2].toIntOrNull() ?: 0, parts.getOrElse(3) { "" })
            }
    }

    fun saveDigest(key: ReplyContactKey, digest: StoredDigest) = synchronized(writeLock) {
        val day = FactTimes.dayKey(digest.createdAt.coerceAtLeast(1))
        rawDigests(key).filter {
            it.id != digest.id && it.rangeLabel == digest.rangeLabel &&
                FactTimes.dayKey(it.createdAt.coerceAtLeast(1)) == day
        }.forEach { stale ->
            db.execute("DELETE FROM group_digests WHERE contact_key = ? AND digest_id = ?",
                listOf(key.value, stale.id))
        }
        // 插入和裁剪放同一个事务；裁剪按 rowid 兜底，同一毫秒写入时刚写的那条不会被自己删掉。
        transaction {
            db.execute("INSERT OR REPLACE INTO group_digests(contact_key, digest_id, created_at, payload) VALUES(?,?,?,?)",
                listOf(key.value, digest.id, digest.createdAt.toString(), digest.encode().toString()))
            db.execute("DELETE FROM group_digests WHERE contact_key = ? AND digest_id NOT IN " +
                "(SELECT digest_id FROM group_digests WHERE contact_key = ? " +
                "ORDER BY created_at DESC, rowid DESC LIMIT ?)",
                listOf(key.value, key.value, DigestArchive.MAX_PER_CONTACT.toString()))
        }
        digest
    }

    private fun rawDigests(key: ReplyContactKey,
        limit: Int = DigestArchive.MAX_PER_CONTACT): List<StoredDigest> =
        db.queryRows("SELECT payload FROM group_digests WHERE contact_key = ? ORDER BY created_at DESC, rowid DESC LIMIT ?",
            listOf(key.value, limit.coerceIn(1, DigestArchive.MAX_PER_CONTACT).toString()))
            .mapNotNull { payload -> runCatching { StoredDigest.decode(JSONObject(payload)) }.getOrNull() }

    /**
     * 同一时段同一天只返回最新那条。
     *
     * 旧数据里同槽可能已经有多条（按文本派生 id 的时代留下的），读的时候收口，
     * 下次保存那条槽时会顺手把它们删掉。
     */
    fun digests(key: ReplyContactKey, limit: Int = DigestArchive.MAX_PER_CONTACT): List<StoredDigest> {
        val seen = HashSet<String>()
        return rawDigests(key).filter {
            seen.add(it.rangeLabel + "|" + FactTimes.dayKey(it.createdAt.coerceAtLeast(1)))
        }.take(limit.coerceIn(1, DigestArchive.MAX_PER_CONTACT))
    }

    /** 返回 false 表示这条已经不在：界面据此刷新，而不是假装删掉了。 */
    fun deleteDigest(key: ReplyContactKey, digestId: String): Boolean = synchronized(writeLock) {
        val exists = db.query("SELECT 1 FROM group_digests WHERE contact_key = ? AND digest_id = ?",
            listOf(key.value, digestId)) != null
        if (exists) {
            db.execute("DELETE FROM group_digests WHERE contact_key = ? AND digest_id = ?",
                listOf(key.value, digestId))
        }
        exists
    }

    fun delete(key: ReplyContactKey, factId: String): Boolean {
        if (!factId.matches(RelationFact.ID_PATTERN)) return false
        // 和后台整理共用一把锁：它在 replace 里先查后写，本函数没有锁时会把已删的行按旧 payload 写回来。
        return synchronized(writeLock) {
            val exists = db.query("SELECT 1 FROM relation_fact_items WHERE fact_id = ? AND contact_key = ?",
                listOf(factId, key.value)) != null
            if (!exists) return@synchronized false
            // 删行和记墓碑同一个事务：只成一半会让这条下次抽取又冒出来。
            transaction {
                db.execute("DELETE FROM relation_fact_items WHERE fact_id = ? AND contact_key = ?", listOf(factId, key.value))
                db.execute("INSERT OR REPLACE INTO relation_fact_tombstones(contact_key, fact_id, deleted_at) VALUES(?, ?, ?)",
                    listOf(key.value, factId, now().toString()))
            }
            true
        }
    }

    /** 手动重新加回一条时解除忽略：手动是明确意图，不该被上次的删除拦住。 */
    fun forget(key: ReplyContactKey, factId: String) {
        db.execute("DELETE FROM relation_fact_tombstones WHERE contact_key = ? AND fact_id = ?", listOf(key.value, factId))
    }

    /**
     * 手动改一条事实的状态（完成、否掉、恢复），返回是否真的写进去。
     *
     * 只按 fact_id + contact_key 精确匹配，不做模糊匹配；superseded 保持只读，
     * 否则会把已作废的旧约定重新翻出来，和新的那条同时出现在待办里。
     */
    fun setStatus(key: ReplyContactKey, factId: String, status: String): Boolean {
        if (status !in RelationFact.MANUAL_STATUSES || !factId.matches(RelationFact.ID_PATTERN)) return false
        // 读和写放在同一把锁里：后台整理正在 replace 整表时，先读后写会把已删的行按旧 payload 写回来。
        return synchronized(writeLock) {
            val payload = db.query("SELECT payload FROM relation_fact_items WHERE fact_id = ? AND contact_key = ?",
                listOf(factId, key.value)) ?: return@synchronized false
            val fact = runCatching { RelationFact.decode(JSONObject(payload)) }.getOrNull()
                ?: return@synchronized false
            if (fact.status == RelationFact.STATUS_SUPERSEDED) return@synchronized false
            // 已经处于目标状态就不重复写，避免每次点都刷新 updated_at 把排序搅乱。
            if (fact.status == status) return@synchronized true
            upsert(key.value, fact.copy(status = status, updatedAt = now()))
            true
        }
    }

    /**
     * 还原一条被作废的事实（改期前的旧约定、换工作前的旧说法）。
     * 同 kind 相近的现行条目会让位，避免还原后两条同义并存。
     */
    fun restore(key: ReplyContactKey, factId: String): Boolean {
        if (!factId.matches(RelationFact.ID_PATTERN)) return false
        val items = listAll(key)
        val target = items.firstOrNull { it.factId == factId } ?: return false
        if (target.status != RelationFact.STATUS_SUPERSEDED) return false
        val stamp = now()
        // 与合并时一致的阈值：时间型宽一点，静态条目严一点。
        val threshold = if (target.isTimed) 0.45 else 0.55
        val next = items.map { other ->
            when {
                other.factId == factId -> other.copy(status = RelationFact.STATUS_ACTIVE, updatedAt = stamp)
                other.isOpen && other.kind == target.kind &&
                    RelationFacts.similarity(other.text, target.text) >= threshold ->
                    other.copy(status = RelationFact.STATUS_SUPERSEDED, updatedAt = stamp)
                else -> other
            }
        }
        replace(key, next)
        MoodLog.i("RELATION_FACT_RESTORED kind=" + target.kind)
        return true
    }

    /** 手动补一条档案；类型和长度照抽取的同一套约束，重复添加同一句只会留下一条。 */
    fun addManual(key: ReplyContactKey, kind: String, text: String, occurredAt: Long = 0): List<RelationFact>? {
        val clean = text.trim()
        if (kind !in RelationFact.KINDS || clean.isEmpty() || clean.length > RelationFact.MAX_TEXT) return null
        val stamp = now()
        val fact = RelationFact(kind = kind, text = clean, evidenceTime = 0, updatedAt = stamp,
            source = "manual", confidence = 1.0, occurredAt = occurredAt.coerceAtLeast(0))
        // 手动添加视为"我要它回来"，先解除上次彻底删除留下的忽略。
        forget(key, fact.factId)
        // 已处理、已移出、已作废的相似旧条不再拦这一条。
        // 以前 merge 的「别复活」规则会把它整个 continue 掉，界面却照样报「已添加」，实际什么都没写。
        val threshold = if (fact.isTimed) 0.45 else 0.55
        val current = listAll(key)
        val cleaned = current.filterNot { previous ->
            previous.status in setOf(RelationFact.STATUS_DONE, RelationFact.STATUS_CANCELLED,
                RelationFact.STATUS_SUPERSEDED) && previous.kind == kind &&
                RelationFacts.similarity(previous.text, clean) >= threshold
        }
        replace(key, RelationFacts.merge(cleaned, listOf(fact), stamp))
        return list(key)
    }

    /**
     * 无绝对时间的「约定 / 重要日期」永远进不了待办（occurred_at=0），却会一直挂在档案里。
     *
     * 「晚点看下 PR」「下次经过看一眼」这类话抽不到具体时间，放 undatedExpireDays 天还是补不出，
     * 基本不会有下文；标成「已移出」（档案页可恢复），免得有效条目越攒越多、真要办的事被埋掉。
     * 返回处理的条数。
     */
    fun expireUndated(now: Long = System.currentTimeMillis()): Int {
        val placeholders = RelationFact.TIMED_KINDS.joinToString(",") { "?" }
        val cutoff = now - undatedExpireDays * 86_400_000L
        val stale = db.queryRows(
            "SELECT contact_key || char(1) || payload FROM relation_fact_items WHERE status = 'active' " +
                "AND kind IN ($placeholders) AND occurred_at <= 0 AND updated_at > 0 AND updated_at <= ?",
            RelationFact.TIMED_KINDS.toList() + cutoff.toString())
        if (stale.isEmpty()) return 0
        var changed = 0
        synchronized(writeLock) {
            for (row in stale) {
                val cut = row.indexOf('\u0001')
                if (cut <= 0) continue
                val fact = runCatching { RelationFact.decode(JSONObject(row.substring(cut + 1))) }.getOrNull()
                    ?: continue
                // 读和写之间可能被手动补上了时间，补过时间的不再算陈旧。
                if (!fact.isOpen || fact.occurredAt > 0 || fact.kind !in RelationFact.TIMED_KINDS) continue
                upsert(row.substring(0, cut), fact.copy(status = RelationFact.STATUS_CANCELLED, updatedAt = now))
                changed++
            }
        }
        if (changed > 0) MoodLog.i("RELATION_FACT_UNDATED_EXPIRED n=" + changed)
        return changed
    }

    /** 待办：带绝对时间的约定与重要日期，按时间先后排；过期不等于无效，由界面决定怎么显示。 */
    fun todos(key: ReplyContactKey): List<RelationFact> {
        val placeholders = RelationFact.TIMED_KINDS.joinToString(",") { "?" }
        return db.queryRows("SELECT payload FROM relation_fact_items WHERE contact_key = ? AND status = 'active' " +
            "AND kind IN ($placeholders) AND occurred_at > 0 ORDER BY occurred_at ASC",
            listOf(key.value) + RelationFact.TIMED_KINDS.toList())
            .mapNotNull { payload -> runCatching { RelationFact.decode(JSONObject(payload)) }.getOrNull() }
    }

    /**
     * 记住哈希键对应的聊天对象。提醒要点进那个聊天，光有 64 位哈希做不到。
     * 只写在本机这个库里，不进提示词、不写日志、不上传。
     */
    fun rememberContact(key: ReplyContactKey, talker: String, name: String = "") = synchronized(writeLock) {
        if (talker.isBlank() || talker.length > 256) return@synchronized
        // 名字查不到时保留上次存下的，不要用一个空串把备注名抹掉。
        val kept = name.trim().take(64).ifEmpty { contactName(key.value) }
        db.execute("INSERT OR REPLACE INTO relation_contact_dir(contact_key, talker, name, updated_at) " +
            "VALUES(?, ?, ?, ?)", listOf(key.value, talker, kept, now().toString()))
    }

    private fun contactName(contactKey: String): String =
        db.query("SELECT name FROM relation_contact_dir WHERE contact_key = ?", listOf(contactKey)).orEmpty()

    fun contactTalker(key: ReplyContactKey): String? = contactTalker(key.value)

    private fun contactTalker(contactKey: String): String? =
        db.query("SELECT talker FROM relation_contact_dir WHERE contact_key = ?", listOf(contactKey))

    /**
     * 所有还开着的时间型条目，按联系人哈希聚合。
     *
     * 和 [dueContacts] 不同：这里不收窄到「现在该提醒」的那几条，
     * 未来的约定也返回，关系温度用它算「悬着几条」「本周要处理几条」。
     */
    fun timedOpen(): Map<String, List<RelationFact>> {
        val placeholders = RelationFact.TIMED_KINDS.joinToString(",") { "?" }
        val rows = db.queryRows(
            "SELECT contact_key || ':' || payload FROM relation_fact_items " +
                "WHERE status = 'active' AND kind IN ($placeholders) AND occurred_at > 0",
            RelationFact.TIMED_KINDS.toList())
        val grouped = LinkedHashMap<String, MutableList<RelationFact>>()
        for (row in rows) {
            if (row.length < 66 || row[64] != ':') continue
            val contactKey = row.substring(0, 64)
            if (!contactKey.matches(Regex("[0-9a-f]{64}"))) continue
            val fact = runCatching { RelationFact.decode(JSONObject(row.substring(65))) }.getOrNull() ?: continue
            grouped.getOrPut(contactKey) { mutableListOf() } += fact
        }
        return grouped
    }

    /** 全部联系人的到期条目：进微信首页时用它统一提醒一次，不用先把每个聊天点一遍。 */
    fun dueContacts(now: Long = System.currentTimeMillis()): List<DueContact> {
        val placeholders = RelationFact.TIMED_KINDS.joinToString(",") { "?" }
        val rows = db.queryRows(
            "SELECT contact_key || ':' || payload FROM relation_fact_items " +
                "WHERE status = 'active' AND kind IN ($placeholders) AND occurred_at > 0",
            RelationFact.TIMED_KINDS.toList())
        val grouped = LinkedHashMap<String, MutableList<RelationFact>>()
        for (row in rows) {
            if (row.length < 66 || row[64] != ':') continue
            val contactKey = row.substring(0, 64)
            if (!contactKey.matches(Regex("[0-9a-f]{64}"))) continue
            val fact = runCatching { RelationFact.decode(JSONObject(row.substring(65))) }.getOrNull() ?: continue
            grouped.getOrPut(contactKey) { mutableListOf() } += fact
        }
        return grouped.mapNotNull { (contactKey, facts) ->
            val due = RelationDue.select(facts, now)
            if (due.isEmpty()) return@mapNotNull null
            DueContact(contactKey, contactTalker(contactKey), contactName(contactKey), due)
        }.sortedBy { it.facts.first().occurredAt }
    }

    /** 通知上的「标完成」一次改多条，返回真正改掉的条数。 */
    fun setStatusAll(key: ReplyContactKey, factIds: List<String>, status: String): Int =
        factIds.distinct().count { setStatus(key, it, status) }

    fun clear(key: ReplyContactKey) {
        // 先按目录把会话哈希算出来：下面删掉 contact_dir 之后就查不到 talker 了。
        val emotionSession = contactTalker(key.value)?.let { EmotionTrend.sessionOf(it) }
        // 八条 DELETE 要一起生效：中途失败会留下「条目清了、纪要还在」这种半清空的档案。
        // 事务必须和整理线程同一把锁：同一个连接上两个线程同时 BEGIN IMMEDIATE 会直接抛错。
        synchronized(writeLock) {
            transaction {
                db.execute("DELETE FROM relation_fact_items WHERE contact_key = ?", listOf(key.value))
                db.execute("DELETE FROM relation_facts WHERE contact_key = ?", listOf(key.value))
                db.execute("DELETE FROM relation_fact_migrations WHERE contact_key = ?", listOf(key.value))
                db.execute("DELETE FROM relation_fact_tombstones WHERE contact_key = ?", listOf(key.value))
                // 水位一起清掉，下次才会重新抽，否则清空后再也不更新。
                db.execute("DELETE FROM relation_meta WHERE contact_key = ?", listOf(key.value))
                db.execute("DELETE FROM relation_contact_dir WHERE contact_key = ?", listOf(key.value))
                // 历史纪要也是这个会话的档案，清空时不能留下 AI 结论。
                db.execute("DELETE FROM group_digests WHERE contact_key = ?", listOf(key.value))
                if (emotionSession != null) db.execute("DELETE FROM emotion_day WHERE session = ?", listOf(emotionSession))
            }
        }
    }

    fun clearAll() {
        // 和 clear 同理：清空全部跑在独立线程上，不拿锁就会和后台整理的 BEGIN IMMEDIATE 撞车。
        synchronized(writeLock) {
            transaction {
                db.execute("DELETE FROM relation_fact_items")
                db.execute("DELETE FROM relation_facts")
                db.execute("DELETE FROM relation_fact_migrations")
                db.execute("DELETE FROM relation_fact_tombstones")
                db.execute("DELETE FROM relation_meta")
                db.execute("DELETE FROM relation_contact_dir")
                db.execute("DELETE FROM group_digests")
                db.execute("DELETE FROM emotion_day")
            }
        }
    }

    override fun close() = db.close()

    private companion object {
        /** 拼行用的分隔符，和 SQL 里的 char(31) 必须是同一个字符。 */
        const val SEPARATOR = '\u001f'

        const val CREATE_ITEMS = "CREATE TABLE IF NOT EXISTS relation_fact_items (fact_id TEXT NOT NULL, " +
            "contact_key TEXT NOT NULL, status TEXT NOT NULL, kind TEXT NOT NULL, occurred_at INTEGER NOT NULL, " +
            "updated_at INTEGER NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(contact_key, fact_id))"
    }
}

object RelationFacts {
    const val LIMIT = 40
    private const val CLOSED_LIMIT = 20
    private const val SAME_TEXT = 0.55
    private const val SAME_EVENT_TEXT = 0.45

    /** 用户手动处理过的状态（完成、移出），自动整理不该覆盖。 */
    private val USER_SETTLED = setOf(RelationFact.STATUS_DONE, RelationFact.STATUS_CANCELLED)

    /** 单值维度：同 kind 出现多条时大概率有一条已经过时，档案页会提示。 */
    val SINGLE_VALUE_KINDS = setOf("工作", "城市", "称呼")

    /**
     * 合并后返回全部条目（含已作废）；调用方用 [RelationFact.isOpen] 过滤后再展示或注入。
     *
     * [keepStatus] 给导入与旧库迁移用：带的 status 原样保留，已处理/已作废的条目不会被复活成 active，
     * 也不参与「相似就合并」——那会把导入的历史记录改写成一条新事实。
     */
    fun merge(existing: List<RelationFact>, incoming: List<RelationFact>, now: Long,
        keepStatus: Boolean = false): List<RelationFact> {
        val result = existing.toMutableList()
        for (raw in incoming) {
            val fact = raw.copy(id = raw.factId,
                status = if (keepStatus) raw.status else RelationFact.STATUS_ACTIVE,
                updatedAt = if (raw.updatedAt > 0) raw.updatedAt else now)
            if (keepStatus && !fact.isOpen) {
                if (result.none { it.factId == fact.factId }) result += fact
                continue
            }
            // 用户手动标了完成或移出的条目，不再被自动整理拉回来。
            if (!keepStatus && suppressed(result, fact)) continue
            applyReplaces(result, fact, now)
            if (fact.isTimed) mergeTimed(result, fact, now) else mergeStatic(result, fact, now)
        }
        // 同一 fact_id 只能留一条。作废记录（superseded）不参与 suppressed 判定，
        // 同一句话、同一个日期被重新抽到时，新条目算出的派生 id 与那条作废记录完全相同；
        // replace 按列表顺序 INSERT OR REPLACE，排后面的作废记录会把新事实顶掉，
        // 结果是日志写着 saved=N、库里少一条。这里按「有效优先、最近更新优先」去重。
        val seen = HashSet<String>(result.size)
        return trim(result)
            .sortedWith(compareByDescending<RelationFact> { it.isOpen }.thenByDescending { it.updatedAt })
            .filter { seen.add(it.factId) }
    }

    /**
     * 用户已经处理过的条目（完成、移出）不该被下一次整理复活。
     * 时间型只在同一天才算同一件事：改到另一天是新约定，允许重新进待办。
     */
    private fun suppressed(result: List<RelationFact>, fact: RelationFact): Boolean = result.any { previous ->
        previous.status in USER_SETTLED && previous.kind == fact.kind &&
            similarity(previous.text, fact.text) >= (if (fact.isTimed) SAME_EVENT_TEXT else SAME_TEXT) &&
            (!fact.isTimed || fact.occurredAt <= 0 || previous.occurredAt <= 0 ||
                FactTimes.sameDay(previous.occurredAt, fact.occurredAt))
    }

    /** 模型明确说这条替换了哪条旧事实时直接作废旧条，不用等相似度凑够阈值。 */
    private fun applyReplaces(result: MutableList<RelationFact>, fact: RelationFact, now: Long) {
        val replaced = fact.replaces.trim()
        if (replaced.isEmpty()) return
        val index = result.indexOfFirst { it.isOpen && it.kind == fact.kind && it.factId != fact.factId &&
            (it.text == replaced || similarity(it.text, replaced) >= SAME_TEXT) }
        if (index >= 0) {
            result[index] = result[index].copy(status = RelationFact.STATUS_SUPERSEDED, updatedAt = now)
            MoodLog.i("RELATION_FACT_REPLACED kind=" + fact.kind)
        }
    }

    private fun mergeStatic(result: MutableList<RelationFact>, fact: RelationFact, now: Long) {
        val index = result.indexOfFirst { it.isOpen && it.kind == fact.kind && similarity(it.text, fact.text) >= SAME_TEXT }
        if (index >= 0) result[index] = updated(result[index], fact, now) else result += fact
    }

    /**
     * 时间型条目：同一天且描述接近算同一件事，直接覆盖；
     * 描述接近但时间变了（改到周日了）就把旧的标成 superseded，避免两条待办互相矛盾。
     */
    private fun mergeTimed(result: MutableList<RelationFact>, fact: RelationFact, now: Long) {
        val sameEvent = result.indexOfFirst {
            it.isOpen && it.kind == fact.kind && similarity(it.text, fact.text) >= SAME_EVENT_TEXT &&
                (fact.occurredAt <= 0 || it.occurredAt <= 0 || FactTimes.sameDay(it.occurredAt, fact.occurredAt))
        }
        if (sameEvent >= 0) {
            result[sameEvent] = updated(result[sameEvent], fact, now)
            return
        }
        val changed = result.indexOfFirst { it.isOpen && it.kind == fact.kind && similarity(it.text, fact.text) >= SAME_TEXT }
        if (changed >= 0) result[changed] = result[changed].copy(status = RelationFact.STATUS_SUPERSEDED, updatedAt = now)
        result += fact
    }

    /** 保留最初看到这条事实的时间，用来判断它有多旧。 */
    private fun updated(previous: RelationFact, fact: RelationFact, now: Long): RelationFact {
        // 手动添加的条目只允许人工改：自动整理撞到同一条时保留原文，免得被模型措辞覆盖。
        if (previous.source == "manual") return previous
        return fact.copy(
            id = previous.factId,
            // 同一件事被重新抽到、这次模型没给时间时，旧时间要留住：
            // 否则条目会从待办和标题圆点里无声蒸发（0 表示「没有时间语义」）。
            occurredAt = if (fact.occurredAt > 0) fact.occurredAt else previous.occurredAt,
            evidenceTime = when {
                previous.evidenceTime <= 0 -> fact.evidenceTime
                fact.evidenceTime <= 0 -> previous.evidenceTime
                else -> minOf(previous.evidenceTime, fact.evidenceTime)
            },
            updatedAt = now,
            source = fact.source,
            status = RelationFact.STATUS_ACTIVE,
            sourceChatMessageId = if (fact.sourceChatMessageId > 0) fact.sourceChatMessageId else previous.sourceChatMessageId,
        )
    }

    /** 有效事实按上限裁剪，作废记录单独留一小段便于回溯，不让它们挤掉有效条目。 */
    fun trim(facts: List<RelationFact>): List<RelationFact> {
        val open = facts.filter { it.isOpen }.sortedByDescending { it.updatedAt }.take(LIMIT)
        val closed = facts.filter { !it.isOpen }.sortedByDescending { it.updatedAt }.take(CLOSED_LIMIT)
        return (open + closed).sortedByDescending { it.updatedAt }
    }

    /** 二字组 Jaccard，"在一家游戏公司做运营" 和 "在游戏公司做运营" 能判成同一条。 */
    fun similarity(left: String, right: String): Double {
        val a = grams(left)
        val b = grams(right)
        if (a.isEmpty() || b.isEmpty()) return if (left == right) 1.0 else 0.0
        val intersection = a.count { it in b }
        return intersection.toDouble() / (a.size + b.size - intersection)
    }

    private fun grams(text: String): Set<String> {
        val clean = text.filter { it.isLetterOrDigit() }
        if (clean.length < 2) return if (clean.isEmpty()) emptySet() else setOf(clean)
        return (0 until clean.length - 1).map { clean.substring(it, it + 2) }.toSet()
    }
}
