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
import com.lifehub.pluginapi.PluginBar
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
import com.lifehub.pluginapi.PluginDataTone
import com.lifehub.pluginapi.PluginHostProtocol
import com.lifehub.pluginapi.PluginMetric
import com.lifehub.pluginapi.PluginPageDataContext
import com.lifehub.pluginapi.PluginPageDataHandler
import com.lifehub.pluginapi.PluginSchedule
import com.lifehub.pluginapi.PluginScheduledNotification
import com.lifehub.pluginapi.PluginScheduledTaskResult
import com.lifehub.pluginapi.PluginStorage
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt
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
    /** 距预计开始天数；负数表示比预计晚，没有预测时为 null。 */
    val daysUntilNext: Int? = null,
)

/** 预测窗口：用区间替代单日精确承诺，缓解周期自然波动带来的焦虑。 */
internal data class PredictedWindow(
    val expectedStart: LocalDate,
    val windowStart: LocalDate,
    val windowEnd: LocalDate,
    val averageCycleDays: Int,
    val minCycleDays: Int,
    val maxCycleDays: Int,
    val sampleCount: Int,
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

    /** 最近至多 [maxSamples] 次落在合理范围内的历史周期长度（按时间正序）。 */
    fun recentCycleLengths(
        records: List<CycleRecord>,
        maxSamples: Int = RECENT_CYCLE_WINDOW_SAMPLES,
    ): List<Int> {
        val sorted = sortByStart(records)
        if (sorted.size < 2) return emptyList()
        return sorted.zipWithNext { prev, cur -> cycleDays(prev, cur) }
            .filterNotNull()
            .filter { it in MIN_CYCLE_DAYS..MAX_CYCLE_DAYS }
            .takeLast(maxSamples)
    }

    /** 预测偏差：实际开始日 - 记录创建时的预测开始日；正数偏晚，负数偏早。 */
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
 * 温馨提示素材库：按阶段分组，语气平静克制，展示时统一追加「（请遵医嘱）」。
 *
 * 内容整理自公开健康教育资料，只做一般生活护理提醒，不构成诊断或治疗意见。
 */
internal object CycleTips {
    const val DISCLAIMER = "（请遵医嘱）"

    private val period = listOf(
        "注意腰腹保暖，可用热水袋热敷下腹",
        "饮食偏清淡温热，多喝温开水",
        "避免剧烈运动，可做温和舒缓拉伸",
        "尽量保证充足睡眠，早点休息",
        "卫生用品建议每 3–4 小时更换一次",
        "每天用温水清洗外阴，避免盆浴",
        "放慢节奏，放松情绪有助于舒缓不适",
        "若痛经明显影响生活，建议及时咨询医生",
    )

    private val prePeriod = listOf(
        "饮食少盐少糖，有助于减轻水肿和腹胀",
        "适当减少咖啡因与酒精摄入",
        "少量多餐，保持精力平稳",
        "可多选择全麦、燕麦等温和谷物",
        "每天睡够 7–8 小时，规律作息",
        "适度散步或轻有氧运动，舒缓经前疲惫",
        "感到情绪紧绷时，可以试试慢呼吸放松",
        "提前备好随身卫生用品，从容应对",
    )

    private val ovulation = listOf(
        "可随手留意晨起体温与精力变化",
        "分泌物增多属常见生理变化，注意清洁透气",
        "若出现轻微单侧下腹隐痛，多休息观察",
        "情绪偶有起伏时，留一点放松和独处时间",
        "保持日常清洁干燥，穿着透气棉质衣物",
        "规律作息与均衡饮食，保持身心轻盈",
    )

    private val general = listOf(
        "规律作息，尽量保持相对固定的睡眠节奏",
        "均衡饮食，日常多补充蔬果与优质蛋白",
        "每周安排 3–5 次温和适度的运动",
        "坚持随手记录经期，慢慢了解自己的节奏",
        "留出舒缓压力的时间，照顾好日常情绪",
        "如周期或经量持续明显变化，建议咨询医生",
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
 * 周期预测器。当前为 28 天基准 + 最近周期波动窗口实现；
 * 后续接入更复杂算法时只需新增实现并按 [CycleRecord.predictionSource] 选择。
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

    /**
     * 结合最近至多 6 次周期波动计算温和预计窗口。
     * 样本不足 2 次时回退至默认周期 ±1 天。
     */
    fun predictWindow(
        records: List<CycleRecord>,
        profile: CycleProfile,
    ): PredictedWindow? {
        val sorted = CycleCalculator.sortByStart(records)
        val lastStart = sorted.lastOrNull()?.let { parseDate(it.startDate) } ?: return null
        val defaultCycle = profile.defaultCycleDays.coerceIn(MIN_CYCLE_DAYS, MAX_CYCLE_DAYS)
        val samples = CycleCalculator.recentCycleLengths(sorted)
        if (samples.size < 2) {
            val expected = lastStart.plusDays(defaultCycle.toLong())
            return PredictedWindow(
                expectedStart = expected,
                windowStart = expected.minusDays(1),
                windowEnd = expected.plusDays(1),
                averageCycleDays = defaultCycle,
                minCycleDays = (defaultCycle - 1).coerceAtLeast(MIN_CYCLE_DAYS),
                maxCycleDays = (defaultCycle + 1).coerceAtMost(MAX_CYCLE_DAYS),
                sampleCount = samples.size,
            )
        }
        val avg = samples.average().roundToInt().coerceIn(MIN_CYCLE_DAYS, MAX_CYCLE_DAYS)
        val minLen = samples.min()
        val maxLen = samples.max()
        val earlySpread = (avg - minLen).coerceIn(1, MAX_WINDOW_SPREAD_DAYS)
        val lateSpread = (maxLen - avg).coerceIn(1, MAX_WINDOW_SPREAD_DAYS)
        val expected = lastStart.plusDays(avg.toLong())
        return PredictedWindow(
            expectedStart = expected,
            windowStart = expected.minusDays(earlySpread.toLong()),
            windowEnd = expected.plusDays(lateSpread.toLong()),
            averageCycleDays = avg,
            minCycleDays = minLen,
            maxCycleDays = maxLen,
            sampleCount = samples.size,
        )
    }
}

/**
 * 月芽：经期记录、温柔周期估算与植物手账式日常陪伴。
 *
 * - 一键打卡「经期来了 / 经期结束了」，支持误触撤销与删除撤销
 * - 月历三重视觉编码（已记录实心、预计虚线、排卵期圆点）与点选上下文直达
 * - 周期趋势图与温和预测窗口，避免单日误差引发焦虑
 * - 数据完全保存在本机，提供透明说明与一键清空
 */
object LunaSproutPlugin : PluginModule {
    const val PLUGIN_ID: String = "com.lifehub.plugin.lunasprout"

    override val pluginId: String = PLUGIN_ID

    const val SOURCE_STATUS: String = "lunasprout_status"
    const val SOURCE_CALENDAR: String = "lunasprout_calendar"
    const val SOURCE_HISTORY: String = "lunasprout_history"
    const val SOURCE_TIPS: String = "lunasprout_tips"
    const val SOURCE_STATS: String = "lunasprout_stats"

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

    private const val ART_PHASE_PERIOD = "art/phase_period.webp"
    private const val ART_PHASE_PRE_PERIOD = "art/phase_pre_period.webp"
    private const val ART_PHASE_OVULATION = "art/phase_ovulation.webp"
    private const val ART_PHASE_GENERAL = "art/phase_general.webp"
    private const val ART_RECORD_ONGOING = "art/record_ongoing.webp"
    private const val ART_RECORD_DONE = "art/record_done.webp"

    const val ACTION_START_PERIOD: String = "$PLUGIN_ID.start_period"
    const val ACTION_END_PERIOD: String = "$PLUGIN_ID.end_period"
    const val ACTION_REOPEN_PERIOD: String = "$PLUGIN_ID.reopen_period"
    const val ACTION_SAVE_RECORD: String = "$PLUGIN_ID.save_record"
    const val ACTION_DELETE_RECORD: String = "$PLUGIN_ID.delete_record"
    const val ACTION_RESTORE_RECORD: String = "$PLUGIN_ID.restore_record"
    const val ACTION_FILL_DEFAULT_END: String = "$PLUGIN_ID.fill_default_end"
    const val ACTION_SAVE_PROFILE: String = "$PLUGIN_ID.save_profile"
    const val ACTION_CLEAR_ALL_DATA: String = "$PLUGIN_ID.clear_all_data"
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
        ACTION_CLEAR_ALL_DATA,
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
        message = "删除后相邻周期会自动重算，删除后仍可在提示条中点击撤销恢复。",
        confirmLabel = "删除",
        cancelLabel = "取消",
    )

    override val actionHandlers: Map<String, PluginActionHandler> = mapOf(
        ACTION_START_PERIOD to PluginActionHandler { context -> startPeriod(context) },
        ACTION_END_PERIOD to PluginActionHandler { context -> endPeriod(context) },
        ACTION_REOPEN_PERIOD to PluginActionHandler { context -> reopenPeriod(context) },
        ACTION_SAVE_RECORD to PluginActionHandler { context -> saveRecord(context) },
        ACTION_DELETE_RECORD to PluginActionHandler { context -> deleteRecord(context) },
        ACTION_RESTORE_RECORD to PluginActionHandler { context -> restoreRecord(context) },
        ACTION_FILL_DEFAULT_END to PluginActionHandler { context -> fillDefaultEnd(context) },
        ACTION_SAVE_PROFILE to PluginActionHandler { context -> saveProfile(context) },
        ACTION_CLEAR_ALL_DATA to PluginActionHandler { context -> clearAllData(context) },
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
        dataSourceKey(PLUGIN_ID, SOURCE_STATS) to PluginPageDataHandler { context ->
            loadStats(context)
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
                message = "已记录今天经期开始",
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
                "与 ${formatRecordRange(conflict, today)} 的记录日期重叠",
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

    /** 编辑页快捷填入：按默认经期天数自动计算结束日（不超过今天）。 */
    private fun fillDefaultEnd(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val params = context.request.params
        val startRaw = params["startDate"]?.trim().orEmpty()
        if (startRaw.isBlank()) return PluginActionResult.Failure("请先选择开始日期")
        val start = parseDate(startRaw)
            ?: return PluginActionResult.Failure("开始日期格式不正确")
        val today = LocalDate.now()
        if (start.isAfter(today)) return PluginActionResult.Failure("开始日期不能晚于今天")
        val profile = readProfile(storage)
        val defaultPeriod = profile.defaultPeriodDays.coerceIn(MIN_PERIOD_DAYS, MAX_PERIOD_DAYS)
        val candidate = start.plusDays((defaultPeriod - 1).toLong())
        val end = if (candidate.isAfter(today)) today else candidate
        val nextParams = buildMap {
            params["id"]?.takeIf { it.isNotBlank() }?.let { put("id", it) }
            put("startDate", start.toString())
            put("endDate", end.toString())
            put("note", params["note"].orEmpty())
        }
        return PluginActionResult.Navigate(PAGE_EDIT, nextParams)
    }

    private fun deleteRecord(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val id = context.request.params["id"]?.trim().orEmpty()
        if (id.isBlank()) return PluginActionResult.Failure("缺少记录 ID")
        val existing = storage.get(COLLECTION_RECORDS, id)
            ?: return PluginActionResult.Failure("记录不存在")
        val record = runCatching { json.decodeFromString<CycleRecord>(existing.payload) }.getOrNull()
        if (!storage.delete(COLLECTION_RECORDS, id)) {
            return PluginActionResult.Failure("记录不存在")
        }
        // 记录序列化长度在参数上限内时附带撤销动作，误删可一键恢复。
        val undoParams = record?.let { buildRestoreParams(it) }
        return if (undoParams != null) {
            PluginActionResult.Refresh(
                message = "已删除记录",
                undoLabel = "撤销",
                undoAction = PluginAction.Host(ACTION_RESTORE_RECORD, undoParams),
            )
        } else {
            PluginActionResult.Refresh(message = "已删除记录")
        }
    }

    private fun restoreRecord(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        val params = context.request.params
        val id = params["id"]?.trim().orEmpty()
        val startDate = params["startDate"]?.trim().orEmpty()
        if (id.isBlank() || parseDate(startDate) == null) {
            return PluginActionResult.Failure("恢复参数不完整")
        }
        if (storage.get(COLLECTION_RECORDS, id) != null) {
            return PluginActionResult.Failure("记录已存在，无需重复恢复")
        }
        val endDate = params["endDate"]?.trim()?.takeIf { it.isNotBlank() }
        if (endDate != null && parseDate(endDate) == null) {
            return PluginActionResult.Failure("结束日期格式不正确")
        }
        val now = Instant.now().toString()
        val restored = CycleRecord(
            id = id,
            startDate = startDate,
            endDate = endDate,
            predictedStartDate = params["predictedStartDate"]?.trim()?.takeIf { it.isNotBlank() },
            predictionSource = params["predictionSource"]?.trim()?.takeIf { it.isNotBlank() }
                ?: PREDICTION_BASELINE,
            predictionCycleDays = params["predictionCycleDays"]?.toIntOrNull(),
            note = params["note"].orEmpty().take(MAX_NOTE_LENGTH),
            createdAt = params["createdAt"]?.takeIf { it.isNotBlank() } ?: now,
            updatedAt = now,
        )
        return runCatching {
            storage.insert(COLLECTION_RECORDS, json.encodeToString(restored), restored.id)
            PluginActionResult.Refresh(message = "已恢复经期记录")
        }.getOrElse { error ->
            PluginActionResult.Failure("恢复失败：${error.message ?: "未知错误"}")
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
            null
        } else {
            birthYearRaw.toIntOrNull() ?: return PluginActionResult.Failure("出生年份不合法")
        }
        val maxYear = LocalDate.now().year
        if (birthYear != null && birthYear !in MIN_BIRTH_YEAR..maxYear) {
            return PluginActionResult.Failure("出生年份需在 $MIN_BIRTH_YEAR..$maxYear 之间")
        }
        val weightRaw = params["weightKg"].orEmpty().trim()
        val weight = if (weightRaw.isBlank()) {
            null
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

    /** 清空全部本机数据（经期记录、基础设置与提醒）并返回首页。 */
    private fun clearAllData(context: PluginActionContext): PluginActionResult {
        val storage = context.storage
            ?: return PluginActionResult.Failure("插件未获得私有存储授权")
        return runCatching {
            storage.readAllRecords(COLLECTION_RECORDS).forEach { record ->
                storage.delete(COLLECTION_RECORDS, record.id)
            }
            storage.delete(COLLECTION_PROFILE, PROFILE_ID)
            storage.delete(COLLECTION_REMINDER, REMINDER_ID)
            PluginActionResult.Navigate(PAGE_HOME)
        }.getOrElse { error ->
            PluginActionResult.Failure("清空失败：${error.message ?: "未知错误"}")
        }
    }

    private fun shiftMonth(context: PluginActionContext): PluginActionResult {
        val today = LocalDate.now()
        val anchor = parseDate(context.request.params["anchor"].orEmpty()) ?: today
        val delta = context.request.params["delta"]?.toIntOrNull()?.coerceIn(-120, 120) ?: 0
        val shifted = if (delta == 0) today else anchor.plusMonths(delta.toLong())
        return PluginActionResult.Navigate(PAGE_HOME, mapOf("anchor" to shifted.toString()))
    }

    /**
     * 月历点选日期：
     * - 若该日期落在已有记录区间内，直接进入该记录编辑页；
     * - 否则带着该日期进入补录页。
     */
    private fun selectDay(context: PluginActionContext): PluginActionResult {
        val dateRaw = context.request.params["date"]?.trim().orEmpty()
        val parsed = parseDate(dateRaw) ?: return PluginActionResult.Failure("缺少日期")
        val storage = context.storage
        val today = LocalDate.now()
        val matched = storage?.let { pluginStorage ->
            readRecords(pluginStorage).firstOrNull { record ->
                val range = CycleCalculator.effectiveRange(record, today) ?: return@firstOrNull false
                !parsed.isBefore(range.first) && !parsed.isAfter(range.second)
            }
        }
        if (matched != null) {
            return PluginActionResult.Navigate(PAGE_EDIT, editParams(matched))
        }
        return PluginActionResult.Navigate(
            PAGE_EDIT,
            mapOf("startDate" to dateRaw, "endDate" to "", "note" to ""),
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
        val window = BaselineCyclePredictor.predictWindow(sorted, profile)

        val metrics = mutableListOf<PluginMetric>()
        val primary: PluginDataAction
        val periodLabel: String
        if (ongoing != null) {
            val day = CycleCalculator.periodDays(ongoing, today)
            val defaultPeriod = profile.defaultPeriodDays.coerceIn(MIN_PERIOD_DAYS, MAX_PERIOD_DAYS)
            val startedToday = ongoing.startDate == today.toString()
            periodLabel = if (startedToday) {
                "今天已开始 · 可点下方修改"
            } else {
                "开始于 ${formatMonthDay(ongoing.startDate)}"
            }
            metrics += PluginMetric(
                label = "经期进行中",
                value = "第 $day 天",
                tone = PluginDataTone.NEGATIVE,
            )
            metrics += PluginMetric(
                label = "经期进度",
                value = "$day / $defaultPeriod 天",
                ratio = (day.toFloat() / defaultPeriod.toFloat()).coerceIn(0f, 1f),
            )
            metrics += PluginMetric(
                label = "开始日期",
                value = formatMonthDay(ongoing.startDate),
            )
            primary = PluginDataAction(
                label = "经期结束了",
                action = PluginAction.Host(ACTION_END_PERIOD, mapOf("id" to ongoing.id)),
                emphasis = PluginButtonEmphasis.PRIMARY,
            )
        } else {
            val last = sorted.lastOrNull()
            if (last == null || window == null) {
                periodLabel = "本机隐私保存"
                metrics += PluginMetric(label = "当前状态", value = "还没有记录")
            } else {
                val daysUntil = ChronoUnit.DAYS.between(today, window.expectedStart).toInt()
                periodLabel = "预计 ${formatWindowRange(window.windowStart, window.windowEnd)} · 仅供参考"
                metrics += when {
                    daysUntil > 0 -> PluginMetric(
                        label = "距下次预计",
                        value = "$daysUntil 天",
                        tone = PluginDataTone.POSITIVE,
                    )

                    daysUntil == 0 -> PluginMetric(
                        label = "预计窗口内",
                        value = "今天",
                        tone = PluginDataTone.NEUTRAL,
                    )

                    else -> PluginMetric(
                        label = "比预计晚",
                        value = "${-daysUntil} 天",
                        tone = PluginDataTone.NEUTRAL,
                    )
                }
                val lastStart = parseDate(last.startDate)
                if (lastStart != null) {
                    val cycleDay = (ChronoUnit.DAYS.between(lastStart, today).toInt() + 1)
                        .coerceAtLeast(1)
                    metrics += PluginMetric(
                        label = "本周期进度",
                        value = "第 $cycleDay 天",
                        ratio = (cycleDay.toFloat() / window.averageCycleDays.toFloat())
                            .coerceIn(0f, 1f),
                    )
                }
                val previous = sorted.dropLast(1).lastOrNull()
                val lastCycleDays = CycleCalculator.cycleDays(previous, last)
                metrics += PluginMetric(
                    label = "上次周期",
                    value = lastCycleDays?.let { "$it 天" } ?: "—",
                )
                metrics += if (window.sampleCount >= 2) {
                    PluginMetric(label = "近期均值", value = "${window.averageCycleDays} 天")
                } else {
                    PluginMetric(label = "默认周期", value = "${profile.defaultCycleDays} 天")
                }
            }
            primary = PluginDataAction(
                label = "经期来了",
                action = PluginAction.Host(ACTION_START_PERIOD),
                emphasis = PluginButtonEmphasis.PRIMARY,
            )
        }
        return PluginDataResult(
            metrics = metrics,
            primaryAction = primary,
            periodLabel = periodLabel,
        )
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
        val ovulationWindows = predictions.map { predicted ->
            val peak = predicted.startDate.minusDays(OVULATION_OFFSET_DAYS.toLong())
            peak.minusDays(OVULATION_WINDOW_DAYS.toLong()) to
                peak.plusDays(OVULATION_WINDOW_DAYS.toLong())
        }

        val firstDay = month.atDay(1)
        val leading = firstDay.dayOfWeek.value - 1
        val gridStart = firstDay.minusDays(leading.toLong())
        val totalCells = ((leading + month.lengthOfMonth() + 6) / 7) * 7
        val days = (0 until totalCells).map { offset ->
            val date = gridStart.plusDays(offset.toLong())
            val marks = marksFor(date, records, predictions, ovulationWindows, today)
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
                        label = "已记录经期",
                        tone = PluginCalendarTone.PRIMARY,
                        style = PluginCalendarMarkStyle.SOLID,
                    ),
                    PluginCalendarLegend(
                        label = "预计经期（推算）",
                        tone = PluginCalendarTone.TERTIARY,
                        style = PluginCalendarMarkStyle.DASHED,
                    ),
                    PluginCalendarLegend(
                        label = "排卵期（估算）",
                        tone = PluginCalendarTone.SECONDARY,
                        style = PluginCalendarMarkStyle.DOT,
                    ),
                ),
            ),
        )
    }

    private fun loadStats(context: PluginPageDataContext): PluginDataResult {
        val storage = context.storage ?: return storageDenied()
        val sorted = CycleCalculator.sortByStart(readRecords(storage))
        val pairs = sorted.zipWithNext { prev, cur ->
            val length = CycleCalculator.cycleDays(prev, cur)
            if (length != null && length in MIN_CYCLE_DAYS..MAX_CYCLE_DAYS) {
                cur to length
            } else {
                null
            }
        }.filterNotNull().takeLast(RECENT_CYCLE_WINDOW_SAMPLES)

        if (pairs.isEmpty()) {
            return PluginDataResult(
                emptyTitle = "记录两次经期后展示周期趋势",
                emptyMessage = "21–35 天均属常见范围，月芽只帮助你观察自己的节奏变化。",
            )
        }
        val maxVal = pairs.maxOf { it.second }.coerceAtLeast(1)
        val avg = pairs.map { it.second }.average().roundToInt()
        val minVal = pairs.minOf { it.second }
        val bars = pairs.map { (record, days) ->
            val date = parseDate(record.startDate)
            val label = if (date != null) "${date.monthValue}/${date.dayOfMonth}" else record.startDate
            PluginBar(
                label = label,
                value = "${days}天",
                ratio = (days.toFloat() / maxVal.toFloat()).coerceIn(0.15f, 1f),
            )
        }
        return PluginDataResult(
            bars = bars,
            chartTotal = "均值 $avg 天（$minVal–$maxVal 天）",
            periodLabel = "21–35 天均属常见",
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
            emptyMessage = "点「经期来了」开始记录，或点右上角补录一次历史经期。",
        )
    }

    /** 温馨提示：配手绘水彩圆章，首次无记录给出温和引导，比预计晚时补充安抚说明。 */
    private fun loadTips(context: PluginPageDataContext): PluginDataResult {
        val storage = context.storage ?: return storageDenied()
        val records = readRecords(storage)
        val profile = readProfile(storage)
        if (records.isEmpty()) {
            return PluginDataResult(
                items = listOf(
                    PluginDataItem(
                        id = "tip-onboarding",
                        title = "记录 2–3 个周期后，月芽会结合波动给出预计窗口" + CycleTips.DISCLAIMER,
                        subtitle = "初次相遇 · 本机隐私保存",
                        titleMaxLines = 3,
                        leadingArtAsset = ART_PHASE_GENERAL,
                        leadingText = "🌿",
                    ),
                ),
            )
        }
        val today = LocalDate.now()
        val info = CycleCalculator.currentPhase(records, profile, today)
        val tips = CycleTips.pick(info.phase, Random.Default)
        val items = mutableListOf<PluginDataItem>()
        val daysUntil = info.daysUntilNext
        if (info.phase != CyclePhase.PERIOD && daysUntil != null && daysUntil < 0) {
            items += PluginDataItem(
                id = "tip-gentle-late",
                title = "比预计晚 ${-daysUntil} 天，周期常受作息、压力或季节波动影响；若持续偏晚或有不适建议就医" +
                    CycleTips.DISCLAIMER,
                subtitle = "温和提示",
                titleMaxLines = 3,
                leadingArtAsset = ART_PHASE_PRE_PERIOD,
                leadingText = "🌙",
            )
        }
        val remainingSlots = (MAX_TIPS_PER_VIEW - items.size).coerceAtLeast(1)
        tips.take(remainingSlots).forEachIndexed { index, tip ->
            items += PluginDataItem(
                id = "tip-${info.phase.name.lowercase(Locale.ROOT)}-$index",
                title = tip + CycleTips.DISCLAIMER,
                subtitle = phaseLabel(info),
                titleMaxLines = 3,
                leadingArtAsset = phaseArtAsset(info.phase),
                leadingText = phaseEmoji(info.phase),
            )
        }
        return PluginDataResult(items = items)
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
        val window = BaselineCyclePredictor.predictWindow(sorted, profile)
        val last = sorted.lastOrNull()
        val previous = sorted.dropLast(1).lastOrNull()
        val daysUntil = window?.let { ChronoUnit.DAYS.between(today, it.expectedStart).toInt() }

        val data = buildJsonObject {
            put("date", today.toString())
            put("inPeriod", ongoing != null)
            ongoing?.let {
                put("periodDay", CycleCalculator.periodDays(it, today))
                put("periodStartDate", it.startDate)
            }
            window?.let {
                put("nextPredictedStartDate", it.expectedStart.toString())
                put("predictedWindowStart", it.windowStart.toString())
                put("predictedWindowEnd", it.windowEnd.toString())
                put("averageCycleDays", it.averageCycleDays)
            }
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
            daysUntil > 0 -> "距下次预计开始还有 $daysUntil 天（预计窗口 ${window?.windowStart} 至 ${window?.windowEnd}）"
            daysUntil == 0 -> "处于预计开始窗口内（预计 ${window?.expectedStart}）"
            else -> "比预计晚 ${-daysUntil} 天（原预计 ${window?.expectedStart}，仅供参考）"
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
                    recent.forEach { record ->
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
        ovulationWindows: List<Pair<LocalDate, LocalDate>>,
        today: LocalDate,
    ): List<PluginCalendarMark> {
        val recorded = records.firstOrNull { record ->
            val range = CycleCalculator.effectiveRange(record, today) ?: return@firstOrNull false
            !date.isBefore(range.first) && !date.isAfter(range.second)
        }
        if (recorded != null) {
            val range = CycleCalculator.effectiveRange(recorded, today)!!
            val dayIndex = (ChronoUnit.DAYS.between(range.first, date).toInt() + 1).coerceAtLeast(1)
            return listOf(
                PluginCalendarMark(
                    tone = PluginCalendarTone.PRIMARY,
                    style = PluginCalendarMarkStyle.SOLID,
                    label = "经期第${dayIndex}天（已记录）",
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
                    label = "预计经期（推算，可能提前或推后）",
                    rangeStart = date == predicted.startDate,
                    rangeEnd = date == predicted.endDate,
                ),
            )
        }
        val inOvulation = ovulationWindows.any { (start, end) ->
            !date.isBefore(start) && !date.isAfter(end)
        }
        if (inOvulation) {
            return listOf(
                PluginCalendarMark(
                    tone = PluginCalendarTone.SECONDARY,
                    style = PluginCalendarMarkStyle.DOT,
                    label = "排卵期（估算）",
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
        val weekday = when (date.dayOfWeek) {
            DayOfWeek.MONDAY -> "周一"
            DayOfWeek.TUESDAY -> "周二"
            DayOfWeek.WEDNESDAY -> "周三"
            DayOfWeek.THURSDAY -> "周四"
            DayOfWeek.FRIDAY -> "周五"
            DayOfWeek.SATURDAY -> "周六"
            DayOfWeek.SUNDAY -> "周日"
        }
        val base = "${date.monthValue}月${date.dayOfMonth}日 $weekday"
        val mark = marks.firstOrNull()?.label
        return buildList {
            add(base)
            mark?.let { add(it) }
            if (date == today) add("今天")
        }.joinToString("，")
    }

    private fun toDataItem(
        record: CycleRecord,
        previous: CycleRecord?,
        today: LocalDate,
    ): PluginDataItem {
        val isOngoing = record.endDate.isNullOrBlank()
        val periodDays = CycleCalculator.periodDays(record, today)
        val cycleDays = CycleCalculator.cycleDays(previous, record)
        val deviation = CycleCalculator.deviationDays(record)
        val title = if (isOngoing) {
            "${formatMonthDay(record.startDate)} 起"
        } else {
            "${formatMonthDay(record.startDate)} – ${formatMonthDay(record.endDate.orEmpty())}"
        }
        val subtitle = buildList {
            add("持续 $periodDays 天")
            cycleDays?.let { add("周期 $it 天") }
            deviation?.let { add("偏差 ${formatSignedDays(it)}") }
        }.joinToString(" · ")
        val params = editParams(record)
        val deleteAction = PluginDataAction(
            label = "删除",
            action = PluginAction.Host(
                ACTION_DELETE_RECORD,
                mapOf("id" to record.id),
                confirm = confirmDelete,
            ),
        )
        val startParsed = parseDate(record.startDate)
        val groupTitle = startParsed?.let { "${it.year}年" }.orEmpty()
        return PluginDataItem(
            id = record.id,
            title = title,
            subtitle = subtitle,
            subtitleMaxLines = 2,
            footer = record.note.takeIf { it.isNotBlank() }.orEmpty(),
            groupTitle = groupTitle,
            badge = if (isOngoing) "进行中" else "",
            trailing = if (isOngoing) "进行中" else "",
            tone = if (isOngoing) PluginDataTone.NEGATIVE else PluginDataTone.NEUTRAL,
            leadingArtAsset = if (isOngoing) ART_RECORD_ONGOING else ART_RECORD_DONE,
            leadingText = if (isOngoing) "🌙" else "🌿",
            clickAction = PluginAction.Navigate(PAGE_EDIT, params),
            swipeLeftAction = deleteAction,
            actionsInMenu = true,
            actions = listOf(
                PluginDataAction(
                    label = "编辑",
                    action = PluginAction.Navigate(PAGE_EDIT, params),
                ),
                deleteAction,
            ),
        )
    }

    private fun editParams(record: CycleRecord): Map<String, String> = mapOf(
        "id" to record.id,
        "startDate" to record.startDate,
        "endDate" to record.endDate.orEmpty(),
        "note" to record.note,
    )

    private fun buildRestoreParams(record: CycleRecord): Map<String, String>? {
        val map = buildMap {
            put("id", record.id)
            put("startDate", record.startDate)
            record.endDate?.let { put("endDate", it) }
            record.predictedStartDate?.let { put("predictedStartDate", it) }
            put("predictionSource", record.predictionSource)
            record.predictionCycleDays?.let { put("predictionCycleDays", it.toString()) }
            if (record.note.isNotBlank()) put("note", record.note)
            if (record.createdAt.isNotBlank()) put("createdAt", record.createdAt)
        }
        if (map.size > MAX_RESTORE_PARAMS) return null
        if (map.values.any { it.length > MAX_RESTORE_PARAM_LENGTH }) return null
        return map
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
            0 -> "预计窗口内"
            else -> "距预计约 ${info.daysUntilNext} 天"
        }

        CyclePhase.OVULATION -> "排卵期（估算）"
        CyclePhase.GENERAL -> "日常关怀"
    }

    private fun phaseArtAsset(phase: CyclePhase): String = when (phase) {
        CyclePhase.PERIOD -> ART_PHASE_PERIOD
        CyclePhase.PRE_PERIOD -> ART_PHASE_PRE_PERIOD
        CyclePhase.OVULATION -> ART_PHASE_OVULATION
        CyclePhase.GENERAL -> ART_PHASE_GENERAL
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

    private fun formatWindowRange(start: LocalDate, end: LocalDate): String =
        if (start.monthValue == end.monthValue) {
            "${start.monthValue}月${start.dayOfMonth}日–${end.dayOfMonth}日"
        } else {
            "${start.format(monthDayFormatter)}–${end.format(monthDayFormatter)}"
        }

    private fun formatRecordRange(record: CycleRecord, today: LocalDate): String {
        val start = formatMonthDay(record.startDate)
        val end = record.endDate?.takeIf { it.isNotBlank() }?.let(::formatMonthDay)
            ?: "${today.format(monthDayFormatter)}（进行中）"
        return "$start–$end"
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
internal const val RECENT_CYCLE_WINDOW_SAMPLES = 6
internal const val MAX_WINDOW_SPREAD_DAYS = 4
internal const val MAX_RESTORE_PARAMS = 16
internal const val MAX_RESTORE_PARAM_LENGTH = 400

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
