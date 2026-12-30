# AGENTS.md — 月芽插件

阅读顺序：本文件 → `README.md` → `CLAUDE.md` → 宿主 [AGENTS.md](https://github.com/moke2585/lifehub/blob/main/AGENTS.md)。本仓库只描述插件侧规则，宿主通用规则以宿主仓库为准。

## 仓库定位

LifeHub 第一方经期记录插件，以独立 headless APK 分发。宿主渲染页面，插件通过 `ContentProvider` 提供 manifest、页面、action、data 与备份。插件 ID `com.lifehub.plugin.lunasprout`，Provider authority `com.lifehub.plugin.lunasprout.provider`。

## 修改原则

- 最小改动；每个任务只触碰完成它所需的代码。
- 新增或修改的代码写中文注释，解释「为什么」而不是复述代码。
- 不在插件模块引入宿主 Compose、市场、备份管理器或 Android UI 组件。
- 页面统一采用纯 v2 单轨，直接编辑 `pages/*.json`（`schemaVersion: 2`）。
- 派生值（经期天数、周期天数、下次预计、预测偏差）一律实时计算，不落库；新增字段要兼容旧数据。
- 预测逻辑通过 `CyclePredictor` 接口扩展；接入自适应算法或端侧神经网络时新增实现，不要改动记录结构与页面。
- AI 工具保持只读，且不返回 `note` 正文。

## 协议与 schema

- 页面 schema：页面由 JSON 声明，采用纯 v2 单轨（`pages/*.json`）。
- 插件协议：manifest、`page`、`action`、`data`、`ai_tool`、`export_backup`、`import_backup`；provider 响应的 JSON 不得超过 512 KiB。
- 数据 schema：`dataSchemaVersion` 变更时必须同时更新 manifest 与 `LunaSproutApkStorage.DATA_SCHEMA_VERSION`，并说明迁移方式。
- 修改插件协议、页面 schema、数据 schema 或备份格式时，必须同步更新 `README.md`、`CLAUDE.md` 与本文件。

## 安全与隐私

- 不提交 keystore、口令、token 或任何签名材料；签名只通过 GitHub Secrets 或本机 Gradle 属性注入。
- 数据只保存在插件自有 SQLite 中，不发起网络请求。
- 不在日志或错误文案中输出备注正文（可能包含健康细节）。
- 修改 provider 的调用方校验时，必须说明影响并补测试。

## 验证

```powershell
.\gradlew.bat testDebugUnitTest      # 单元测试 + 包自检 + 导出多场景 Fixture
.\gradlew.bat :plugins:lunasprout-apk:assembleDebug
```

涉及页面布局、水彩美术资源（须守 `PluginArtLimits`）或主题对比度改动时，同步在宿主仓库运行 `.\gradlew.bat :app:testDebugUnitTest --tests "com.lifehub.app.render.LunaSproutJvmVisualAndBehaviorTest"` 完成手机/平板与浅/深色无头视觉及无障碍回归；涉及数据写入、备份导入导出、provider 调用方校验的改动，需要在真机上验证对应路径。

## Git 提交

- 一个提交一件事，标题写清做了什么。
- 格式：`[type]: 内容`，type 使用 `feat` / `fix` / `docs` / `test` / `refactor` / `release`。
- 不要使用「update」「修改」「fix bug」这类标题。
- 宿主、ledger、memo、travel、lunasprout、index 各自独立仓库，不跨仓库混提交。
