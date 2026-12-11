# CLAUDE.md — 月芽插件

本文件供 AI 助手快速理解本仓库。开始前同时阅读 `README.md` 与宿主 [CLAUDE.md](https://github.com/moke2585/lifehub/blob/main/CLAUDE.md)。

## 项目定位

LifeHub 第一方经期记录插件，以独立 headless APK 分发。宿主渲染页面，插件通过 `ContentProvider` 提供 manifest、页面、action、data 与备份。

- 插件 ID / APK 包名：`com.lifehub.plugin.lunasprout`
- Provider authority：`com.lifehub.plugin.lunasprout.provider`
- 版本 1.0.0（versionCode 1），数据 schema 1
- 页面 3（home / edit / settings），action 9
- 能力：`ui.action`、`storage.private`
- APK 协议 v1（内联，不使用分片）

## 模块与关键文件

| 路径 | 作用 |
|---|---|
| `build.gradle.kts` | `:plugins:lunasprout` 共享库 |
| `src/main/java/com/lifehub/app/plugins/LunaSproutPlugin.kt` | 模块入口、action/data handler、模型、派生计算、预测器、AI 工具 |
| `src/main/assets/plugins/com.lifehub.plugin.lunasprout/manifest.json` | manifest、页面、快捷创建、小组件、AI 工具声明 |
| `src/main/assets/plugins/com.lifehub.plugin.lunasprout/pages-v2/*.json` | 3 个声明式页面（v2 源文件） |
| `src/main/assets/plugins/com.lifehub.plugin.lunasprout/pages/*.json` | 由宿主 `tools/generate_v1_pages.py` 生成，不要手工编辑 |
| `src/main/assets/plugins/com.lifehub.plugin.lunasprout/ai_tools.json` | 两个只读 AI 工具的 schema |
| `src/test/java/com/lifehub/app/plugins/LunaSproutPluginTest.kt` | 14 项单元测试 |
| `apk/build.gradle.kts` | `:plugins:lunasprout-apk` application |
| `apk/src/main/java/com/lifehub/plugin/lunasprout/apk/LunaSproutApkProvider.kt` | provider 方法分发 |
| `apk/src/main/java/com/lifehub/plugin/lunasprout/apk/LunaSproutApkStorage.kt` | 插件自有 SQLite + 快照导入导出 |

## 数据

| 集合 | 内容 |
|---|---|
| `cycle_profile` | 默认周期/经期天数、出生年份、体重；单条 `id: default` |
| `cycle_records` | 经期记录流水 |

派生值不落库：`CycleCalculator` 实时计算经期天数、周期天数、预测偏差；`BaselineCyclePredictor` 按 `last.startDate + defaultCycleDays` 预测。预测器通过 `CyclePredictor` 接口抽象，后续接入自适应算法或端侧神经网络时新增实现即可，不要改动记录结构与页面。

## 构建与测试

本仓库独立构建（ADR-0016）：通过 Maven 构件依赖宿主发布的插件 SDK（版本见 gradle.properties 的 lifehubSdkVersion），无需检出宿主或其他插件仓库：

```powershell
.\gradlew.bat testDebugUnitTest      # 单元测试 + 包自检（dev-harness 校验 manifest 与页面 schema）
.\gradlew.bat :plugins:lunasprout-apk:assembleDebug
```

## 发布

- `manifest.version` 与 `apk/build.gradle.kts` 的 `versionName` 必须一致。
- 发布前提升 `versionCode`。
- 推送 `v*` 标签运行 `.github/workflows/release.yml`；需要 `LIFEHUB_KEYSTORE_BASE64`、`LIFEHUB_RELEASE_STORE_PASSWORD`、`LIFEHUB_RELEASE_KEY_ALIAS`、`LIFEHUB_RELEASE_KEY_PASSWORD`。
- 工作流自 ADR-0016 起独立构建，不再检出宿主；所需 Secrets 不变（四个签名 Secrets）。
- 索引仓库扫描 Release 后开 PR，合并后签名 `registry.json`。

## 约定与陷阱

- 日期一律 `yyyy-MM-dd` 字符串；不要引入时区换算。
- 修改页面时只改 `pages-v2/`，再运行宿主 `python tools/generate_v1_pages.py` 生成 `pages/`。
- 派生值不要落库；新增字段要兼容旧数据。
- AI 工具保持只读，且不返回 `note` 正文。
- 不要把宿主 Compose、市场或备份管理器引入插件模块。

## 提交格式

```text
[feat]: 新增经期记录编辑
[fix]: 修复跨月周期天数计算
[docs]: 更新数据字段说明
```
