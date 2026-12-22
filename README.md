# 月芽（LunaSprout）

LifeHub 第一方经期记录插件，以独立 headless APK 分发。宿主渲染页面，插件通过 `ContentProvider` 提供 manifest、页面、action、data 与备份。

- 插件 ID / APK 包名：`com.lifehub.plugin.lunasprout`
- Provider authority：`com.lifehub.plugin.lunasprout.provider`
- 版本 1.2.1（versionCode 4），数据 schema 1
- 页面 3，action 12
- 能力：`ui.action`、`storage.private`、`notification.schedule`
- APK 协议 v1（内联，不使用分片）

## 功能

- **一键打卡**：无进行中记录时显示「经期来了」，有进行中记录时显示「经期结束了」，均带撤销。
- **28 天基准预测**：按最近一次经期开始日 + 默认周期推算下次预计开始与结束日，状态卡显示倒计时、经期第几天或推迟天数。
- **历史补录与纠错**：补录、编辑、删除记录，日期重叠与非法区间会被拦截，修改后相邻周期实时重算。
- **月历 + 列表**：月历用实心色带标记已记录经期、虚线色带标记预计经期；列表展示起止日期、持续天数、周期天数与预测偏差。
- **温馨提示**：首页按当前阶段（经期 / 经前 7 天内 / 排卵期估算 / 日常）从素材库随机展示 1–2 条短提示，每次打开页面都可能不同；每条都带「请遵医嘱」，只做一般生活提醒，不构成诊断或治疗意见。
- **每日提醒**：设置页可开关提醒、选择时间（M3 表盘）与提醒内容（经前与经期 / 每天），修改即时生效；到点由宿主唤醒本插件生成提醒并由宿主发送通知，插件进程不常驻。
- **设置**：首页右上角齿轮进入设置页，可调整默认周期天数（15–60）、默认经期天数（1–15）、可选的出生年份与体重。
- **首页小组件**：状态摘要，标记为敏感数据，宿主提供隐藏开关。
- **只读 AI 工具**：`get_cycle_status` 与 `list_recent_periods`，只返回日期与天数，不返回备注正文。
- **备份**：三个集合纳入宿主统一快照备份。

## 数据

| 集合 | 内容 |
|---|---|
| `cycle_profile` | 个人设置，单条记录，id 固定为 `default` |
| `cycle_records` | 经期记录流水，每次经期一条 |
| `cycle_reminder` | 提醒设置，单条记录，id 固定为 `default` |

`cycle_records` 的字段：`id`、`startDate`、`endDate`（进行中为 null）、`predictedStartDate`、`predictionSource`（baseline / adaptive / nn）、`predictionCycleDays`、`note`、`createdAt`、`updatedAt`。日期一律 `yyyy-MM-dd` 字符串，避免时区漂移。

派生值（实际经期天数、实际周期天数、下次预计、预测偏差）一律实时计算，不落库，避免历史数据漂移。预测器通过 `CyclePredictor` 接口抽象，当前只有 28 天基准实现，后续接入自适应算法或端侧神经网络时只需新增实现并按 `predictionSource` 选择。

## 构建与测试

本仓库独立构建（ADR-0016）：通过 Maven 构件依赖宿主发布的插件 SDK（版本见 gradle.properties 的 lifehubSdkVersion），无需检出宿主或其他插件仓库：

```powershell
.\gradlew.bat testDebugUnitTest      # 单元测试 + 包自检（dev-harness 校验 manifest 与页面 schema）
.\gradlew.bat :plugins:lunasprout-apk:assembleDebug
```

产物：`apk/build/outputs/apk/debug/lunasprout-apk-debug.apk`。

## 发布

- `manifest.version` 与 `apk/build.gradle.kts` 的 `versionName` 必须一致。
- 发布前提升 `versionCode`。
- 推送 `v*` 标签运行 `.github/workflows/release.yml`；需要 `LIFEHUB_KEYSTORE_BASE64`、`LIFEHUB_RELEASE_STORE_PASSWORD`、`LIFEHUB_RELEASE_KEY_ALIAS`、`LIFEHUB_RELEASE_KEY_PASSWORD`。
- 工作流自 ADR-0016 起独立构建，不再检出宿主；所需 Secrets 不变（四个签名 Secrets）。
- 索引扫描 PR 合并后签名 `registry.json`。

## 隐私

- 数据只保存在插件自有 SQLite 中，不发起任何网络请求。
- AI 工具为只读，且不返回备注正文；是否授权由用户在宿主「AI 设置」中决定（默认拒绝）。
- 备注可能包含健康细节，请勿在日志或错误文案中输出。
