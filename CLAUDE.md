# CLAUDE.md — 月芽插件

本文件供 AI 助手快速理解本仓库。开始前同时阅读 `README.md`、`docs/ux-polish-plan.md` 与宿主 `../lifehub/CLAUDE.md`。

## 项目定位

LifeHub 第一方经期记录插件，以独立 headless APK 分发。宿主 Jetpack Compose 渲染纯 v2 声明式页面与手绘水彩美术资产，插件通过 `ContentProvider` 提供 manifest、页面、action、data、排程回调与备份。

- 插件 ID / APK 包名：`com.lifehub.plugin.lunasprout`
- Provider authority：`com.lifehub.plugin.lunasprout.provider`
- 版本 `1.3.1`（`versionCode 6`） · 数据 schema 1 · `minHostVersion 17`
- 页面 3 页（`home` / `edit` / `settings`，纯 v2 单轨 `pages/*.json`） · 数据源 5 个 · action 15 个
- 能力：`ui.action`、`storage.private`、`notification.schedule`
- APK 协议 v1（内联，不使用分片）

## 模块与关键文件

| 路径 | 作用 |
|---|---|
| `build.gradle.kts` | `:plugins:lunasprout` 共享库 |
| `src/main/java/com/lifehub/app/plugins/LunaSproutPlugin.kt` | 模块入口、15 个 action / 5 个数据源、`PredictedWindow` 区间预测、周期趋势统计、`CycleTips` 与只读 AI 工具 |
| `src/main/assets/plugins/com.lifehub.plugin.lunasprout/manifest.json` | manifest、页面、快捷创建、小组件、AI 工具声明 |
| `src/main/assets/plugins/com.lifehub.plugin.lunasprout/pages/*.json` | 3 个声明式页面（纯 v2 单轨源文件） |
| `src/main/assets/plugins/com.lifehub.plugin.lunasprout/art/` | 日式植物水彩资产（`icon.png`、`phase_*.webp`、`record_*.webp`、`tips_bg.webp`，总计 ~438 KiB，远低于 1536 KiB 上限） |
| `src/main/assets/plugins/com.lifehub.plugin.lunasprout/ai_tools.json` | 两个只读 AI 工具 schema |
| `src/test/java/com/lifehub/app/plugins/LunaSproutPluginTest.kt` | 全量逻辑、预测区间、撤销恢复、清空确认与包校验单元测试 |
| `src/test/java/com/lifehub/app/plugins/LunaSproutFixtureExportTest.kt` | 导出 `rich/ongoing/empty` 真实数据快照至 `build/reports/lunasprout-fixtures/` 供宿主 JVM 像素渲染测试消费 |
| `apk/src/main/java/com/lifehub/plugin/lunasprout/apk/LunaSproutApkProvider.kt` | provider 分发（含 `schedule` / `scheduledTask`） |
| `apk/src/main/java/com/lifehub/plugin/lunasprout/apk/HostScheduleClient.kt` | 提醒/清空数据变更后通知宿主重新排程（`SCHEDULE_SYNC_ACTION_IDS` 含 `ACTION_CLEAR_ALL_DATA`） |

## 数据与交互要点

- **三集合**：`cycle_profile`（`id=default`）、`cycle_records`（流水）、`cycle_reminder`（`id=default`）。
- **预测区间与温和文案**：`PredictedWindow` 基于近 6 次周期长度波动计算区间（不足回退默认周期 ±1 天）；统一采用「预计 / 推算 / 估算 / 比预计晚 N 天」，避免焦虑性措辞。
- **日历与列表细节**：三态编码（已记录 `PRIMARY+SOLID` / 预计 `TERTIARY+DASHED` / 排卵估算 `SECONDARY+DOT`）；`recordList` 渲染 `item.trailing` 而非 `item.badge`，进行中条目需同时设置 `badge` 与 `trailing = "进行中"` 配合 `actionsInMenu = true` 与 `swipeLeftAction`。
- **撤销删除**：`ACTION_DELETE_RECORD` 返回带 `ACTION_RESTORE_RECORD` 的 `undoAction`，参数受 `MAX_RESTORE_PARAMS` / `MAX_RESTORE_PARAM_LENGTH` 保护。

## 构建与测试

```powershell
# 插件单测 + Fixture 导出
.\gradlew.bat testDebugUnitTest --no-daemon --max-workers=1

# 调试 APK
.\gradlew.bat :plugins:lunasprout-apk:assembleDebug --no-daemon --max-workers=1

# 宿主侧无头 Compose 多视口/暗浅色渲染 + 真实美术加载 + 语义树无障碍审计
# （在 ../lifehub 目录执行）
.\gradlew.bat :app:testDebugUnitTest --tests "com.lifehub.app.render.LunaSproutJvmVisualAndBehaviorTest"
```

## 约定与陷阱

- 日期一律 `yyyy-MM-dd` 字符串，派生值不落库；新增字段必须兼容旧备份数据。
- 修改页面直接编辑 `pages/*.json`（`schemaVersion: 2`）；美术资源严守 `PluginArtLimits`（单文件 ≤ 512 KiB、总目录 ≤ 1536 KiB、仅小写 `.png`/`.webp`）。
- AI 工具保持只读且绝不返回 `note` 正文；不在日志或错误文案输出备注内容。
