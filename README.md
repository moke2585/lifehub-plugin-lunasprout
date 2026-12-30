# 月芽（LunaSprout）

LifeHub 第一方经期记录插件，以独立 headless APK 分发。宿主 Jetpack Compose 渲染声明式页面与日式植物水彩美术资源，插件通过 `ContentProvider` 提供 manifest、页面、action、data 与备份。

- 插件 ID / APK 包名：`com.lifehub.plugin.lunasprout`
- Provider authority：`com.lifehub.plugin.lunasprout.provider`
- 版本：`1.3.1`（`versionCode 6`） · 数据 schema 1 · `minHostVersion 12`
- 页面：3 页（纯 v2 单轨：`home` / `edit` / `settings`） · 数据源 5 个 · action 15 个
- 能力：`ui.action`、`storage.private`、`notification.schedule`
- APK 协议 v1（内联，不使用分片）

## 功能

- **一键打卡与内联反馈**：无进行中记录时显示「经期来了」，有进行中记录时显示「经期结束了」，均带撤销；当天已打卡时主按钮切换为「今天已记录 · 修改」避免重复操作。
- **预测区间 + 温和中性措辞**：基于最近最多 6 次周期长度计算预测区间（不足时回退默认周期 ±1 天），状态卡展示「预计 M月d日–d日 · 可能提前或推后」与周期进度条；超过预计日时采用「比预计晚 N 天」等温和表述，降低焦虑感。
- **三态视觉编码月历**：已记录经期（主色实心）、预计经期区间（三色虚线）、排卵期估算（副色圆点）与无障碍完整读屏语义；点击已有记录日期直达该条编辑页，点击空白日期预填开始日进入补录。
- **近 6 期周期趋势统计**（`lunasprout_stats`）：首页展示周期长度趋势柱状图与平均/最短/最长概览，不做“正常/异常”焦虑判定。
- **历史记录与快捷编辑**：编辑页支持「按默认经期天数填入结束日」与详细日期冲突提示；记录列表采用「进行中」徽标 + `⋮` 三点扩展菜单 + 左滑删除，删除后支持通过提示条一键撤销恢复（`restore_record`）。
- **日式植物水彩美术体系**：全新手绘水彩应用图标、4 枚周期阶段徽章（`phase_*.webp`）、2 枚月相历史徽章（`record_*.webp`）与信笺提示卡底纹（`tips_bg.webp`），全部通过宿主 `PluginArtLimits` 体积与分辨率校验，暗/浅色主题自适应高对比度。
- **温馨提示与每日提醒**：按当前阶段展示温和生活提醒（附「请遵医嘱」免责）与首次使用引导；设置页可开关每日提醒、选择时间与提醒范围，修改即时通知宿主重新排程。
- **隐私优先设置页**：顶部本机存储说明横幅、明确医疗/避孕免责声明，以及带二次确认弹窗的「清空全部数据」（`clear_all_data`）。
- **首页小组件、只读 AI 工具与备份**：小组件标记为敏感数据（宿主支持隐藏开关）；`get_cycle_status` / `list_recent_periods` 只读返回日期与天数、不返回备注正文；三集合纳入宿主统一加密备份。

## 数据

| 集合 | 内容 |
|---|---|
| `cycle_profile` | 默认周期/经期天数、可选出生年份与体重，单条 `id=default` |
| `cycle_records` | 经期记录流水，每次经期一条 |
| `cycle_reminder` | 提醒开关、时间与内容模式，单条 `id=default` |

`cycle_records` 字段：`id`、`startDate`、`endDate`（进行中为 null）、`predictedStartDate`、`predictionSource`（baseline / adaptive / nn）、`predictionCycleDays`、`note`、`createdAt`、`updatedAt`。日期一律 `yyyy-MM-dd` 字符串，派生值实时计算不落库。

## 构建、测试与原生 Compose 视觉回归

本仓库独立构建（ADR-0016），依赖宿主发布的插件 SDK（`lifehubSdkVersion`）：

```powershell
# 1. 单元测试 + 包自检 + 导出多场景数据源 Fixture（供宿主 JVM 渲染测试使用）
.\gradlew.bat testDebugUnitTest --no-daemon --max-workers=1

# 2. 构建调试 APK（产物：apk/build/outputs/apk/debug/lunasprout-apk-debug.apk）
.\gradlew.bat :plugins:lunasprout-apk:assembleDebug --no-daemon --max-workers=1
```

在宿主 `lifehub` 仓库可运行无头 Compose JVM 像素渲染、真实水彩资产挂载与无障碍语义树回归（手机浅/深色、平板横屏、编辑快捷填入、设置清空确认共 6 组场景）：

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests "com.lifehub.app.render.LunaSproutJvmVisualAndBehaviorTest"
```

## 隐私与发布

- 数据仅保存在插件自有 SQLite 中，不发起任何网络请求；备注正文不输出至日志、错误文案或 AI 工具。
- 发布前确认 `manifest.json` 的 `version` 与 `apk/build.gradle.kts` 的 `versionName` 一致并提升 `versionCode`；推送 `v*` 标签运行 `.github/workflows/release.yml` 自动构建与索引签名。
