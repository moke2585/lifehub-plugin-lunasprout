package com.lifehub.app.plugins

import com.lifehub.app.plugin.runtime.PluginModule
import com.lifehub.app.plugin.runtime.dataSourceKey
import com.lifehub.app.plugin.runtime.readAllRecords
import com.lifehub.pluginapi.PluginAction
import com.lifehub.pluginapi.PluginActionContext
import com.lifehub.pluginapi.PluginActionHandler
import com.lifehub.pluginapi.PluginActionResult
import com.lifehub.pluginapi.PluginAiToolCallRequest
import com.lifehub.pluginapi.PluginAiToolCallResponse
import com.lifehub.pluginapi.PluginAiToolErrorCodes
import com.lifehub.pluginapi.PluginAiToolErrorPayload
import com.lifehub.pluginapi.PluginAiToolResultPayload
import com.lifehub.pluginapi.PluginButtonEmphasis
import com.lifehub.pluginapi.PluginCalendarData
import com.lifehub.pluginapi.PluginCalendarDay
import com.lifehub.pluginapi.PluginCalendarLegend
import com.lifehub.pluginapi.PluginCalendarMark
import com.lifehub.pluginapi.PluginCalendarMarkStyle
import com.lifehub.pluginapi.PluginCalendarTone
import com.lifehub.pluginapi.PluginConfirmDialog
import com.lifehub.pluginapi.PluginDataAction
import com.lifehub.pluginapi.PluginDataItem
import com.lifehub.pluginapi.PluginDataLimits
import com.lifehub.pluginapi.PluginDataResult
import com.lifehub.pluginapi.PluginMetric
import com.lifehub.pluginapi.PluginPageDataContext
import com.lifehub.pluginapi.PluginPageDataHandler
import com.lifehub.pluginapi.PluginHostProtocol
import com.lifehub.pluginapi.PluginSchedule
import com.lifehub.pluginapi.PluginScheduledNotification
import com.lifehub.pluginapi.PluginScheduledTaskResult
import com.lifehub.pluginapi.PluginStorage
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import kotlin.random.Random
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 个人基础设置；单条记录，id 固定为 default。 */
@Serializable
internal data class CycleProfile(
    val defaultCycleDays: Int = DEFAULT_CYCLE_DAYS,
    val defaultPeriodDays: Int = DEFAULT_PERIOD_DAYS,
    val birthYear: Int? = null,
    val weightKg: Double? = null,
    val updatedAt: String = "",
)

/** 一次经期记录；endDate 为 null 表示进行中。 */
@Serializable
internal data class CycleRecord(
    val id: String,
    /** 经期开始日，yyyy-MM-dd。 */
    val startDate: String,
    /** 经期结束日；进行中为 null。 */
    val endDate: String? = null,
    /** 记录创建时系统给出的预测开始日，用于统计偏差。 */
    val predictedStartDate: String? = null,
    /** 预测来源：baseline / adaptive / nn。 */
    val predictionSource: String = PREDICTION_BASELINE,
    /** 预测时使用的周期天数，默认周期被改动后偏差仍可复算。 */
    val predictionCycleDays: Int? = null,
    val note: String = "",
    val createdAt: String = "",
    val updatedAt: String = "",
)

/** 提醒设置；保存在独立集合，单条记录 id 固定为 default。 */
@Serializable
internal data class ReminderSettings(
    val enabled: Boolean = false,
    val hour: Int = 9,
    val minute: Int = 0,
    val mode: String = REMINDER_MODE_CYCLE,
)

/** 当前所处阶段：经期、经前、排卵期（估算）与日常。 */
internal enum class CyclePhase { PERIOD, PRE_PERIOD, OVULATION, GENERAL }

internal data class CyclePhaseInfo(
    val phase: CyclePhase,
    /** 经期第几天；非经期为 null。 */
    val periodDay: Int? = null,
    /** 距预计开始天数；负数表示预计已推迟，没有预测时为 null。 */
    val daysUntilNext: Int? = null,
)

/** 派生计算：全部实时计算，不落库，避免历史数据漂移。 */
internal object CycleCalculator {

    /** 实际经期天数：已结束为（结束 - 开始）+ 1；进行中为（今天 - 开始）+ 1。 */
    fun periodDays(record: CycleRecord, today: LocalDate): Int {
        val start = parseDate(record.startDate) ?: return 0
        val end = record.endDate?.let { parseDate(it) } ?: today
        return (ChronoUnit.DAYS.between(start, end) + 1).toInt().coerceAtLeast(1)
    }

    /** 实际周期天数：与上一条记录开始日的间隔；首条记录为 null。 */
    fun cycleDays(previous: CycleRecord?, current: CycleRecord): Int? {
        val prev = previous?.let { parseDate(it.startDate) } ?: return null
        val cur = parseDate(current.startDate) ?: return null
        return ChronoUnit.DAYS.between(prev, cur).toInt()
    }

    /** 预测偏差：实际开始日 - 记录创建时的预测开始日；正数推迟，负数提前。 */
    fun deviationDays(record: CycleRecord): Int? {
        val actual = parseDate(record.startDate) ?: return null
        val predicted = record.predictedStartDate?.let { parseDate(it) } ?: return null
        return ChronoUnit.DAYS.between(predicted, actual).toInt()
    }

    fun sortByStart(records: List<CycleRecord>): List<CycleRecord> = records.sortedBy { it.startDate }

    /** 进行中的记录（endDate 为空）。 */
    fun ongoing(records: List<CycleRecord>): CycleRecord? =
        records.firstOrNull { it.endDate.isNullOrBlank() }

    /** 记录的有效区间；进行中的记录按今天封口。 */
    fun effectiveRange(record: CycleRecord, today: LocalDate): Pair<LocalDate, LocalDate>? {
        val start = parseDate(record.startDate) ?: return null
        val end = record.endDate?.let { parseDate(it) } ?: today
        return start to end
    }

    fun overlaps(record: CycleRecord, start: LocalDate, end: LocalDate, today: LocalDate): Boolean {
        val range = effectiveRange(record, today) ?: return false
        return !start.isAfter(range.second) && !end.isBefore(range.first)
    }

    /**
     * 当前所处阶段：进行中的经期 > 预计开始前 [PRE_PERIOD_DAYS] 天内 > 排卵期 > 日常。
     *
     * 排卵日按「预计下次开始日 - [OVULATION_OFFSET_DAYS] 天」估算，前后各留
     * [OVULATION_WINDOW_DAYS] 天窗口；只是粗略估算，不用于避孕或备孕判断。
     */
    fun currentPhase(
        records: List<CycleRecord>,
        profile: CycleProfile,
        today: LocalDate,
    ): CyclePhaseInfo {
        val sorted = sortByStart(records)
        ongoing(sorted)?.let { record ->
            return CyclePhaseInfo(CyclePhase.PERIOD, periodDay = periodDays(record, today))
        }
        val next = BaselineCyclePredictor.predict(sorted, profile, cycles = 1).firstOrNull()
            ?: return CyclePhaseInfo(CyclePhase.GENERAL)
        val daysUntil = ChronoUnit.DAYS.between(today, next.startDate).toInt()
        if (daysUntil in 0..PRE_PERIOD_DAYS) {
            return CyclePhaseInfo(CyclePhase.PRE_PERIOD, daysUntilNext = daysUntil)
        }
        val ovulation = next.startDate.minusDays(OVULATION_OFFSET_DAYS.toLong())
        if (!today.isBefore(ovulation.minusDays(OVULATION_WINDOW_DAYS.toLong())) &&
            !today.isAfter(ovulation.plusDays(OVULATION_WINDOW_DAYS.toLong()))
        ) {
            return CyclePhaseInfo(CyclePhase.OVULATION, daysUntilNext = daysUntil)
        }
        return CyclePhaseInfo(CyclePhase.GENERAL, daysUntilNext = daysUntil)
    }
}

/**
 * 温馨提示素材库：按阶段分组，每条都很短，展示时统一追加「请遵医嘱」。
 *
 * 内容整理自公开的健康教育资料（医院与卫健委科普、经期与经前期综合征管理建议），
 * 只做一般生活提醒，不构成诊断或治疗意见。
 */
internal object CycleTips {
    const val DISCLAIMER = "（请遵医嘱）"

    private val period = listOf(
        "注意腰腹保暖，可用热水袋热敷下腹",
        "少吃生冷辛辣，多喝温开水",
        "避免剧烈运动，可做温和拉伸",
        "保证睡眠，别熬夜",
        "卫生巾 3–4 小时更换一次",
        "每天用温水清洗外阴，不盆浴",
        "保持心情舒畅，紧张会加重不适",
        "痛经明显别硬扛，及时就医",
    )

    private val prePeriod = listOf(
        "饮食少盐少糖，减轻水肿腹胀",
        "少喝咖啡和酒，减少咖啡因",
        "少量多餐，保持血糖平稳",
        "多吃全麦、燕麦等复合碳水",
        "每天睡够 7–8 小时，别熬夜",
        "适度有氧运动，缓解经前不适",
        "情绪敏感时试试深呼吸",
        "提前备好卫生用品",
    )

    private val ovulation = listOf(
        "晨起测基础体温，记录变化",
        "分泌物变透明拉丝，注意清洁",
        "轻微单侧下腹隐痛，多休息",
        "情绪波动时试试深呼吸放松",
        "保持外阴清洁干燥",
        "规律作息，别熬夜",
    )

    private val general = listOf(
        "规律作息，保持充足睡眠",
        "均衡饮食，多吃蔬果",
        "每周适度运动 3–5 次",
        "坚持记录经期，留意周期变化",
        "保持情绪稳定，减少压力",
        "周期或经量明显异常时及时就医",
    )

    fun library(phase: CyclePhase): List<String> = when (phase) {
        CyclePhase.PERIOD -> period
        CyclePhase.PRE_PERIOD -> prePeriod
        CyclePhase.OVULATION -> ovulation
        CyclePhase.GENERAL -> general
    }

    /** 每次展示随机取 1~2 条，同一次里不重复。 */
    fun pick(phase: CyclePhase, random: Random): List<String> {
        val pool = library(phase)
        val count = random.nextInt(1, MAX_TIPS_PER_VIEW + 1).coerceAtMost(pool.size)
        return pool.shuffled(random).take(count)
    }
}

/** 预测出的一段经期。 */
internal data class PredictedPeriod(val startDate: LocalDate, val endDate: LocalDate)

/**
 * 周期预测器。当前只有 28 天基准实现；后续接入自适应算法或端侧神经网络时
 * 只需新增实现并按 [CycleRecord.predictionSource] 选择，不必改动记录与页面。
 */
internal interface CyclePredictor {
    val source: String

    fun predict(
        records: List<CycleRecord>,
        profile: CycleProfile,
        cycles: Int,
    ): List<PredictedPeriod>
}

internal object BaselineCyclePredictor : CyclePredictor {
    override val source: String = PREDICTION_BASELINE

    override fun predict(
        records: List<CycleRecord>,
        profile: CycleProfile,
        cycles: Int,
    ): List<PredictedPeriod> {
        val lastStart = CycleCalculator.sortByStart(records)
            .lastOrNull()
            ?.let { parseDate(it.startDate) }
            ?: return emptyList()
        val cycleDays = profile.defaultCycleDays.coerceIn(MIN_CYCLE_DAYS, MAX_CYCLE_DAYS)
        val periodDays = profile.defaultPeriodDays.coerceIn(MIN_PERIOD_DAYS, MAX_PERIOD_DAYS)
        return (1..cycles.coerceIn(1, MAX_PREDICTION_CYCLES)).map { index ->
            val start = lastStart.plusDays(cycleDays.toLong() * index)
            PredictedPeriod(start, start.plusDays((periodDays - 1).toLong()))
        }
    }
}

/**
 * 月芽：经期记录与 28 天基准预测。
 *
 * - 一键打卡「经期来了 / 经期结束了」，自动计算经期天数与周期天数
 * - 历史补录、编辑与删除，修改后相邻周期实时重算
 * - 月历区分已记录经期（实心）与预测经期（虚线）
 * - 派生值一律实时计算，不落库
 */
object LunaSproutPlugin : PluginModule {
    const val PLUGIN_ID: String = "com.lifehub.plugin.lunasprout"

    override val pluginId: String = PLUGIN_ID

    const val SOURCE_STATUS: String = "lunasprout_status"
    const val SOURCE_CALENDAR: String = "lunasprout_calendar"
    const val SOURCE_HISTORY: String = "lunasprout_history"
    const val SOURCE_TIPS: String = "lunasprout_tips"

    const val AI_TOOL_STATUS: String = "get_cycle_status"
    const val AI_TOOL_RECENT_PERIODS: String = "list_recent_periods"

    private const val COLLECTION_PROFILE = "cycle_profile"
    private const val COLLECTION_RECORDS = "cycle_records"
    private const val COLLECTION_REMINDER = "cycle_reminder"
    private const val PROFILE_ID = "default"
    private const val REMINDER_ID = "default"

    private const val PAGE_HOME = "home"
    private const val PAGE_EDIT = "edit"
    private const val PAGE_SETTINGS = "settings"

    const val ACTION_START_PERIOD: String = "$PLUGIN_ID.start_period"
    const val ACTION_END_PERIOD: String = "$PLUGIN_ID.end_period"
    const val ACTION_REOPEN_PERIOD: String = "$PLUGIN_ID.reopen_period"
    const val ACTION_SAVE_RECORD: String = "$PLUGIN_ID.save_record"
    const val ACTION_DELETE_RECORD: String = "$PLUGIN_ID.delete_record"
    const val ACTION_SAVE_PROFILE: String = "$PLUGIN_ID.save_profile"
    const val ACTION_SHIFT_MONTH: String = "$PLUGIN_ID.shift_month"
    const val ACTION_SELECT_DAY: String = "$PLUGIN_ID.select_day"
    const val ACTION_OPEN_SETTINGS: String = "$PLUGIN_ID.open_settings"
    const val ACTION_SET_REMINDER_ENABLED: String = "$PLUGIN_ID.set_reminder_enabled"
    const val ACTION_SET_REMINDER_TIME: String = "$PLUGIN_ID.set_reminder_time"
    const val ACTION_SET_REMINDER_MODE: String = "$PLUGIN_ID.set_reminder_mode"

    /** 提醒设置相关动作；宿主 provider 在这些动作成功后通知宿主重新排程。 */
    val SCHEDULE_SYNC_ACTION_IDS: Set<String> = setOf(
        ACTION_SET_REMINDER_ENABLED,
        ACTION_SET_REMINDER_TIME,
        ACTION_SET_REMINDER_MODE,
    )

    private const val AI_LIMIT_DEFAULT = 6
    private const val AI_LIMIT_MAX = 12

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val monthDayFormatter = DateTimeFormatter.ofPattern("M月d日", Locale.CHINA)

    private val confirmDelete = PluginConfirmDialog(
        title = "删除这条经期记录？",
        message = "删除后相邻周期会重新计算。",
        confirmLabel = "删除",
        cancelLabel = "取消",
    )

    override val actionHandlers: Map<String, PluginActionHandler> = mapOf(
        ACTION_START_PERIOD to PluginActionHandler { context -> startPeriod(context) },
        ACTION_END_PERIOD to PluginActionHandler { context -> endPeriod(context) },
        ACTION_REOPEN_PERIOD to PluginActionHandler { context -> reopenPeriod(context) },
        ACTION_SAVE_RECORD to PluginActionHandler { context -> saveRecord(context) },
        ACTION_DELETE_RECORD to PluginActionHandler { context -> deleteRecord(context) },
        ACTION_SAVE_PROFILE to PluginActionHandler { context -> saveProfile(context) },
        ACTION_SHIFT_MONTH to PluginActionHandler { context -> shiftMonth(context) },
        ACTION_SELECT_DAY to PluginActionHandler { context -> selectDay(context) },
        ACTION_OPEN_SETTINGS to PluginActionHandler { context -> openSettings(context) },
        ACTION_SET_REMINDER_ENABLED to PluginActionHandler { context -> setReminderEnabled(context) },
        ACTION_SET_REMINDER_TIME to PluginActionHandler { context -> setReminderTime(context) },
        ACTION_SET_REMINDER_MODE to PluginActionHandler { context -> setReminderMode(context) },
    )

    override val dataHandlers: Map<String, PluginPageDataHandler> = mapOf(
        dataSourceKey(PLUGIN_ID, SOURCE_STATUS) to PluginPageDataHandler { context ->
            loadStatus(context)
        },
        dataSourceKey(PLUGIN_ID, SOURCE_CALENDAR) to PluginPageDataHandler { context ->
            loadCalendar(context)
        },
        dataSourceKey(PLUGIN_ID, SOURCE_HISTORY) to PluginPageDataHandler { context ->
            loadHistory(context)
        },
        dataSourceKey(PLUGIN_ID, SOURCE_TIPS) to PluginPageDataHandler { context ->
            loadTips(context)
        },
    )

    /** 只读 AI 工具：只返回日期与天数，不返回备注正文。 */
    fun executeAiTool(
        request: PluginAiToolCallRequest,
        storage: PluginStorage?,
    ): PluginAiToolCallResponse = when (request.tool) {
        AI_TOOL_STATUS -> cycleStatusForAi(storage)
        AI_TOOL_RECENT_PERIODS -> recentPeriodsForAi(request, storage)
        else -> aiToolError(
            PluginAiToolErrorCodes.TOOL_NOT_FOUND,
            "未知 AI 工具：${request.tool}",
        )
    }

    // ------------------------------------------------------------------
    // 动作
    // ------------------------------------------------------------------

    private fun startPeriod(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val today = LocalDate.now()
        val profile = readProfile(storage)
        val records = readRecords(storage)
        if (CycleCalculator.ongoing(records) != null) {
            return PluginActionResult.Failure("已有进行中的经期，请先记录结束")
        }
        val predicted = BaselineCyclePredictor.predict(records, profile, cycles = 1).firstOrNull()
        val now = Instant.now().toString()
        val record = CycleRecord(
            id = newRecordId(),
            startDate = today.toString(),
            endDate = null,
            predictedStartDate = predicted?.startDate?.toString(),
            predictionSource = PREDICTION_BASELINE,
            predictionCycleDays = profile.defaultCycleDays,
            createdAt = now,
            updatedAt = now,
        )
        return runCatching {
            storage.insert(COLLECTION_RECORDS, json.encodeToString(record), record.id)
            PluginActionResult.Refresh(
                message = "已记录经期开始",
                undoLabel = "撤销",
                undoAction = PluginAction.Host(
                    ACTION_DELETE_RECORD,
                    mapOf("id" to record.id),
                ),
            )
        }.getOrElse { error ->
            PluginActionResult.Failure("记录失败：${error.message ?: "未知错误"}")
        }
    }

    private fun endPeriod(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val today = LocalDate.now()
        val params = context.request.params
        val records = readRecords(storage)
        val ongoing = params["id"]?.trim()?.takeIf { it.isNotBlank() }
            ?.let { id -> records.firstOrNull { it.id == id } }
            ?: CycleCalculator.ongoing(records)
            ?: return PluginActionResult.Failure("没有进行中的经期")
        val endRaw = params["endDate"]?.trim().orEmpty()
        val end = if (endRaw.isBlank()) {
            today
        } else {
            parseDate(endRaw) ?: return PluginActionResult.Failure("结束日期格式不正确")
        }
        val start = parseDate(ongoing.startDate)
            ?: return PluginActionResult.Failure("记录数据损坏")
        if (end.isBefore(start)) {
            return PluginActionResult.Failure("结束日期不能早于开始日期")
        }
        if (end.isAfter(today)) {
            return PluginActionResult.Failure("结束日期不能晚于今天")
        }
        if (ChronoUnit.DAYS.between(start, end) + 1 > MAX_PERIOD_SPAN_DAYS) {
            return PluginActionResult.Failure("单次经期不能超过 $MAX_PERIOD_SPAN_DAYS 天")
        }
        val updated = ongoing.copy(endDate = end.toString(), updatedAt = Instant.now().toString())
        return runCatching {
            if (!storage.update(COLLECTION_RECORDS, updated.id, json.encodeToString(updated))) {
                return PluginActionResult.Failure("记录不存在")
            }
            PluginActionResult.Refresh(
                message = "已记录经期结束",
                undoLabel = "撤销",
                undoAction = PluginAction.Host(
                    ACTION_REOPEN_PERIOD,
                    mapOf("id" to updated.id),
                ),
            )
        }.getOrElse { error ->
            PluginActionResult.Failure("记录失败：${error.message ?: "未知错误"}")
        }
    }

    private fun reopenPeriod(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val id = context.request.params["id"]?.trim().orEmpty()
        if (id.isBlank()) return PluginActionResult.Failure("缺少记录 ID")
        val records = readRecords(storage)
        val record = records.firstOrNull { it.id == id }
            ?: return PluginActionResult.Failure("记录不存在")
        if (CycleCalculator.ongoing(records.filter { it.id != id }) != null) {
            return PluginActionResult.Failure("已有进行中的经期")
        }
        val updated = record.copy(endDate = null, updatedAt = Instant.now().toString())
        return if (storage.update(COLLECTION_RECORDS, updated.id, json.encodeToString(updated))) {
            PluginActionResult.Refresh(message = "已恢复为进行中")
        } else {
            PluginActionResult.Failure("记录不存在")
        }
    }

    private fun saveRecord(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val params = context.request.params
        val today = LocalDate.now()
        val id = params["id"]?.trim().orEmpty()
        val startRaw = params["startDate"]?.trim().orEmpty()
        if (startRaw.isBlank()) return PluginActionResult.Failure("请选择开始日期")
        val start = parseDate(startRaw)
            ?: return PluginActionResult.Failure("开始日期格式不正确")
        if (start.isAfter(today)) return PluginActionResult.Failure("开始日期不能晚于今天")
        val endRaw = params["endDate"]?.trim().orEmpty()
        val end = if (endRaw.isBlank()) {
            null
        } else {
            parseDate(endRaw) ?: return PluginActionResult.Failure("结束日期格式不正确")
        }
        if (end != null) {
            if (end.isBefore(start)) return PluginActionResult.Failure("结束日期不能早于开始日期")
            if (end.isAfter(today)) return PluginActionResult.Failure("结束日期不能晚于今天")
            if (ChronoUnit.DAYS.between(start, end) + 1 > MAX_PERIOD_SPAN_DAYS) {
                return PluginActionResult.Failure("单次经期不能超过 $MAX_PERIOD_SPAN_DAYS 天")
            }
        }
        val note = params["note"].orEmpty().take(MAX_NOTE_LENGTH)

        val existing = if (id.isBlank()) null else storage.get(COLLECTION_RECORDS, id)
        if (id.isNotBlank() && existing == null) {
            return PluginActionResult.Failure("记录不存在")
        }
        val previous = existing?.let { record ->
            runCatching { json.decodeFromString<CycleRecord>(record.payload) }.getOrNull()
        }
        val others = readRecords(storage).filter { it.id != id }
        val effectiveEnd = end ?: today
        val conflict = others.firstOrNull {
            CycleCalculator.overlaps(it, start, effectiveEnd, today)
        }
        if (conflict != null) {
            return PluginActionResult.Failure(
                "与 ${formatMonthDay(conflict.startDate)} 的记录日期重叠",
            )
        }

        val now = Instant.now().toString()
        val profile = readProfile(storage)
        val record = if (previous == null) {
            // 补录的记录按它之前的周期推算预测，不能用晚于它的记录。
            val preceding = others.filter { parseDate(it.startDate)?.isBefore(start) == true }
            val predicted = BaselineCyclePredictor.predict(preceding, profile, cycles = 1)
                .firstOrNull()
            CycleRecord(
                id = newRecordId(),
                startDate = start.toString(),
                endDate = end?.toString(),
                predictedStartDate = predicted?.startDate?.toString(),
                predictionSource = PREDICTION_BASELINE,
                predictionCycleDays = profile.defaultCycleDays,
                note = note,
                createdAt = now,
                updatedAt = now,
            )
        } else {
            previous.copy(
                startDate = start.toString(),
                endDate = end?.toString(),
                note = note,
                updatedAt = now,
            )
        }
        return runCatching {
            if (previous == null) {
                storage.insert(COLLECTION_RECORDS, json.encodeToString(record), record.id)
            } else if (!storage.update(COLLECTION_RECORDS, record.id, json.encodeToString(record))) {
                return PluginActionResult.Failure("记录不存在")
            }
            PluginActionResult.Navigate(PAGE_HOME)
        }.getOrElse { error ->
            PluginActionResult.Failure("保存失败：${error.message ?: "未知错误"}")
        }
    }

    private fun deleteRecord(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val id = context.request.params["id"]?.trim().orEmpty()
        if (id.isBlank()) return PluginActionResult.Failure("缺少记录 ID")
        return if (storage.delete(COLLECTION_RECORDS, id)) {
            PluginActionResult.Refresh(message = "已删除记录")
        } else {
            PluginActionResult.Failure("记录不存在")
        }
    }

    private fun saveProfile(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val params = context.request.params
        val current = readProfile(storage)
        val cycleDays = params["defaultCycleDays"].orEmpty().trim().ifBlank {
            current.defaultCycleDays.toString()
        }.toIntOrNull() ?: return PluginActionResult.Failure("默认周期天数不合法")
        if (cycleDays !in MIN_CYCLE_DAYS..MAX_CYCLE_DAYS) {
            return PluginActionResult.Failure(
                "默认周期天数需在 $MIN_CYCLE_DAYS..$MAX_CYCLE_DAYS 之间",
            )
        }
        val periodDays = params["defaultPeriodDays"].orEmpty().trim().ifBlank {
            current.defaultPeriodDays.toString()
        }.toIntOrNull() ?: return PluginActionResult.Failure("默认经期天数不合法")
        if (periodDays !in MIN_PERIOD_DAYS..MAX_PERIOD_DAYS) {
            return PluginActionResult.Failure(
                "默认经期天数需在 $MIN_PERIOD_DAYS..$MAX_PERIOD_DAYS 之间",
            )
        }
        val birthYearRaw = params["birthYear"].orEmpty().trim()
        val birthYear = if (birthYearRaw.isBlank()) {
            current.birthYear
        } else {
            birthYearRaw.toIntOrNull() ?: return PluginActionResult.Failure("出生年份不合法")
        }
        val maxYear = LocalDate.now().year
        if (birthYear != null && birthYear !in MIN_BIRTH_YEAR..maxYear) {
            return PluginActionResult.Failure("出生年份需在 $MIN_BIRTH_YEAR..$maxYear 之间")
        }
        val weightRaw = params["weightKg"].orEmpty().trim()
        val weight = if (weightRaw.isBlank()) {
            current.weightKg
        } else {
            weightRaw.toDoubleOrNull() ?: return PluginActionResult.Failure("体重不合法")
        }
        if (weight != null && weight !in MIN_WEIGHT_KG..MAX_WEIGHT_KG) {
            return PluginActionResult.Failure(
                "体重需在 $MIN_WEIGHT_KG..$MAX_WEIGHT_KG 公斤之间",
            )
        }
        val profile = CycleProfile(
            defaultCycleDays = cycleDays,
            defaultPeriodDays = periodDays,
            birthYear = birthYear,
            weightKg = weight,
            updatedAt = Instant.now().toString(),
        )
        return runCatching {
            val payload = json.encodeToString(profile)
            if (storage.get(COLLECTION_PROFILE, PROFILE_ID) == null) {
                storage.insert(COLLECTION_PROFILE, payload, PROFILE_ID)
            } else {
                storage.update(COLLECTION_PROFILE, PROFILE_ID, payload)
            }
            PluginActionResult.Navigate(PAGE_HOME)
        }.getOrElse { error ->
            PluginActionResult.Failure("保存失败：${error.message ?: "未知错误"}")
        }
    }

    private fun shiftMonth(context: PluginActionContext): PluginActionResult {
        val today = LocalDate.now()
        val anchor = parseDate(context.request.params["anchor"].orEmpty()) ?: today
        val delta = context.request.params["delta"]?.toIntOrNull()?.coerceIn(-120, 120) ?: 0
        val shifted = if (delta == 0) today else anchor.plusMonths(delta.toLong())
        return PluginActionResult.Navigate(PAGE_HOME, mapOf("anchor" to shifted.toString()))
    }

    /** 月历点选日期：带着该日期进入补录页。 */
    private fun selectDay(context: PluginActionContext): PluginActionResult {
        val date = context.request.params["date"]?.trim().orEmpty()
        if (date.isBlank()) return PluginActionResult.Failure("缺少日期")
        return PluginActionResult.Navigate(
            PAGE_EDIT,
            mapOf("startDate" to date, "endDate" to "", "note" to ""),
        )
    }

    /** 打开设置页：把当前设置作为页面初值，滑块、输入框与提醒控件直接显示现状。 */
    private fun openSettings(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val profile = readProfile(storage)
        val reminder = loadReminder(storage)
        return PluginActionResult.Navigate(
            PAGE_SETTINGS,
            buildMap {
                put("defaultCycleDays", profile.defaultCycleDays.toString())
                put("defaultPeriodDays", profile.defaultPeriodDays.toString())
                profile.birthYear?.let { put("birthYear", it.toString()) }
                profile.weightKg?.let { put("weightKg", it.toString()) }
                put("remindEnabled", reminder.enabled.toString())
                put("remindTime", formatTime(reminder.hour, reminder.minute))
                put("remindMode", reminder.mode)
            },
        )
    }

    // ------------------------------------------------------------------
    // 每日提醒
    // ------------------------------------------------------------------

    private fun setReminderEnabled(context: PluginActionContext): PluginActionResult {
        val enabled = context.request.params["remindEnabled"]?.toBooleanStrictOrNull()
            ?: return PluginActionResult.Failure("提醒开关参数不合法")
        return updateReminder(
            context,
            transform = { it.copy(enabled = enabled) },
            message = { if (enabled) "已开启每日提醒" else "已关闭每日提醒" },
        )
    }

    private fun setReminderTime(context: PluginActionContext): PluginActionResult {
        val raw = context.request.params["remindTime"]?.trim().orEmpty()
        val parts = raw.split(':')
        val hour = parts.getOrNull(0)?.toIntOrNull()
        val minute = parts.getOrNull(1)?.toIntOrNull()
        if (parts.size != 2 || hour == null || minute == null || hour !in 0..23 || minute !in 0..59) {
            return PluginActionResult.Failure("提醒时间格式不正确")
        }
        return updateReminder(
            context,
            transform = { it.copy(hour = hour, minute = minute) },
            message = { "提醒时间已设为 ${formatTime(hour, minute)}" },
        )
    }

    private fun setReminderMode(context: PluginActionContext): PluginActionResult {
        val mode = context.request.params["remindMode"]?.takeIf { it in REMINDER_MODES }
            ?: return PluginActionResult.Failure("提醒内容不合法")
        return updateReminder(
            context,
            transform = { it.copy(mode = mode) },
            message = { "提醒内容已更新为「${reminderModeLabel(mode)}」" },
        )
    }

    private fun updateReminder(
        context: PluginActionContext,
        transform: (ReminderSettings) -> ReminderSettings,
        message: (ReminderSettings) -> String,
    ): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val updated = transform(loadReminder(storage))
        return runCatching {
            saveReminder(storage, updated)
            PluginActionResult.Refresh(message(updated))
        }.getOrElse { error ->
            PluginActionResult.Failure("保存提醒设置失败：${error.message ?: "未知错误"}")
        }
    }

    /** 下次触发时间；已过今天的时间点则顺延到明天。 */
    internal fun nextReminderRunAt(settings: ReminderSettings, now: LocalDateTime): Long? {
        if (!settings.enabled) return null
        var target = now.toLocalDate().atTime(settings.hour, settings.minute)
        if (!target.isAfter(now)) target = target.plusDays(1)
        return target.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }

    /** 按阶段生成提醒；「经前与经期」模式下日常与排卵期不打扰。 */
    internal fun buildReminderNotification(
        settings: ReminderSettings,
        info: CyclePhaseInfo,
        tips: List<String>,
    ): PluginScheduledNotification? {
        if (!settings.enabled || tips.isEmpty()) return null
        if (settings.mode == REMINDER_MODE_CYCLE &&
            info.phase != CyclePhase.PERIOD &&
            info.phase != CyclePhase.PRE_PERIOD
        ) {
            return null
        }
        val title = when (info.phase) {
            CyclePhase.PERIOD -> "经期提醒 · 第 ${info.periodDay ?: 1} 天"
            CyclePhase.PRE_PERIOD -> when (info.daysUntilNext) {
                0 -> "预计今天经期开始"
                else -> "预计 ${info.daysUntilNext} 天后经期开始"
            }

            CyclePhase.OVULATION -> "排卵期提示（估算）"
            CyclePhase.GENERAL -> "每日提示"
        }
        val body = tips.joinToString("\n") { it + CycleTips.DISCLAIMER }
        return PluginScheduledNotification(
            title = title.take(PluginHostProtocol.MAX_TITLE_LENGTH),
            body = body.take(PluginHostProtocol.MAX_BODY_LENGTH),
        )
    }

    /** 宿主查询定时任务：返回是否启用与下次触发时间。 */
    fun querySchedule(storage: PluginStorage?): PluginSchedule {
        val settings = storage?.let { loadReminder(it) } ?: ReminderSettings()
        val next = nextReminderRunAt(settings, LocalDateTime.now())
        return PluginSchedule(enabled = next != null, nextRunAt = next ?: 0L)
    }

    /** 宿主到点回调：生成提醒内容并给出下次触发时间。 */
    fun runScheduledTask(storage: PluginStorage?, firedAt: Long): PluginScheduledTaskResult {
        val settings = storage?.let { loadReminder(it) } ?: ReminderSettings()
        if (!settings.enabled) return PluginScheduledTaskResult(nextRunAt = 0L)
        val now = Instant.ofEpochMilli(firedAt)
            .atZone(ZoneId.systemDefault())
            .toLocalDateTime()
        val notification = storage?.let { pluginStorage ->
            val info = CycleCalculator.currentPhase(
                readRecords(pluginStorage),
                readProfile(pluginStorage),
                now.toLocalDate(),
            )
            buildReminderNotification(settings, info, CycleTips.pick(info.phase, Random.Default))
        }
        val next = nextReminderRunAt(settings, now)
        return PluginScheduledTaskResult(notification = notification, nextRunAt = next ?: 0L)
    }

    // ------------------------------------------------------------------
    // 数据源
    // ------------------------------------------------------------------

    private fun loadStatus(context: PluginPageDataContext): PluginDataResult {
        val storage = context.storage ?: return storageDenied()
        val today = LocalDate.now()
        val profile = readProfile(storage)
        val sorted = CycleCalculator.sortByStart(readRecords(storage))
        val ongoing = CycleCalculator.ongoing(sorted)
        val next = BaselineCyclePredictor.predict(sorted, profile, cycles = 1).firstOrNull()

        val metrics = mutableListOf<PluginMetric>()
        val primary: PluginDataAction
        if (ongoing != null) {
            metrics += PluginMetric(
                label = "经期第",
                value = "${CycleCalculator.periodDays(ongoing, today)} 天",
            )
            metrics += PluginMetric(label = "开始于", value = formatMonthDay(ongoing.startDate))
            primary = PluginDataAction(
                label = "经期结束了",
                action = PluginAction.Host(ACTION_END_PERIOD, mapOf("id" to ongoing.id)),
                emphasis = PluginButtonEmphasis.PRIMARY,
            )
        } else {
            val last = sorted.lastOrNull()
            if (last == null) {
                metrics += PluginMetric(label = "当前状态", value = "还没有记录")
            } else {
                val daysUntil = next?.let { ChronoUnit.DAYS.between(today, it.startDate).toInt() }
                metrics += when {
                    daysUntil == null -> PluginMetric(label = "当前状态", value = "—")
                    daysUntil > 0 -> PluginMetric(label = "距下次预计", value = "$daysUntil 天")
                    daysUntil == 0 -> PluginMetric(label = "预计今天开始", value = "今天")
                    else -> PluginMetric(label = "预计已推迟", value = "${-daysUntil} 天")
                }
                val previous = sorted.dropLast(1).lastOrNull()
                val cycleDays = CycleCalculator.cycleDays(previous, last)
                metrics += PluginMetric(
                    label = "上次周期",
                    value = cycleDays?.let { "$it 天" } ?: "—",
                )
                CycleCalculator.deviationDays(last)?.let { deviation ->
                    metrics += PluginMetric(label = "预测偏差", value = formatSignedDays(deviation))
                }
            }
            primary = PluginDataAction(
                label = "经期来了",
                action = PluginAction.Host(ACTION_START_PERIOD),
                emphasis = PluginButtonEmphasis.PRIMARY,
            )
        }
        return PluginDataResult(metrics = metrics, primaryAction = primary)
    }

    private fun loadCalendar(context: PluginPageDataContext): PluginDataResult {
        val storage = context.storage ?: return storageDenied()
        val today = LocalDate.now()
        val profile = readProfile(storage)
        val records = readRecords(storage)
        val anchor = parseDate(context.request.params["anchor"].orEmpty()) ?: today
        val month = YearMonth.from(anchor)
        val predictions = BaselineCyclePredictor
            .predict(records, profile, cycles = CALENDAR_PREDICTION_CYCLES)
            .filter { !it.endDate.isBefore(today) }

        val firstDay = month.atDay(1)
        val leading = firstDay.dayOfWeek.value - 1
        val gridStart = firstDay.minusDays(leading.toLong())
        val totalCells = ((leading + month.lengthOfMonth() + 6) / 7) * 7
        val days = (0 until totalCells).map { offset ->
            val date = gridStart.plusDays(offset.toLong())
            val marks = marksFor(date, records, predictions, today)
            PluginCalendarDay(
                date = date.toString(),
                day = date.dayOfMonth,
                inMonth = YearMonth.from(date) == month,
                today = date == today,
                marks = marks,
                label = dayLabel(date, marks, today),
            )
        }
        return PluginDataResult(
            periodLabel = "${month.year}年${month.monthValue}月",
            calendar = PluginCalendarData(
                month = month.toString(),
                days = days,
                legend = listOf(
                    PluginCalendarLegend(
                        label = "经期",
                        tone = PluginCalendarTone.TERTIARY,
                        style = PluginCalendarMarkStyle.SOLID,
                    ),
                    PluginCalendarLegend(
                        label = "预计",
                        tone = PluginCalendarTone.TERTIARY,
                        style = PluginCalendarMarkStyle.DASHED,
                    ),
                ),
            ),
        )
    }

    private fun loadHistory(context: PluginPageDataContext): PluginDataResult {
        val storage = context.storage ?: return storageDenied()
        val today = LocalDate.now()
        val sorted = CycleCalculator.sortByStart(readRecords(storage))
        val items = sorted
            .mapIndexed { index, record -> toDataItem(record, sorted.getOrNull(index - 1), today) }
            .asReversed()
            .take(PluginDataLimits.MAX_ITEMS)
        return PluginDataResult(
            items = items,
            emptyTitle = "还没有经期记录",
            emptyMessage = "点「经期来了」开始记录，或补录一次历史经期。",
        )
    }

    /** 温馨提示：按当前阶段从素材库随机取 1~2 条，每次打开页面都可能不同。 */
    private fun loadTips(context: PluginPageDataContext): PluginDataResult {
        val storage = context.storage ?: return storageDenied()
        val info = CycleCalculator.currentPhase(
            readRecords(storage),
            readProfile(storage),
            LocalDate.now(),
        )
        val tips = CycleTips.pick(info.phase, Random.Default)
        return PluginDataResult(
            items = tips.mapIndexed { index, tip ->
                PluginDataItem(
                    id = "tip-${info.phase.name.lowercase(Locale.ROOT)}-$index",
                    title = tip + CycleTips.DISCLAIMER,
                    subtitle = phaseLabel(info),
                    leadingText = phaseEmoji(info.phase),
                )
            },
        )
    }

    // ------------------------------------------------------------------
    // AI 工具（只读）
    // ------------------------------------------------------------------

    private fun cycleStatusForAi(storage: PluginStorage?): PluginAiToolCallResponse {
        if (storage == null) {
            return aiToolError(PluginAiToolErrorCodes.DENIED, "插件未获得私有存储授权")
        }
        val today = LocalDate.now()
        val profile = readProfile(storage)
        val sorted = CycleCalculator.sortByStart(readRecords(storage))
        val ongoing = CycleCalculator.ongoing(sorted)
        val next = BaselineCyclePredictor.predict(sorted, profile, cycles = 1).firstOrNull()
        val last = sorted.lastOrNull()
        val previous = sorted.dropLast(1).lastOrNull()
        val daysUntil = next?.let { ChronoUnit.DAYS.between(today, it.startDate).toInt() }

        val data = buildJsonObject {
            put("date", today.toString())
            put("inPeriod", ongoing != null)
            ongoing?.let {
                put("periodDay", CycleCalculator.periodDays(it, today))
                put("periodStartDate", it.startDate)
            }
            next?.let { put("nextPredictedStartDate", it.startDate.toString()) }
            if (ongoing == null && daysUntil != null) {
                put("daysUntilNextPredictedStart", daysUntil)
            }
            last?.let {
                put("lastPeriodStartDate", it.startDate)
                CycleCalculator.cycleDays(previous, it)?.let { days -> put("lastCycleDays", days) }
            }
            put("defaultCycleDays", profile.defaultCycleDays)
            put("defaultPeriodDays", profile.defaultPeriodDays)
        }
        val summary = when {
            ongoing != null ->
                "经期第 ${CycleCalculator.periodDays(ongoing, today)} 天（开始于 ${ongoing.startDate}）"

            daysUntil == null -> "还没有经期记录"
            daysUntil > 0 -> "距下次预计开始还有 $daysUntil 天（预计 ${next?.startDate}）"
            daysUntil == 0 -> "预计今天开始（${next?.startDate}）"
            else -> "预计已推迟 ${-daysUntil} 天（预计 ${next?.startDate}）"
        }
        return PluginAiToolCallResponse(
            ok = true,
            result = PluginAiToolResultPayload(summary = summary, data = data),
        )
    }

    private fun recentPeriodsForAi(
        request: PluginAiToolCallRequest,
        storage: PluginStorage?,
    ): PluginAiToolCallResponse {
        if (storage == null) {
            return aiToolError(PluginAiToolErrorCodes.DENIED, "插件未获得私有存储授权")
        }
        val limit = (request.arguments["limit"] as? JsonPrimitive)?.content?.toIntOrNull()
            ?.coerceIn(1, AI_LIMIT_MAX)
            ?: AI_LIMIT_DEFAULT
        val today = LocalDate.now()
        val sorted = CycleCalculator.sortByStart(readRecords(storage))
        val recent = sorted.takeLast(limit)
        val data = buildJsonObject {
            put("count", recent.size)
            put(
                "periods",
                buildJsonArray {
                    recent.forEachIndexed { index, record ->
                        val previous = sorted.getOrNull(sorted.indexOf(record) - 1)
                        add(
                            buildJsonObject {
                                put("startDate", record.startDate)
                                record.endDate?.let { put("endDate", it) }
                                put("periodDays", CycleCalculator.periodDays(record, today))
                                CycleCalculator.cycleDays(previous, record)
                                    ?.let { put("cycleDays", it) }
                                CycleCalculator.deviationDays(record)
                                    ?.let { put("deviationDays", it) }
                            },
                        )
                    }
                },
            )
        }
        val summary = if (recent.isEmpty()) {
            "还没有经期记录"
        } else {
            "最近 ${recent.size} 次经期：${recent.joinToString("、") { formatMonthDay(it.startDate) }}"
        }
        return PluginAiToolCallResponse(
            ok = true,
            result = PluginAiToolResultPayload(summary = summary, data = data),
        )
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    private fun marksFor(
        date: LocalDate,
        records: List<CycleRecord>,
        predictions: List<PredictedPeriod>,
        today: LocalDate,
    ): List<PluginCalendarMark> {
        val recorded = records.firstOrNull { record ->
            val range = CycleCalculator.effectiveRange(record, today) ?: return@firstOrNull false
            !date.isBefore(range.first) && !date.isAfter(range.second)
        }
        if (recorded != null) {
            val range = CycleCalculator.effectiveRange(recorded, today)!!
            return listOf(
                PluginCalendarMark(
                    tone = PluginCalendarTone.TERTIARY,
                    style = PluginCalendarMarkStyle.SOLID,
                    label = "经期",
                    rangeStart = date == range.first,
                    rangeEnd = date == range.second,
                ),
            )
        }
        val predicted = predictions.firstOrNull {
            !date.isBefore(it.startDate) && !date.isAfter(it.endDate)
        }
        if (predicted != null) {
            return listOf(
                PluginCalendarMark(
                    tone = PluginCalendarTone.TERTIARY,
                    style = PluginCalendarMarkStyle.DASHED,
                    label = "预计经期",
                    rangeStart = date == predicted.startDate,
                    rangeEnd = date == predicted.endDate,
                ),
            )
        }
        return emptyList()
    }

    private fun dayLabel(
        date: LocalDate,
        marks: List<PluginCalendarMark>,
        today: LocalDate,
    ): String {
        val base = "${date.monthValue}月${date.dayOfMonth}日"
        val mark = marks.firstOrNull()?.label
        return when {
            mark != null && date == today -> "$base，今天，$mark"
            mark != null -> "$base，$mark"
            date == today -> "$base，今天"
            else -> base
        }
    }

    private fun toDataItem(
        record: CycleRecord,
        previous: CycleRecord?,
        today: LocalDate,
    ): PluginDataItem {
        val periodDays = CycleCalculator.periodDays(record, today)
        val cycleDays = CycleCalculator.cycleDays(previous, record)
        val deviation = CycleCalculator.deviationDays(record)
        val title = if (record.endDate.isNullOrBlank()) {
            "${formatMonthDay(record.startDate)} 起 · 进行中"
        } else {
            "${formatMonthDay(record.startDate)} – ${formatMonthDay(record.endDate)}"
        }
        val subtitle = buildList {
            add("持续 $periodDays 天")
            cycleDays?.let { add("周期 $it 天") }
            deviation?.let { add("偏差 ${formatSignedDays(it)}") }
        }.joinToString(" · ")
        val editParams = mapOf(
            "id" to record.id,
            "startDate" to record.startDate,
            "endDate" to record.endDate.orEmpty(),
            "note" to record.note,
        )
        return PluginDataItem(
            id = record.id,
            title = title,
            subtitle = subtitle,
            subtitleMaxLines = 2,
            footer = record.note.takeIf { it.isNotBlank() }.orEmpty(),
            clickAction = PluginAction.Navigate(PAGE_EDIT, editParams),
            actions = listOf(
                PluginDataAction(
                    label = "编辑",
                    action = PluginAction.Navigate(PAGE_EDIT, editParams),
                ),
                PluginDataAction(
                    label = "删除",
                    action = PluginAction.Host(
                        ACTION_DELETE_RECORD,
                        mapOf("id" to record.id),
                        confirm = confirmDelete,
                    ),
                ),
            ),
        )
    }

    private fun readProfile(storage: PluginStorage): CycleProfile {
        val record = storage.get(COLLECTION_PROFILE, PROFILE_ID) ?: return CycleProfile()
        return runCatching { json.decodeFromString<CycleProfile>(record.payload) }
            .getOrDefault(CycleProfile())
    }

    internal fun loadReminder(storage: PluginStorage): ReminderSettings {
        val record = storage.get(COLLECTION_REMINDER, REMINDER_ID) ?: return ReminderSettings()
        return runCatching { json.decodeFromString<ReminderSettings>(record.payload) }
            .getOrDefault(ReminderSettings())
    }

    private fun saveReminder(storage: PluginStorage, settings: ReminderSettings) {
        val payload = json.encodeToString(settings)
        if (storage.get(COLLECTION_REMINDER, REMINDER_ID) == null) {
            storage.insert(COLLECTION_REMINDER, payload, REMINDER_ID)
        } else {
            storage.update(COLLECTION_REMINDER, REMINDER_ID, payload)
        }
    }

    private fun reminderModeLabel(mode: String): String = when (mode) {
        REMINDER_MODE_DAILY -> "每天"
        else -> "经前与经期"
    }

    private fun phaseLabel(info: CyclePhaseInfo): String = when (info.phase) {
        CyclePhase.PERIOD -> "经期第 ${info.periodDay ?: 1} 天"
        CyclePhase.PRE_PERIOD -> when (info.daysUntilNext) {
            0 -> "预计今天开始"
            else -> "距预计还有 ${info.daysUntilNext} 天"
        }

        CyclePhase.OVULATION -> "排卵期（估算）"
        CyclePhase.GENERAL -> "日常"
    }

    private fun phaseEmoji(phase: CyclePhase): String = when (phase) {
        CyclePhase.PERIOD -> "🌺"
        CyclePhase.PRE_PERIOD -> "🌙"
        CyclePhase.OVULATION -> "🌼"
        CyclePhase.GENERAL -> "🌿"
    }

    private fun formatTime(hour: Int, minute: Int): String =
        String.format(Locale.CHINA, "%02d:%02d", hour, minute)

    private fun readRecords(storage: PluginStorage): List<CycleRecord> =
        storage.readAllRecords(COLLECTION_RECORDS)
            .mapNotNull { record ->
                runCatching { json.decodeFromString<CycleRecord>(record.payload) }.getOrNull()
            }

    private fun storageDenied(): PluginDataResult = PluginDataResult(
        emptyTitle = "无法加载",
        emptyMessage = "插件未获得私有存储授权",
        isError = true,
    )

    private fun aiToolError(code: String, message: String): PluginAiToolCallResponse =
        PluginAiToolCallResponse(
            ok = false,
            error = PluginAiToolErrorPayload(code = code, message = message),
        )

    private fun newRecordId(): String = "cr_${UUID.randomUUID().toString().replace("-", "").take(20)}"

    private fun formatMonthDay(date: String): String {
        val parsed = parseDate(date) ?: return date
        return parsed.format(monthDayFormatter)
    }

    private fun formatSignedDays(days: Int): String = when {
        days > 0 -> "+$days 天"
        days < 0 -> "$days 天"
        else -> "0 天"
    }
}

internal const val DEFAULT_CYCLE_DAYS = 28
internal const val DEFAULT_PERIOD_DAYS = 5
internal const val MIN_CYCLE_DAYS = 15
internal const val MAX_CYCLE_DAYS = 60
internal const val MIN_PERIOD_DAYS = 1
internal const val MAX_PERIOD_DAYS = 15
internal const val MAX_PERIOD_SPAN_DAYS = 15
internal const val MAX_NOTE_LENGTH = 200
internal const val MIN_BIRTH_YEAR = 1900
internal const val MIN_WEIGHT_KG = 20.0
internal const val MAX_WEIGHT_KG = 300.0
internal const val PREDICTION_BASELINE = "baseline"
internal const val MAX_PREDICTION_CYCLES = 6
internal const val CALENDAR_PREDICTION_CYCLES = 3

/** 提醒内容模式：只在经期与预计开始前 [PRE_PERIOD_DAYS] 天内提醒，或每天提醒。 */
internal const val REMINDER_MODE_CYCLE = "cycle"
internal const val REMINDER_MODE_DAILY = "daily"
internal val REMINDER_MODES: Set<String> = setOf(REMINDER_MODE_CYCLE, REMINDER_MODE_DAILY)

/** 经前提醒窗口：预计开始日前的天数（含当天）。 */
internal const val PRE_PERIOD_DAYS = 7

/** 排卵日估算：预计下次开始日往前推的天数，以及前后各留的窗口。 */
internal const val OVULATION_OFFSET_DAYS = 14
internal const val OVULATION_WINDOW_DAYS = 2

/** 每次展示的提示条数上限。 */
internal const val MAX_TIPS_PER_VIEW = 2

internal fun parseDate(value: String): LocalDate? = value
    .takeIf { it.isNotBlank() }
    ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
