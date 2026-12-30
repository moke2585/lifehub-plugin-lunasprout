package com.lifehub.app.plugins

import com.lifehub.app.plugin.runtime.dataSourceKey
import com.lifehub.app.plugins.testing.FakePluginStorage
import com.lifehub.pluginapi.PluginAction
import com.lifehub.pluginapi.PluginActionContext
import com.lifehub.pluginapi.PluginActionRequest
import com.lifehub.pluginapi.PluginActionResult
import com.lifehub.pluginapi.PluginAiToolCallRequest
import com.lifehub.pluginapi.PluginCalendarMarkStyle
import com.lifehub.pluginapi.PluginDataResult
import com.lifehub.pluginapi.PluginPageDataContext
import com.lifehub.pluginapi.PluginPageDataRequest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.random.Random
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LunaSproutPluginTest {

    private val storage = FakePluginStorage()
    private val json = Json { ignoreUnknownKeys = true }
    private val today: LocalDate = LocalDate.now()

    @Test
    fun coldStartShowsEmptyStatusAndStartAction() {
        val status = data(LunaSproutPlugin.SOURCE_STATUS)

        assertEquals("还没有记录", status.metrics.first().value)
        assertEquals("经期来了", status.primaryAction?.label)
    }

    @Test
    fun startPeriodCreatesOngoingRecordWithPrediction() {
        insert(start = today.minusDays(30), end = today.minusDays(26))

        val result = action(LunaSproutPlugin.ACTION_START_PERIOD)

        assertTrue(result is PluginActionResult.Refresh)
        val ongoing = records().last()
        assertEquals(today.toString(), ongoing.startDate)
        assertNull(ongoing.endDate)
        // 30 天前的记录 + 28 天周期 = 2 天前
        assertEquals(today.minusDays(2).toString(), ongoing.predictedStartDate)
        assertEquals(PREDICTION_BASELINE, ongoing.predictionSource)
        assertEquals(DEFAULT_CYCLE_DAYS, ongoing.predictionCycleDays)
        assertEquals("经期结束了", data(LunaSproutPlugin.SOURCE_STATUS).primaryAction?.label)
    }

    @Test
    fun startPeriodIsRejectedWhenAlreadyOngoing() {
        action(LunaSproutPlugin.ACTION_START_PERIOD)

        val result = action(LunaSproutPlugin.ACTION_START_PERIOD)

        assertTrue(result is PluginActionResult.Failure)
        assertEquals(1, records().size)
    }

    @Test
    fun endPeriodFillsEndDateAndUndoReopens() {
        action(LunaSproutPlugin.ACTION_START_PERIOD)
        val id = records().single().id

        val ended = action(LunaSproutPlugin.ACTION_END_PERIOD, mapOf("id" to id))

        assertTrue(ended is PluginActionResult.Refresh)
        assertEquals(today.toString(), records().single().endDate)
        assertEquals("经期来了", data(LunaSproutPlugin.SOURCE_STATUS).primaryAction?.label)

        action(LunaSproutPlugin.ACTION_REOPEN_PERIOD, mapOf("id" to id))
        assertNull(records().single().endDate)
    }

    @Test
    fun endPeriodRejectsEndBeforeStart() {
        action(LunaSproutPlugin.ACTION_START_PERIOD)
        val id = records().single().id

        val result = action(
            LunaSproutPlugin.ACTION_END_PERIOD,
            mapOf("id" to id, "endDate" to today.minusDays(1).toString()),
        )

        assertTrue(result is PluginActionResult.Failure)
        assertNull(records().single().endDate)
    }

    @Test
    fun saveRecordRejectsFutureAndOverlappingRanges() {
        insert(start = today.minusDays(20), end = today.minusDays(16))

        val future = action(
            LunaSproutPlugin.ACTION_SAVE_RECORD,
            mapOf("startDate" to today.plusDays(1).toString()),
        )
        assertTrue(future is PluginActionResult.Failure)

        val overlap = action(
            LunaSproutPlugin.ACTION_SAVE_RECORD,
            mapOf(
                "startDate" to today.minusDays(18).toString(),
                "endDate" to today.minusDays(14).toString(),
            ),
        )
        assertTrue(overlap is PluginActionResult.Failure)
        assertEquals(1, records().size)
    }

    @Test
    fun editingRecordRecalculatesAdjacentCycle() {
        val first = insert(start = today.minusDays(40), end = today.minusDays(36))
        insert(start = today.minusDays(12), end = today.minusDays(8))

        val before = data(LunaSproutPlugin.SOURCE_HISTORY).items.first()
        assertTrue(before.subtitle.contains("周期 28 天"))

        action(
            LunaSproutPlugin.ACTION_SAVE_RECORD,
            mapOf(
                "id" to first,
                "startDate" to today.minusDays(38).toString(),
                "endDate" to today.minusDays(34).toString(),
                "note" to "痛经",
            ),
        )

        val after = data(LunaSproutPlugin.SOURCE_HISTORY).items.first()
        assertTrue(after.subtitle.contains("周期 26 天"))
        val edited = data(LunaSproutPlugin.SOURCE_HISTORY).items.first { it.id == first }
        assertEquals("痛经", edited.footer)
    }

    @Test
    fun backfilledRecordUsesPrecedingCyclesForPrediction() {
        insert(start = today.minusDays(60), end = today.minusDays(56))
        insert(start = today.minusDays(10), end = today.minusDays(6))

        val result = action(
            LunaSproutPlugin.ACTION_SAVE_RECORD,
            mapOf(
                "startDate" to today.minusDays(32).toString(),
                "endDate" to today.minusDays(28).toString(),
            ),
        )

        assertTrue(result is PluginActionResult.Navigate)
        val backfilled = records()[1]
        // 只用早于它的记录推算：60 天前 + 28 天 = 32 天前
        assertEquals(today.minusDays(32).toString(), backfilled.predictedStartDate)
        assertEquals(0, CycleCalculator.deviationDays(backfilled))
    }

    @Test
    fun firstRecordHasNoPrediction() {
        val result = action(
            LunaSproutPlugin.ACTION_SAVE_RECORD,
            mapOf("startDate" to today.minusDays(5).toString()),
        )

        assertTrue(result is PluginActionResult.Navigate)
        assertNull(records().single().predictedStartDate)
    }

    @Test
    fun deleteRecordRemovesIt() {
        val id = insert(start = today.minusDays(20), end = today.minusDays(16))

        val result = action(LunaSproutPlugin.ACTION_DELETE_RECORD, mapOf("id" to id))

        assertTrue(result is PluginActionResult.Refresh)
        assertTrue(records().isEmpty())
    }

    @Test
    fun saveProfileValidatesRanges() {
        val tooShort = action(
            LunaSproutPlugin.ACTION_SAVE_PROFILE,
            mapOf("defaultCycleDays" to "10", "defaultPeriodDays" to "5"),
        )
        assertTrue(tooShort is PluginActionResult.Failure)

        val saved = action(
            LunaSproutPlugin.ACTION_SAVE_PROFILE,
            mapOf(
                "defaultCycleDays" to "30",
                "defaultPeriodDays" to "6",
                "birthYear" to "1998",
                "weightKg" to "52.5",
            ),
        )
        assertTrue(saved is PluginActionResult.Navigate)

        val profile = storage.get("cycle_profile", "default")
        assertTrue(profile != null)
        val decoded = json.decodeFromString<CycleProfile>(profile!!.payload)
        assertEquals(30, decoded.defaultCycleDays)
        assertEquals(6, decoded.defaultPeriodDays)
        assertEquals(1998, decoded.birthYear)
        assertEquals(52.5, decoded.weightKg!!, 0.001)
    }

    @Test
    fun calendarMarksRecordedAndPredictedPeriods() {
        // 记录开始日为 28 天前，预测开始日正好是今天，两个标记都落在确定可见的格子里。
        insert(start = today.minusDays(28), end = today.minusDays(24))

        val recordedMonth = data(
            LunaSproutPlugin.SOURCE_CALENDAR,
            mapOf("anchor" to today.minusDays(26).toString()),
        ).calendar!!
        val recorded = recordedMonth.days.first { it.date == today.minusDays(26).toString() }
        assertEquals(PluginCalendarMarkStyle.SOLID, recorded.marks.single().style)

        val currentMonth = data(
            LunaSproutPlugin.SOURCE_CALENDAR,
            mapOf("anchor" to today.toString()),
        ).calendar!!
        val todayCell = currentMonth.days.first { it.date == today.toString() }
        assertTrue(todayCell.today)
        assertEquals(PluginCalendarMarkStyle.DASHED, todayCell.marks.single().style)
        assertEquals(3, currentMonth.legend.size)
        assertTrue(todayCell.label.contains("预计经期"))
        assertTrue(todayCell.label.contains("今天"))
    }

    @Test
    fun aiToolsReturnDatesWithoutNote() {
        insert(start = today.minusDays(30), end = today.minusDays(26), note = "痛经")

        val status = LunaSproutPlugin.executeAiTool(
            aiRequest(LunaSproutPlugin.AI_TOOL_STATUS),
            storage,
        )
        assertTrue(status.ok)
        assertTrue(status.result!!.data.toString().contains("nextPredictedStartDate"))

        val recent = LunaSproutPlugin.executeAiTool(
            aiRequest(LunaSproutPlugin.AI_TOOL_RECENT_PERIODS),
            storage,
        )
        assertTrue(recent.ok)
        val payload = recent.result!!.data.toString()
        assertTrue(payload.contains("periodDays"))
        assertFalse(payload.contains("痛经"))
    }

    @Test
    fun aiToolRejectsUnknownTool() {
        val response = LunaSproutPlugin.executeAiTool(aiRequest("unknown_tool"), storage)

        assertFalse(response.ok)
    }

    // ------------------------------------------------------------------
    // 每日提醒与温馨提示
    // ------------------------------------------------------------------

    @Test
    fun reminderActionsSaveAndExposeSchedule() {
        assertTrue(
            action(LunaSproutPlugin.ACTION_SET_REMINDER_ENABLED, mapOf("remindEnabled" to "true"))
                is PluginActionResult.Refresh,
        )
        assertTrue(
            action(LunaSproutPlugin.ACTION_SET_REMINDER_TIME, mapOf("remindTime" to "08:30"))
                is PluginActionResult.Refresh,
        )
        assertTrue(
            action(LunaSproutPlugin.ACTION_SET_REMINDER_MODE, mapOf("remindMode" to REMINDER_MODE_DAILY))
                is PluginActionResult.Refresh,
        )

        val settings = LunaSproutPlugin.loadReminder(storage)
        assertTrue(settings.enabled)
        assertEquals(8, settings.hour)
        assertEquals(30, settings.minute)
        assertEquals(REMINDER_MODE_DAILY, settings.mode)

        val schedule = LunaSproutPlugin.querySchedule(storage)
        assertTrue(schedule.enabled)
        assertTrue(schedule.nextRunAt > System.currentTimeMillis())
    }

    @Test
    fun openSettingsCarriesReminderValuesAsPageParams() {
        action(LunaSproutPlugin.ACTION_SET_REMINDER_ENABLED, mapOf("remindEnabled" to "true"))
        action(LunaSproutPlugin.ACTION_SET_REMINDER_TIME, mapOf("remindTime" to "08:30"))

        val result = action(LunaSproutPlugin.ACTION_OPEN_SETTINGS)

        assertTrue(result is PluginActionResult.Navigate)
        val params = (result as PluginActionResult.Navigate).params
        assertEquals("true", params["remindEnabled"])
        assertEquals("08:30", params["remindTime"])
        assertEquals(REMINDER_MODE_CYCLE, params["remindMode"])
    }

    @Test
    fun rejectsInvalidReminderValues() {
        assertTrue(
            action(LunaSproutPlugin.ACTION_SET_REMINDER_TIME, mapOf("remindTime" to "24:00"))
                is PluginActionResult.Failure,
        )
        assertTrue(
            action(LunaSproutPlugin.ACTION_SET_REMINDER_TIME, mapOf("remindTime" to "9"))
                is PluginActionResult.Failure,
        )
        assertTrue(
            action(LunaSproutPlugin.ACTION_SET_REMINDER_MODE, mapOf("remindMode" to "unknown"))
                is PluginActionResult.Failure,
        )
        assertTrue(
            action(LunaSproutPlugin.ACTION_SET_REMINDER_ENABLED, mapOf("remindEnabled" to "yes"))
                is PluginActionResult.Failure,
        )
    }

    @Test
    fun nextRunRollsToTomorrowWhenTimePassed() {
        val now = LocalDateTime.of(2026, 12, 11, 10, 0)
        val zone = ZoneId.systemDefault()

        val passed = LunaSproutPlugin.nextReminderRunAt(
            ReminderSettings(enabled = true, hour = 9, minute = 0),
            now,
        )!!
        assertEquals(
            LocalDateTime.of(2026, 12, 12, 9, 0),
            Instant.ofEpochMilli(passed).atZone(zone).toLocalDateTime(),
        )

        val upcoming = LunaSproutPlugin.nextReminderRunAt(
            ReminderSettings(enabled = true, hour = 11, minute = 30),
            now,
        )!!
        assertEquals(
            LocalDateTime.of(2026, 12, 11, 11, 30),
            Instant.ofEpochMilli(upcoming).atZone(zone).toLocalDateTime(),
        )

        assertNull(LunaSproutPlugin.nextReminderRunAt(ReminderSettings(enabled = false), now))
    }

    @Test
    fun scheduledTaskSkipsWhenReminderDisabled() {
        val result = LunaSproutPlugin.runScheduledTask(storage, System.currentTimeMillis())

        assertNull(result.notification)
        assertEquals(0L, result.nextRunAt)
    }

    @Test
    fun phaseDetectionCoversAllPhases() {
        val profile = CycleProfile()

        // 进行中的经期优先。
        assertEquals(
            CyclePhase.PERIOD,
            CycleCalculator.currentPhase(listOf(record("a", today.minusDays(1))), profile, today).phase,
        )
        // 开始日 25 天前：预计 3 天后开始，落在经前窗口。
        assertEquals(
            CyclePhase.PRE_PERIOD,
            CycleCalculator.currentPhase(
                listOf(record("a", today.minusDays(25), today.minusDays(21))),
                profile,
                today,
            ).phase,
        )
        // 开始日 12 天前：预计 16 天后开始，排卵日估算在 2 天后。
        assertEquals(
            CyclePhase.OVULATION,
            CycleCalculator.currentPhase(
                listOf(record("a", today.minusDays(12), today.minusDays(8))),
                profile,
                today,
            ).phase,
        )
        // 开始日 5 天前：离经前窗口和排卵窗口都远。
        assertEquals(
            CyclePhase.GENERAL,
            CycleCalculator.currentPhase(
                listOf(record("a", today.minusDays(5), today.minusDays(1))),
                profile,
                today,
            ).phase,
        )
        assertEquals(
            CyclePhase.GENERAL,
            CycleCalculator.currentPhase(emptyList(), profile, today).phase,
        )
    }

    @Test
    fun periodReminderCarriesTipsAndDisclaimer() {
        val info = CyclePhaseInfo(CyclePhase.PERIOD, periodDay = 2)
        val tips = CycleTips.pick(info.phase, Random(1))

        val notification = LunaSproutPlugin.buildReminderNotification(
            ReminderSettings(enabled = true),
            info,
            tips,
        )!!

        assertTrue(notification.title.contains("经期提醒"))
        assertTrue(notification.title.contains("第 2 天"))
        tips.forEach { tip ->
            assertTrue(notification.body.contains(tip))
            assertTrue(notification.body.contains(CycleTips.DISCLAIMER))
        }
    }

    @Test
    fun cycleModeSkipsGeneralPhaseWhileDailyModeNotifies() {
        val info = CyclePhaseInfo(CyclePhase.GENERAL, daysUntilNext = 20)
        val tips = CycleTips.pick(info.phase, Random(1))

        assertNull(
            LunaSproutPlugin.buildReminderNotification(ReminderSettings(enabled = true), info, tips),
        )
        assertNotNull(
            LunaSproutPlugin.buildReminderNotification(
                ReminderSettings(enabled = true, mode = REMINDER_MODE_DAILY),
                info,
                tips,
            ),
        )
    }

    @Test
    fun prePeriodReminderAnnouncesDaysUntilStart() {
        val notification = LunaSproutPlugin.buildReminderNotification(
            ReminderSettings(enabled = true),
            CyclePhaseInfo(CyclePhase.PRE_PERIOD, daysUntilNext = 3),
            listOf("提前备好卫生用品"),
        )!!

        assertEquals("预计 3 天后经期开始", notification.title)
        assertTrue(notification.body.contains("提前备好卫生用品"))
    }

    @Test
    fun tipsComeFromPhaseLibraryWithDisclaimer() {
        val tips = CycleTips.pick(CyclePhase.PRE_PERIOD, Random(7))

        assertTrue(tips.size in 1..MAX_TIPS_PER_VIEW)
        assertEquals(tips.size, tips.distinct().size)
        tips.forEach { tip ->
            assertTrue(CycleTips.library(CyclePhase.PRE_PERIOD).contains(tip))
            assertTrue((tip + CycleTips.DISCLAIMER).contains("遵医嘱"))
        }
    }

    @Test
    fun tipsDataSourceReturnsOneOrTwoItemsWithDisclaimer() {
        action(LunaSproutPlugin.ACTION_START_PERIOD)

        val result = data(LunaSproutPlugin.SOURCE_TIPS)

        assertTrue(result.items.size in 1..MAX_TIPS_PER_VIEW)
        result.items.forEach { item ->
            assertTrue(item.title.endsWith(CycleTips.DISCLAIMER))
            assertTrue(item.subtitle.contains("经期"))
        }
    }

    @Test
    fun repeatedOpensCanShowDifferentTips() {
        // 同一阶段换随机种子取样：不保证每次都不同，但不会永远只有一种组合。
        val samples = (1..20).map { CycleTips.pick(CyclePhase.PERIOD, Random(it)).sorted() }

        assertTrue(samples.distinct().size > 1)
    }

    @Test
    fun deleteRecordProvidesUndoAndRestoresRecord() {
        val id = insert(start = today.minusDays(20), end = today.minusDays(16), note = "热敷舒缓")

        val deleted = action(LunaSproutPlugin.ACTION_DELETE_RECORD, mapOf("id" to id))

        assertTrue(deleted is PluginActionResult.Refresh)
        val refresh = deleted as PluginActionResult.Refresh
        assertEquals("撤销", refresh.undoLabel)
        val undoHost = refresh.undoAction as PluginAction.Host
        assertEquals(LunaSproutPlugin.ACTION_RESTORE_RECORD, undoHost.actionId)
        assertTrue(records().isEmpty())

        val restored = action(LunaSproutPlugin.ACTION_RESTORE_RECORD, undoHost.params)
        assertTrue(restored is PluginActionResult.Refresh)
        assertEquals(1, records().size)
        assertEquals("热敷舒缓", records().single().note)

        // 重复恢复应拒绝
        val duplicate = action(LunaSproutPlugin.ACTION_RESTORE_RECORD, undoHost.params)
        assertTrue(duplicate is PluginActionResult.Failure)
    }

    @Test
    fun selectDayOpensExistingRecordOrPrefillsNewDate() {
        val id = insert(start = today.minusDays(10), end = today.minusDays(6), note = "测试备注")

        val hit = action(
            LunaSproutPlugin.ACTION_SELECT_DAY,
            mapOf("date" to today.minusDays(8).toString()),
        )
        assertTrue(hit is PluginActionResult.Navigate)
        val hitParams = (hit as PluginActionResult.Navigate).params
        assertEquals(id, hitParams["id"])
        assertEquals("测试备注", hitParams["note"])

        val blank = action(
            LunaSproutPlugin.ACTION_SELECT_DAY,
            mapOf("date" to today.minusDays(2).toString()),
        )
        assertTrue(blank is PluginActionResult.Navigate)
        val blankParams = (blank as PluginActionResult.Navigate).params
        assertNull(blankParams["id"])
        assertEquals(today.minusDays(2).toString(), blankParams["startDate"])
    }

    @Test
    fun fillDefaultEndCalculatesClampedEndDate() {
        val start = today.minusDays(12)
        val filled = action(
            LunaSproutPlugin.ACTION_FILL_DEFAULT_END,
            mapOf("startDate" to start.toString(), "note" to "补录"),
        )
        assertTrue(filled is PluginActionResult.Navigate)
        val params = (filled as PluginActionResult.Navigate).params
        assertEquals(start.plusDays((DEFAULT_PERIOD_DAYS - 1).toLong()).toString(), params["endDate"])
        assertEquals("补录", params["note"])

        // 距今不足默认经期天数时，封口到今天
        val recent = action(
            LunaSproutPlugin.ACTION_FILL_DEFAULT_END,
            mapOf("startDate" to today.minusDays(1).toString()),
        )
        assertEquals(today.toString(), (recent as PluginActionResult.Navigate).params["endDate"])
    }

    @Test
    fun predictionWindowUsesRecentCycleSamplesAndGentleLateWording() {
        insert(start = today.minusDays(92), end = today.minusDays(88))
        insert(start = today.minusDays(64), end = today.minusDays(60))
        insert(start = today.minusDays(34), end = today.minusDays(30))

        val status = data(LunaSproutPlugin.SOURCE_STATUS)
        assertEquals("比预计晚", status.metrics.first().label)
        assertTrue(status.periodLabel.contains("预计"))
        assertTrue(status.metrics.any { it.label == "本周期进度" && it.ratio != null })

        val tips = data(LunaSproutPlugin.SOURCE_TIPS)
        assertTrue(tips.items.first().title.contains("比预计晚"))
        assertTrue(tips.items.all { !it.leadingArtAsset.isNullOrBlank() })

        val stats = data(LunaSproutPlugin.SOURCE_STATS)
        assertEquals(2, stats.bars.size)
        assertTrue(stats.chartTotal.contains("均值"))
    }

    @Test
    fun historyItemsCarryArtBadgesAndClearAllDataWipesStorage() {
        action(LunaSproutPlugin.ACTION_START_PERIOD)
        action(LunaSproutPlugin.ACTION_SET_REMINDER_ENABLED, mapOf("remindEnabled" to "true"))

        val history = data(LunaSproutPlugin.SOURCE_HISTORY)
        assertEquals("进行中", history.items.single().badge)
        assertEquals("art/record_ongoing.webp", history.items.single().leadingArtAsset)
        assertTrue(history.items.single().actionsInMenu)

        val cleared = action(LunaSproutPlugin.ACTION_CLEAR_ALL_DATA)
        assertTrue(cleared is PluginActionResult.Navigate)
        assertTrue(records().isEmpty())
        assertFalse(LunaSproutPlugin.loadReminder(storage).enabled)
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private fun record(id: String, start: LocalDate, end: LocalDate? = null): CycleRecord =
        CycleRecord(id = id, startDate = start.toString(), endDate = end?.toString())

    private fun insert(start: LocalDate, end: LocalDate?, note: String = ""): String {
        val id = "cr_test_${storage.count("cycle_records") + 1}"
        val record = CycleRecord(
            id = id,
            startDate = start.toString(),
            endDate = end?.toString(),
            note = note,
        )
        storage.insert("cycle_records", json.encodeToString(record), id)
        return id
    }

    private fun records(): List<CycleRecord> = storage
        .list("cycle_records", 200, 0)
        .mapNotNull { runCatching { json.decodeFromString<CycleRecord>(it.payload) }.getOrNull() }
        .sortedBy { it.startDate }

    private fun action(actionId: String, params: Map<String, String> = emptyMap()): PluginActionResult {
        val handler = LunaSproutPlugin.actionHandlers[actionId]
            ?: error("未注册动作 $actionId")
        return handler.handle(
            PluginActionContext(
                request = PluginActionRequest(
                    pluginId = LunaSproutPlugin.PLUGIN_ID,
                    pageId = "home",
                    actionId = actionId,
                    params = params,
                ),
                storage = storage,
            ),
        )
    }

    private fun data(sourceId: String, params: Map<String, String> = emptyMap()): PluginDataResult {
        val handler = LunaSproutPlugin.dataHandlers[dataSourceKey(LunaSproutPlugin.PLUGIN_ID, sourceId)]
            ?: error("未注册数据源 $sourceId")
        return handler.load(
            PluginPageDataContext(
                request = PluginPageDataRequest(
                    pluginId = LunaSproutPlugin.PLUGIN_ID,
                    pageId = "home",
                    sourceId = sourceId,
                    params = params,
                ),
                storage = storage,
            ),
        )
    }

    private fun aiRequest(tool: String) = PluginAiToolCallRequest(
        pluginId = LunaSproutPlugin.PLUGIN_ID,
        tool = tool,
        arguments = JsonObject(emptyMap()),
        requestId = "req_test",
        confirmed = false,
    )
}
