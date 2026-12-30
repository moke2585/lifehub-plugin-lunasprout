package com.lifehub.app.plugins

import com.lifehub.app.plugin.runtime.dataSourceKey
import com.lifehub.app.plugins.testing.FakePluginStorage
import com.lifehub.pluginapi.PluginDataResult
import com.lifehub.pluginapi.PluginPageDataContext
import com.lifehub.pluginapi.PluginPageDataRequest
import java.io.File
import java.time.LocalDate
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 导出月芽真实业务数据源快照（JSON），供宿主 JVM Compose 无头渲染与视觉/布局审计直接加载。
 * 运行时传入 `-Dlunasprout.exportFixturesDir=<dir>` 即可写出所有典型场景快照。
 */
class LunaSproutFixtureExportTest {

    private val json = Json {
        encodeDefaults = true
        prettyPrint = true
    }

    @Test
    fun exportsRealisticDataFixturesWhenRequested() {
        val dirPath = System.getProperty("lunasprout.exportFixturesDir").orEmpty().trim()
        val outDir = if (dirPath.isBlank()) {
            File("build/reports/lunasprout-fixtures")
        } else {
            File(dirPath)
        }
        outDir.mkdirs()

        // 场景 1：稳定多周期记录（含周期趋势柱图、预计区间、排卵期估算圆点、历史列表）
        val richStorage = FakePluginStorage()
        val today = LocalDate.now()
        insertRecord(richStorage, "cr_1", today.minusDays(106), today.minusDays(102), "作息规律，状态轻松")
        insertRecord(richStorage, "cr_2", today.minusDays(78), today.minusDays(74), "")
        insertRecord(richStorage, "cr_3", today.minusDays(49), today.minusDays(44), "第一天轻微腹胀，热敷后缓解")
        insertRecord(richStorage, "cr_4", today.minusDays(21), today.minusDays(17), "早睡多喝温水")
        writeScenario(outDir, "rich", richStorage)

        // 场景 2：经期进行中（进行中徽章 + 暖绯山茶提示）
        val ongoingStorage = FakePluginStorage()
        insertRecord(ongoingStorage, "cr_o1", today.minusDays(30), today.minusDays(26), "")
        insertRecord(ongoingStorage, "cr_o2", today.minusDays(1), null, "注意腰腹保暖")
        writeScenario(outDir, "ongoing", ongoingStorage)

        // 场景 3：首次冷启动空态
        writeScenario(outDir, "empty", FakePluginStorage())

        assertTrue(File(outDir, "rich.json").isFile)
        assertTrue(File(outDir, "ongoing.json").isFile)
        assertTrue(File(outDir, "empty.json").isFile)
    }

    private fun writeScenario(outDir: File, name: String, storage: FakePluginStorage) {
        val sources = listOf(
            LunaSproutPlugin.SOURCE_STATUS,
            LunaSproutPlugin.SOURCE_CALENDAR,
            LunaSproutPlugin.SOURCE_TIPS,
            LunaSproutPlugin.SOURCE_STATS,
            LunaSproutPlugin.SOURCE_HISTORY,
        )
        val payload = sources.associateWith { sourceId ->
            loadSource(storage, sourceId)
        }
        File(outDir, "$name.json").writeText(json.encodeToString(payload), Charsets.UTF_8)
    }

    private fun loadSource(storage: FakePluginStorage, sourceId: String): PluginDataResult {
        val handler = LunaSproutPlugin.dataHandlers[dataSourceKey(LunaSproutPlugin.PLUGIN_ID, sourceId)]
            ?: error("未注册数据源 $sourceId")
        return handler.load(
            PluginPageDataContext(
                request = PluginPageDataRequest(
                    pluginId = LunaSproutPlugin.PLUGIN_ID,
                    pageId = "home",
                    sourceId = sourceId,
                ),
                storage = storage,
            ),
        )
    }

    private fun insertRecord(
        storage: FakePluginStorage,
        id: String,
        start: LocalDate,
        end: LocalDate?,
        note: String,
    ) {
        val record = CycleRecord(
            id = id,
            startDate = start.toString(),
            endDate = end?.toString(),
            note = note,
        )
        storage.insert("cycle_records", json.encodeToString(record), id)
    }
}
