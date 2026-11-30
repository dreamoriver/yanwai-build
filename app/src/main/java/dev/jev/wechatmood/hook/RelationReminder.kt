package dev.jev.wechatmood.hook

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.Looper
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.RelationFactBridge
import dev.jev.wechatmood.reply.DueContact
import dev.jev.wechatmood.reply.RelationDue
import dev.jev.wechatmood.reply.RelationFact
import dev.jev.wechatmood.reply.ReplyContactKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 约定到期的本地提醒。
 *
 * 两条触发线：进入这个私聊时检查一次；进入微信首页时把全部联系人扫一遍（15 分钟节流）。
 * 通知要写清「和谁、什么事、几点」——旧版只说「1 条约会今天到期」，点了还只落在微信首页，
 * 等于没有指向性。现在点通知直接进那个聊天，通知上还能一次标记完成或稍后再提。
 *
 * 局限写在明处：档案存在微信自己的库里，微信进程不在时不发通知。
 */
internal object RelationReminder {
    private const val CHANNEL_ID = "yanwai_relation_todo"
    private const val CHANNEL_NAME = "关系档案提醒"
    private const val PREFS = "yanwai_relation_notice"
    private const val KEY_LAST_SCAN = "last_global_scan"
    private const val NOTICE_BASE = 1100
    private const val SUMMARY_ID = 1099
    /**
     * 旧版清理用的占位 id：落在槽位区（1101–1612）之前，cancel 它不会碰到任何在用通知。
     * 历史版本真正发过通知的 id 是 1101（= NOTICE_BASE + 1），怎么安全清见 [cancelLegacy]。
     */
    private const val LEGACY_NOTICE_ID = 1098
    private const val MAX_NOTICES = 5
    private const val SLOT_COUNT = 512
    private const val SNOOZE_MINUTES = 60
    private const val GLOBAL_THROTTLE_MS = 15 * 60_000L
    private const val GLOBAL_DELAY_MS = 3_000L
    private const val GROUP = "yanwai_relation_todo_group"

    /** 微信进程内第一次回主界面要强制扫一次，之后才走 15 分钟节流。 */
    @Volatile private var firstGlobalScan = true
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pending: Runnable? = null

    /** 单聊路径：刚打开聊天或刚整理完，看一眼今天有没有到期的。 */
    suspend fun check(context: Context, key: ReplyContactKey, talker: String?, facts: List<RelationFact>) {
        val now = System.currentTimeMillis()
        val due = RelationDue.notifiable(facts, now)
        RelationBadge.update(context, talker, due.size, openTimed(facts))
        if (snoozed(context, key.value, now)) {
            MoodLog.i("RELATION_REMIND_SKIP_SNOOZED")
            return
        }
        if (due.isEmpty()) {
            cancel(context, key)
            // 到期的都处理完了要把提醒指纹一起清掉（refresh 一直这么做，这里之前漏了）：
            // 留着指纹，用户随后在待办里还原同一条时算出的指纹与残留的相同，
            // markNotified 直接返回 false，当天再也不会提醒。
            clearNotified(context, key.value)
            return
        }
        if (!markNotified(context, key.value, due, now)) return
        notify(context, key.value, talker, nameFor(talker).orEmpty(), due, now)
    }

    /**
     * 状态被改过之后重算一次：全部完成了就把通知撤掉，还有别的就按新内容重发。
     *
     * 之前只在「检查」时撤通知，所以在面板里把条目标成已完成，通知栏里那条会一直挂着。
     */
    suspend fun refresh(context: Context, key: ReplyContactKey, talker: String?) {
        val facts = withContext(Dispatchers.IO) {
            runCatching { RelationFactBridge.load(context, key) }.getOrDefault(emptyList())
        }
        val now = System.currentTimeMillis()
        val due = RelationDue.notifiable(facts, now)
        RelationBadge.update(context, talker, due.size, openTimed(facts))
        if (due.isEmpty()) {
            cancel(context, key)
            clearNotified(context, key.value)
            return
        }
        // 用户按过「一小时后」：这次只更新角标，别把通知立刻又弹回来、顺手抹掉延后。
        if (snoozed(context, key.value, now)) {
            MoodLog.i("RELATION_REMIND_REFRESH_SNOOZED")
            return
        }
        notify(context, key.value, talker, nameFor(talker).orEmpty(), due, now)
    }

    /**
     * 非 suspend 版本，给广播接收器用：通知上点「标记完成」之后要重算角标与通知，
     * 以前那条路径只改库，角标停在「提醒」、别的到期条目也不再重发。
     */
    fun refreshAsync(context: Context, key: ReplyContactKey, talker: String?) {
        val app = context.applicationContext ?: context
        scope.launch {
            runCatching { refresh(app, key, talker) }
                .onFailure { MoodLog.w("RELATION_REMIND_REFRESH_FAILED " + it.javaClass.simpleName) }
        }
    }

    /**
     * 清掉 2.9.142 之前的通知残留。
     *
     * 旧版本把 id 写死成 1101，正好等于现在的槽位 1（NOTICE_BASE + 1）。所以不能无条件
     * cancel(1101)：槽位 1 现在可能正挂着某个联系人的提醒，撤掉就是「提醒凭空消失」。
     *
     * 取舍：只有槽位表里 1 号槽没人占（nkey_1 为空）时才去清 1101——这时 1101 不可能是本进程
     * 写的新通知（新通知一定先占槽位）。一旦 1 号槽分给了别人，新旧同 id，下一次 notify 本身
     * 就会把旧内容覆盖掉，不清也不会留残留。槽位表已经是一个持久化的「已分配 id 集合」，
     * 比进程内记一份 Set 更准：进程重启后照样能判断。
     */
    fun cancelLegacy(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { manager.cancel(LEGACY_NOTICE_ID) }
        // 1101 才是旧版本真正发过通知的 id；槽位 1 有人占着时跳过，避免误伤新通知。
        val owner = slotOwner(context, 1)
        if (owner == null) {
            runCatching { manager.cancel(NOTICE_BASE + 1) }
            MoodLog.i("RELATION_REMIND_LEGACY_CLEARED slot1=free")
        } else {
            MoodLog.i("RELATION_REMIND_LEGACY_SKIP slot1=used")
        }
    }

    /** 槽位当前的占用者；null 表示没人占。读不出来时给个占位串，当成「有人占」，宁可不清理也不误伤。 */
    private fun slotOwner(context: Context, slot: Int): String? = try {
        prefs(context).getString("nkey_" + slot, null)?.takeIf { it.isNotEmpty() }
    } catch (error: Throwable) {
        "unknown"
    }

    private fun openTimed(facts: List<RelationFact>): Int =
        facts.count { it.isOpen && it.isTimed && it.occurredAt > 0 }

    /**
     * 「稍后提醒」：撤掉当前通知，到点之后下一次检查再弹。
     *
     * 不挂 AlarmManager：微信进程一死，动态注册的接收器和闹钟就都不在了。这里只记一个时间点，
     * 顺手把当天的提醒指纹清掉，用户下次进微信（或进这个聊天）过了时间自然会重新提醒。
     */
    fun snooze(context: Context, contactKey: String, minutes: Int, noticeId: Int) {
        val span = minutes.coerceIn(1, 24 * 60)
        snoozeUntil(context, contactKey, System.currentTimeMillis() + span * 60_000L, noticeId)
        MoodLog.i("RELATION_REMIND_SNOOZE minutes=$span")
    }

    /**
     * 延后到一个绝对时刻。
     *
     * 「1 小时后」用分钟够用，「明早 9 点」不行：跨过零点后天数会变，按分钟算容易差一小时。
     * 这里仍只记一个时间点，不挂 AlarmManager——微信进程一死，闹钟和动态接收器都不在了。
     */
    fun snoozeUntil(context: Context, contactKey: String, until: Long, noticeId: Int) {
        val capped = until.coerceAtMost(System.currentTimeMillis() + 24 * 60 * 60_000L)
        prefs(context).edit().putLong(snoozeKey(contactKey), capped).remove(stampKey(contactKey)).apply()
        if (noticeId > 0) {
            runCatching {
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancel(noticeId)
            }
        }
    }

    /** 「明早」：还没到 9 点就是今天 9 点，过了就是明天 9 点——凌晨按稍后不该推到后天。 */
    private fun nextMorning(now: Long = System.currentTimeMillis()): Long {
        val cal = java.util.Calendar.getInstance().apply {
            timeInMillis = now
            set(java.util.Calendar.HOUR_OF_DAY, 9)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= now) cal.add(java.util.Calendar.DAY_OF_MONTH, 1)
        return cal.timeInMillis
    }

    private fun clearNotified(context: Context, contactKey: String) {
        runCatching { prefs(context).edit().remove(stampKey(contactKey)).apply() }
    }

    /**
     * 全局路径：进微信首页时扫一遍。
     * 之前只在进入那个私聊时才检查，等于「你正好去找他」才提醒，和提醒的本意相反。
     */
    suspend fun checkAll(context: Context, force: Boolean = false) {
        if (force) {
            // 微信进程启动后第一次回主界面：不受 15 分钟节流影响，先把积压的提醒弹出来。
            runCatching { prefs(context).edit().putLong(KEY_LAST_SCAN, System.currentTimeMillis()).apply() }
            firstGlobalScan = false
        } else if (!takeGlobalSlot(context)) {
            return
        }
        val now = System.currentTimeMillis()
        // 顺带清理放太久仍没有绝对时间的约定：它们进不了待办，留着只会把「有效 N 条」撑大。
        withContext(Dispatchers.IO) {
            runCatching { RelationFactBridge.expireUndated(context) }
                .onSuccess { if (it > 0) MoodLog.i("RELATION_REMIND_PRUNE_UNDATED n=" + it) }
        }
        val groups = withContext(Dispatchers.IO) {
            runCatching { RelationFactBridge.dueContacts(context) }.getOrDefault(emptyList())
        }.filter { !snoozed(context, it.key, now) }
        if (groups.isEmpty()) {
            MoodLog.i("RELATION_REMIND_ALL nothing_due")
            return
        }
        val resolved = fillMissing(context, groups)
        val names = names(resolved.mapNotNull { it.talker })
        fun label(group: DueContact) = displayName(
            group.name.ifBlank { group.talker?.let { names[it] }.orEmpty() }, group.talker)
        resolved.forEach { RelationBadge.updateDue(context, it.talker, it.facts.size) }
        // 先判重、再截断、最后只给真要弹的那几条落指纹：旧写法对全部到期联系人都写指纹，
        // 第 6 个起当天再也拿不到通知（等于被静默吞掉）。没弹出去的下次扫描继续排队。
        val fresh = resolved.filter { !alreadyNotified(context, it.key, it.facts, now) }
        if (fresh.isEmpty()) {
            MoodLog.i("RELATION_REMIND_ALL nothing_new contacts=" + resolved.size)
            return
        }
        val shown = fresh.take(MAX_NOTICES)
        val posted = shown.filter { markNotified(context, it.key, it.facts, now) }
        for (group in posted) {
            notify(context, group.key, group.talker, label(group), group.facts, now)
        }
        if (posted.size > 1) notifySummary(context, posted.map { label(it) })
        MoodLog.i("RELATION_REMIND_ALL contacts=" + resolved.size + " posted=" + posted.size +
            " summary=" + (posted.size > 1) + " overflow=" + (fresh.size - shown.size))
    }

    /**
     * 旧档案没记过聊天对象：提醒叫不出名字，也点不进会话。
     * 这里按 rcontact 反解一次并补写目录；解不出来就退回「待办」，不编名字。
     */
    private suspend fun fillMissing(context: Context, groups: List<DueContact>): List<DueContact> {
        val missingGroups = groups.filter { it.talker.isNullOrBlank() }
        if (missingGroups.isEmpty()) return groups
        // 档案里存过的依据消息是最好的线索：它能反查到当初是哪段聊天。
        val evidence = missingGroups.associate { group ->
            group.key to group.facts.mapNotNull { it.sourceChatMessageId }.filter { it > 0 }.distinct()
        }
        val found = withContext(Dispatchers.IO) {
            runCatching { ReplyDatabaseHistory.resolveContacts(evidence.keys, evidence) }.getOrDefault(emptyMap())
        }
        if (found.isEmpty()) return groups
        for ((key, pair) in found) {
            val contactKey = runCatching { ReplyContactKey(key) }.getOrNull() ?: continue
            RelationFactBridge.rememberContact(context, contactKey, pair.first, pair.second)
        }
        return groups.map { group ->
            val hit = found[group.key] ?: return@map group
            group.copy(talker = group.talker ?: hit.first, name = group.name.ifBlank { hit.second })
        }
    }

    /** 进微信首页时排一次：延迟几秒避开首帧，重复调用作废上一次。 */
    fun scheduleGlobalCheck(context: Context) {
        cancelPending()
        val app = context.applicationContext
        val force = firstGlobalScan
        val job = Runnable {
            pending = null
            scope.launch {
                runCatching { checkAll(app, force) }
                    .onFailure { MoodLog.w("RELATION_REMIND_ALL_FAILED " + it.javaClass.simpleName) }
            }
        }
        pending = job
        handler.postDelayed(job, GLOBAL_DELAY_MS)
    }

    fun cancelPending() {
        pending?.let { handler.removeCallbacks(it) }
        pending = null
    }

    fun cancel(context: Context, key: ReplyContactKey) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val id = existingNoticeId(context, key.value) ?: return
        runCatching { manager.cancel(id) }
    }

    private fun notify(context: Context, contactKey: String, talker: String?, name: String,
        facts: List<RelationFact>, now: Long) {
        // 没给通知权限时 notify 会被静默丢掉，日志里一点痕迹都没有；这里先判一次，好排查。
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(context,
                android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            MoodLog.w("RELATION_REMIND_NO_PERMISSION")
            return
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureChannel(manager)
        val shown = facts.take(RelationDue.MAX_ITEMS)
        val rest = facts.size - shown.size
        val lines = shown.map { RelationDue.line(it, now) }
        val big = if (rest > 0)
            lines.joinToString("\n") + "\n还有 " + rest + " 条，进聊天后从「附加 · 待办」查看"
        else lines.joinToString("\n")
        val noticeId = noticeId(context, contactKey)
        val title = title(name, talker)
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(lines.firstOrNull().orEmpty())
            .setStyle(Notification.BigTextStyle().bigText(big))
            .setGroup(GROUP)
            .setAutoCancel(true)
            .setContentIntent(openIntent(context, contactKey, talker, noticeId))
        // 通知按钮在个别 ROM 上会抛错；抛了就退化成纯点击，不影响提醒本身。
        runCatching {
            builder.addAction(Notification.Action.Builder(
                Icon.createWithResource("android", android.R.drawable.ic_menu_agenda),
                if (facts.size > 1) "全部标记完成" else "标记完成",
                doneIntent(context, contactKey, talker, facts, noticeId)).build())
        }.onFailure { MoodLog.w("RELATION_REMIND_ACTION_FAILED " + it.javaClass.simpleName) }
        runCatching {
            builder.addAction(Notification.Action.Builder(
                Icon.createWithResource("android", android.R.drawable.ic_menu_recent_history),
                "1 小时后",
                snoozeIntent(context, contactKey, noticeId, 60)).build())
        }.onFailure { MoodLog.w("RELATION_REMIND_ACTION_FAILED " + it.javaClass.simpleName) }
        // 跨天的约会在白天看不到，「明早」是第二个延后档；按绝对时刻传，不按分钟换算。
        runCatching {
            builder.addAction(Notification.Action.Builder(
                Icon.createWithResource("android", android.R.drawable.ic_menu_agenda),
                "明早 9 点",
                snoozeIntent(context, contactKey, noticeId, 0, nextMorning())).build())
        }.onFailure { MoodLog.w("RELATION_REMIND_ACTION_FAILED " + it.javaClass.simpleName) }
        prefs(context).edit().remove(snoozeKey(contactKey)).apply()
        runCatching { manager.notify(noticeId, builder.build()) }
            .onFailure { MoodLog.w("RELATION_REMIND_NOTIFY_FAILED " + it.javaClass.simpleName) }
        // 日志只记条数与是否拿到名字，不记名字本身：这份日志会被导出。
        MoodLog.i("RELATION_REMIND posted items=" + facts.size + " named=" + name.isNotBlank() +
            " talker=" + (talker != null))
    }

    /**
     * 多联系人时的汇总条：详细通知只发得下几条，剩下的不能凭空消失。
     * 点汇总回到微信首页，逐个点开各自的详细通知。
     */
    private fun notifySummary(context: Context, names: List<String>) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureChannel(manager)
        val unique = names.filter { it.isNotBlank() }.distinct()
        val unnamed = names.count { it.isBlank() }
        val head = unique.take(6).joinToString("、")
        val tail = if (unique.size > 6) "等 " + unique.size + " 位联系人" else ""
        val fallback = if (unnamed > 0) (if (unique.isEmpty()) "" else "、") + "还有 $unnamed 位没对上名字" else ""
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("待办 · " + names.size + " 位联系人")
            .setContentText((head + tail + fallback).ifBlank { "有到期的约定与重要日期" })
            .setStyle(Notification.BigTextStyle().bigText(
                (unique.joinToString("、") + fallback).ifBlank { "有到期的约定与重要日期" } +
                    "\n点开各自的提醒可以直接进聊天"))
            .setGroup(GROUP)
            .setGroupSummary(true)
            .setAutoCancel(true)
            .setContentIntent(openIntent(context, "", null, SUMMARY_ID))
        runCatching { manager.notify(SUMMARY_ID, builder.build()) }
            .onFailure { MoodLog.w("RELATION_REMIND_SUMMARY_FAILED " + it.javaClass.simpleName) }
    }

    /** 名字、微信号都没有时至少写「待办」，不再出现「未获取备注名」这种说了等于没说的标题。 */
    private fun title(name: String, talker: String?): String {
        val shown = displayName(name, talker)
        return if (shown.isBlank()) "待办" else "待办 · " + shown
    }

    /** 备注名 → 微信昵称（由 contactNames 解析）→ 微信号/wxid，逐级回退。 */
    private fun displayName(name: String, talker: String?): String {
        val clean = name.trim()
        if (clean.isNotEmpty()) return clean
        val id = talker?.trim().orEmpty()
        if (id.isEmpty()) return ""
        return if (id.length > 24) id.take(24) + "…" else id
    }

    /**
     * 点通知进那个聊天。
     *
     * 先回到模块自己的接收器，再在微信进程里 startActivity：LauncherUI 那套
     * 「带 Chat_User 的 extra」在这版微信上会被忽略，落到首页；ChattingUI 才是现在的入口。
     */
    private fun openIntent(context: Context, contactKey: String, talker: String?, noticeId: Int): PendingIntent {
        val intent = Intent(RelationTodoActions.ACTION_OPEN)
            .setPackage("com.tencent.mm")
            .putExtra(RelationTodoActions.EXTRA_KEY, contactKey)
            .putExtra(RelationTodoActions.EXTRA_TALKER, talker)
            .putExtra(RelationTodoActions.EXTRA_NOTICE, noticeId)
        return PendingIntent.getBroadcast(context, noticeId, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun doneIntent(context: Context, contactKey: String, talker: String?,
        facts: List<RelationFact>, noticeId: Int): PendingIntent {
        val intent = Intent(RelationTodoActions.ACTION_DONE)
            .setPackage("com.tencent.mm")
            .putExtra(RelationTodoActions.EXTRA_KEY, contactKey)
            .putExtra(RelationTodoActions.EXTRA_IDS, facts.joinToString(",") { it.factId })
            .putExtra(RelationTodoActions.EXTRA_TALKER, talker)
            .putExtra(RelationTodoActions.EXTRA_NOTICE, noticeId)
        return PendingIntent.getBroadcast(context, noticeId, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun snoozeIntent(context: Context, contactKey: String, noticeId: Int,
        minutes: Int = SNOOZE_MINUTES, until: Long = 0L): PendingIntent {
        val intent = Intent(RelationTodoActions.ACTION_SNOOZE)
            .setPackage("com.tencent.mm")
            .putExtra(RelationTodoActions.EXTRA_KEY, contactKey)
            .putExtra(RelationTodoActions.EXTRA_NOTICE, noticeId)
            .putExtra(RelationTodoActions.EXTRA_MINUTES, minutes)
            .putExtra(RelationTodoActions.EXTRA_UNTIL, until)
        // 两个延后档要不同的 requestCode；requestCode 必须对 (通知, 档位) 唯一。
        // 原来用 noticeId+1/+2，slot1 的「明早」和 slot2 的「1 小时后」会撞成同一个
        // PendingIntent（filterEquals 不比较 extras），点 A 会延后 B 并取消 B 的通知。
        val code = noticeId * 2 + if (until > 0) 1 else 0
        return PendingIntent.getBroadcast(context, code, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun ensureChannel(manager: NotificationManager) {
        if (android.os.Build.VERSION.SDK_INT < 26) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, CHANNEL_NAME,
            NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "约定与重要日期的到期提醒，点开直接进对应聊天"
        })
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun stampKey(contactKey: String) = "stamp_" + contactKey

    private fun snoozeKey(contactKey: String) = "snooze_" + contactKey

    private fun snoozed(context: Context, contactKey: String, now: Long): Boolean =
        prefs(context).getLong(snoozeKey(contactKey), 0) > now

    /**
     * 每个联系人一个固定通知 id，存在本机偏好里。
     *
     * 原来用 `hashCode and 0x3FF` 现算，1024 个桶里两个联系人撞上就会互相覆盖，
     * 而且撞了只表现为「一条提醒莫名其妙不见了」。现在按槽位分配，
     * 满了就回收最久没用的那个，仍写成 1100+槽位，旧版本的通知 id 不会被误认。
     */
    private fun noticeId(context: Context, contactKey: String): Int {
        val prefs = prefs(context)
        val known = prefs.getInt("nid_" + contactKey, 0)
        if (known in 1..SLOT_COUNT && prefs.getString("nkey_" + known, null) == contactKey) {
            prefs.edit().putLong("nused_" + known, System.currentTimeMillis()).apply()
            return NOTICE_BASE + known
        }
        val now = System.currentTimeMillis()
        var free = 0
        var oldestSlot = 1
        var oldestAt = Long.MAX_VALUE
        for (slot in 1..SLOT_COUNT) {
            val owner = prefs.getString("nkey_" + slot, null)
            if (owner == null) {
                free = slot
                break
            }
            val used = prefs.getLong("nused_" + slot, 0)
            if (used < oldestAt) {
                oldestAt = used
                oldestSlot = slot
            }
        }
        if (free == 0) {
            free = oldestSlot
            val owner = prefs.getString("nkey_" + free, null)
            if (!owner.isNullOrEmpty()) {
                runCatching {
                    (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                        ?.cancel(NOTICE_BASE + free)
                }
                prefs.edit().remove("nid_" + owner).apply()
            }
        }
        prefs.edit()
            .putInt("nid_" + contactKey, free)
            .putString("nkey_" + free, contactKey)
            .putLong("nused_" + free, now)
            .apply()
        return NOTICE_BASE + free
    }

    private fun existingNoticeId(context: Context, contactKey: String): Int? {
        val prefs = prefs(context)
        val slot = prefs.getInt("nid_" + contactKey, 0)
        if (slot in 1..SLOT_COUNT && prefs.getString("nkey_" + slot, null) == contactKey) {
            return NOTICE_BASE + slot
        }
        return null
    }

    /** 只判重、不落指纹：先把真正弹得出去的几条挑出来，落指纹留给 [markNotified]。 */
    private fun alreadyNotified(context: Context, contactKey: String, due: List<RelationFact>, now: Long): Boolean =
        runCatching { prefs(context).getString(stampKey(contactKey), null) == RelationDue.stampKey(due, now) }
            .getOrDefault(false)

    /** 指纹带日期、逾期档位和条目 id：同一批同一档只提醒一次；当天又新增一条会重新提醒。 */
    private fun markNotified(context: Context, contactKey: String, due: List<RelationFact>, now: Long): Boolean =
        runCatching {
            val prefs = prefs(context)
            val stamp = RelationDue.stampKey(due, now)
            if (prefs.getString(stampKey(contactKey), null) == stamp) return@runCatching false
            prefs.edit().putString(stampKey(contactKey), stamp).apply()
            true
        }.getOrDefault(false)

    private fun takeGlobalSlot(context: Context): Boolean = runCatching {
        val prefs = prefs(context)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_LAST_SCAN, 0) < GLOBAL_THROTTLE_MS) return@runCatching false
        prefs.edit().putLong(KEY_LAST_SCAN, now).apply()
        true
    }.getOrDefault(false)

    private suspend fun nameFor(talker: String?): String? {
        if (talker.isNullOrBlank()) return null
        return names(listOf(talker))[talker]
    }

    private suspend fun names(talkers: List<String>): Map<String, String> {
        if (talkers.isEmpty()) return emptyMap()
        return withContext(Dispatchers.IO) {
            val direct = runCatching { ReplyDatabaseHistory.contactNames(talkers) }.getOrDefault(emptyMap())
            val groups = runCatching { ReplyDatabaseHistory.groupNames(talkers) }.getOrDefault(emptyMap())
            direct + groups
        }
    }
}
