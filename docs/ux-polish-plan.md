# 月芽交互与外观优化计划

> 状态：**已落地（2026-12-30）** — 迭代 A 全部核心项、迭代 B 周期趋势统计（B3）与日式植物水彩美术重绘已完成实现，并通过插件单测与宿主 Compose JVM 多视口/暗浅色无障碍渲染回归（`LunaSproutJvmVisualAndBehaviorTest` 6/6 PASS）。
> 范围：插件侧（纯 v2 单轨 `pages/*.json` + `LunaSproutPlugin.kt` + `art/` 水彩资产 + 单测）；宿主侧同步完成了暗色主题 `Section.backgroundAsset` 自适应底膜与 `PluginDatePickerField` 读屏语义修复。

## 1. 背景与目标

月芽当前功能完整度已经够用（一键打卡、月历、历史补录、设置、温馨提示、每日提醒、小组件、只读 AI 工具）。本计划针对**交互与外观**做一轮打磨，目标：

1. 降低"预测不准"带来的挫败与焦虑（预测区间 + 中性措辞）。
2. 让高频操作有反馈、可撤销、有上下文（日历点击、删除、编辑）。
3. 把隐私优先的定位显性化（本地存储说明、免责、清空数据）。
4. 满足无障碍底线（不只靠颜色、读屏语义、触控目标）。

## 2. 现状盘点（保持不变）

已经做对、不要再改的部分：

- 打卡带撤销：`startPeriod` / `endPeriod` 返回 `Refresh(undoLabel="撤销", undoAction=…)`。
- 日历点击有下一步：`selectDay` 带日期进入补录页。
- 实心＝已记录、虚线＝预计，与 Apple / Clue / Flo 的惯例一致。
- 列表行有编辑 / 删除（带确认框）、备注放在 `footer`。
- 空态文案、日期冲突校验、提醒默认关闭、小组件标记敏感数据。

## 3. 迭代 A：纯插件改动（零宿主改动）

### A1 预测区间 + 中性措辞

- **现状**：`BaselineCyclePredictor` 用 `last.startDate + defaultCycleDays` 推单日；`loadStatus` 文案为「距下次预计 N 天 / 预计今天开始 / 预计已推迟 N 天」；日历虚线带固定 `defaultPeriodDays` 天。
- **问题**：预测不准是用户换 App 的首要原因，72.1% 的人遇到过晚于预测且最易焦虑；"已推迟"读起来像警报。
- **做法**：
  1. 新增区间计算：取最近 6 次周期长度的最小 / 最大值（不足 6 次时回退「默认周期 ±1 天」），下次预计开始日 = `last.startDate + 平均周期`，区间 = `[预计 - (平均 - 最小), 预计 + (最大 - 平均)]`，且不早于今天。
  2. `loadStatus` hero 只放短句（「预计 3 天后」），label 写「预计 12月9日–11日 · 可能提前或推后」；"已推迟"改为「比预计晚 N 天」。
  3. 日历预计带用区间首尾（`rangeStart` / `rangeEnd` 落在区间两端），图例文案改为「预计（推算，可能提前或推后）」。
  4. 推迟时在 `loadTips` 首位插入一条说明：「比预计晚 N 天。周期长度会受作息、压力、体重等影响；如持续异常或伴随不适，建议咨询医生。」（tips 已是数据源驱动，可随状态变化）。
  5. AI 工具 `cycleStatusForAi` / `recentPeriodsForAi` 输出同步改用「预计 / 推算 / 估算」，不出现"推迟""异常"。
- **涉及**：`LunaSproutPlugin.kt`（`BaselineCyclePredictor`、`loadStatus`、`loadCalendar` / `marksFor`、`loadTips`、两个 AI 工具）、`LunaSproutPluginTest.kt`。
- **验收**：单测覆盖区间计算、不足 6 次回退、跨月、推迟文案；真机确认日历虚线带范围与图例。
- **待确认**：是否接受"引入最近 6 次周期波动"（偏离当前"纯 28 天基准"的定位）。

### A2 删除记录加撤销

- **现状**：`deleteRecord` 只返回 `Refresh(message = "已删除记录")`，只有前置确认框。
- **做法**：新增 `ACTION_RESTORE_RECORD` + `restoreRecord`（把被删记录 JSON 作为 `record` 参数传回，`storage.insert` 复原）；`deleteRecord` 返回 `Refresh(message, undoLabel="撤销", undoAction=Host(ACTION_RESTORE_RECORD, mapOf("record" to json)))`；确认框文案补一句"删除后可在提示中撤销"。
- **验收**：删除 → 撤销 → 记录与日历恢复；重复撤销 / id 已存在时返回 `Failure`；`MAX_ACTION_PARAMS` 与参数长度不超限。

### A3 日历点击给上下文 + 补录快捷填入

- **现状**：点任何一天都进空白补录页，只预填开始日、结束日留空。
- **做法**：
  1. `selectDay`：若该日期落在已有记录内 → `Navigate(PAGE_EDIT, editParams(record))`（直接编辑该记录）；否则维持现状预填开始日。
  2. 编辑页新增按钮「按默认经期天数填入结束日」→ 新增动作 `fill_default_end`，返回 `Navigate(PAGE_EDIT, 现有参数 + endDate = startDate + defaultPeriodDays - 1)`。
  3. 保存失败文案写清冲突对象（"与 11月28日–12月2日 的记录重叠"），并在编辑页顶部加 `banner tone=info` 静态说明"保存时会检查日期是否与已有记录重叠"。
- **风险**：需真机确认"同页 `Navigate` 带新参数"会重建输入（渲染器按 `pageId + initialParams` 记忆 `inputValues`）；若不行，改为给编辑页加一个轻量数据源 + `fieldValues` 回填。
- **不做**：实时冲突提示（数据源只在刷新时加载，输入变化不会自动刷新）。

### A4 设置页补三件事

- **做法**：
  1. 顶部 `banner tone=info`：「数据只保存在本机，无账号、无广告。」
  2. `text`：免责声明「本页面用于记录与推算，不用于诊断或治疗，也不能作为避孕依据。如有不适或疑虑，请遵医嘱。」
  3. 新增按钮「清空全部数据」→ 动作 `clear_all_data`，带 `confirm`（文案强调不可恢复，并说明"卸载插件同样会删除全部数据"）；清空后返回 `Navigate(PAGE_HOME)`。
- **验收**：单测覆盖清空（记录 / 设置 / 提醒三集合）与取消；真机确认二次确认与回到首页。

### A5 出生年份与体重

- **现状**：`CycleProfile.birthYear` / `weightKg` 只在 `saveProfile` 里校验与写入，预测、状态、提示都没有用到。
- **问题**：设置页收集了无用途的健康数据，与隐私优先定位冲突。
- **待确认**：从设置页移除（保留字段与存储兼容），还是保留并把 label 改为「出生年份（仅作记录，不参与预测）」。

### A6 主按钮内联反馈

- **做法**：存在进行中记录且开始日 == 今天时，`primaryAction` 改为 `label = "今天已记录 · 修改"`、`emphasis = SECONDARY`，动作指向编辑页；避免重复打卡，也让读屏用户知道当前可做什么。
- **依据**：M3 Snackbar 无障碍要求"自动消失的信息必须在触发处另有内联反馈"。

### A7 顶栏设置入口

- **现状**：「设置」按钮在右栏最底部。
- **做法**：`home.json` 的 `topBarActions` 增加 `{"icon": "settings", "contentDescription": "设置", "action": {"type": "host", "actionId": "com.lifehub.plugin.lunasprout.open_settings"}}`（顶栏支持 host 动作，会带当前值 Navigate 到设置页），移除右栏底部按钮。
- **依赖**：宿主 `settings` 图标（SDK 1.4.2 / `minHostVersion 12`，已满足）。

### A8 指标卡收敛 + 周期进度

- **做法**：hero 只放短数字，限定语放 label；tile 控制在 3 个以内；新增「周期第 N 天」tile；`PluginMetric.ratio` 画本周期进度（`(today - lastStart) / cycleDays`）。
- **依据**：200% 字号下 5 个 tile 会把日历挤出首屏；研究显示用户偏好线性时间线 + 百分比进度。

### A9 日历三重编码与读屏语义

- **做法**：
  1. 已记录 `PRIMARY + SOLID`、预计 `TERTIARY + DASHED`、排卵估算 `SECONDARY + DOT`（当前已记录与预计都是 `TERTIARY`，只靠实心 / 虚线区分）。
  2. 图例扩到 4 条（上限 4）：已记录经期（实心）、预计经期（虚线 · 推算）、排卵期（点 · 估算）、无标记＝日常。
  3. `dayLabel` 写成完整句，顺序固定「日期 → 星期 → 状态 → 今天」：「12月3日 周四，经期第2天（已记录）」「12月9日 周三，预计经期（推算，可能提前或推后）」。
- **依据**：WCAG 1.4.1（颜色不能是唯一区分手段）；动态取色下 primary / secondary / tertiary 色相可能接近；Compose 语义要求描述唯一且传达目的。

### A10 首次使用引导

- **做法**：无记录时 `loadTips` 返回一条引导「记录 2–3 个周期后会给出预计日期」，避免把"还没有记录"误读成"预测坏了"。

### A11 文案巡检

- 统一用「预计 / 推算 / 估算」；剔除「推迟」「异常」「偏差过大」；提示文案不含感叹号、不用风险警告语气；去性别化用词巡检（当前基本中性）。

## 4. 迭代 B（中等成本）

| # | 项 | 做法 |
|---|---|---|
| B1 | 历史列表分组与折叠 | `toDataItem` 加 `groupTitle`（按月）、进行中加 `badge`；`recordList` 设 `collapsedCount` 默认显示 5 条 |
| B2 | 提醒文案自定义 + 预览 | 设置页加 `input`（通知文案）+ 示例 `banner`；`buildReminderNotification` 用自定义文案；提醒内容仍由宿主发送 |
| B3 | 统计页 | 新数据源 `lunasprout_stats` + `barChart`：最近 6 次周期长度 / 经期长度，附平均 / 最短 / 最长与一句「21–35 天都属常见范围」；**不做**规律性评分或正常 / 异常判定 |
| B4 | 温馨提示呈现 | 现在用 `recordList` 渲染 1–2 行；单条可改 `banner tone=info`，多条用 `cardList`；emoji 可换成中性符号（calm design 取向，风格取舍待定） |

## 5. 宿主改造项（不在本仓库）

1. **通知锁屏可见性**：`PluginScheduledNotification` 只有 `title / body / notificationId`，无法设 `VISIBILITY_PRIVATE`；经期提醒在锁屏明文是典型泄漏面。建议增加可见性字段并在宿主侧设置公开版本。
2. **记录导出**：schema 没有导出动作（只有 `ExportImage` 导出图片）；就医场景价值高，建议宿主提供导出到文件的能力。
3. **隐藏字段**：`when` 只能引用页面声明的输入 id，没有隐藏字段，导致"仅编辑态显示删除按钮"这类需求无法表达。

## 6. 明确不做（附理由）

| 不做 | 理由 |
|---|---|
| 周期环 / 圆形循环视图 | 研究证据偏向线性时间线；圆环无法表达周期长短差异，也不便与日历对齐 |
| 症状 / 流量 / 情绪 / 疼痛多维记录 | 没有配套统计页就兑现不了价值，且扩大数据模型与隐私面 |
| 「经期推迟」提醒 | 高度焦虑风险 |
| 规律性评分 / 正常异常判定 | 不规律是常态，只有约 13% 的周期是 28 天 |
| 「易孕窗口 / 安全期」表述 | 会被当作避孕依据；排卵预测准确率极低 |
| 内置勿扰时段、长按手势 | 与系统勿扰冲突；手势对读屏与运动障碍用户不友好 |

## 7. 实施状态与验证记录

- **已落地项**：A1（预测区间与温和文案）、A2（删除撤销恢复）、A3（点已有记录直达编辑 + 一键按默认经期填结束日 + 冲突提示）、A4（隐私说明横幅 + 免责 + 二次确认清空全部数据）、A6（当日打卡内联反馈）、A7（顶栏设置入口）、A8（指标卡收敛 + 周期进度条）、A9（日历三态编码含排卵圆点与完整读屏语义）、A10（首次使用引导）、A11（文案温和化巡检）、B3（近 6 期周期趋势图 `lunasprout_stats`），并新增全套日式植物水彩美术资产（`icon.png`、`phase_*.webp`、`record_*.webp`、`tips_bg.webp`）。
- **单测与构建**：`.\gradlew.bat testDebugUnitTest :plugins:lunasprout-apk:assembleDebug --no-daemon --max-workers=1`（含 `LunaSproutFixtureExportTest` 导出多场景快照）。
- **宿主 JVM 像素与无障碍回归**：`.\gradlew.bat :app:testDebugUnitTest --tests "com.lifehub.app.render.LunaSproutJvmVisualAndBehaviorTest"`（覆盖手机浅/深色、平板横屏、进行中态、编辑快捷填入、设置清空确认，0 Error）。
- **待后续按需迭代**：第 5 节宿主改造项（锁屏通知 `VISIBILITY_PRIVATE`、记录文件导出、隐藏条件字段）与 B2（提醒文案自定义）。

## 9. 调研依据与来源

- 预测与焦虑：[Monitoring Menses (NCBI)](https://www.ncbi.nlm.nih.gov/books/NBK565608/)、[A survey of women's experiences of using period tracker applications (2022)](https://journals.sagepub.com/doi/full/10.1177/17455057221095246)、["It became a self-fulfilling prophecy" (DIS 2026)](https://dl.acm.org/doi/10.1145/3800645.3812954)
- 周期长度实证：[Real-world menstrual cycle characteristics of 600,000+ cycles (npj Digital Medicine 2019)](https://www.nature.com/articles/s41746-019-0152-7.pdf)、[The messiness of the menstruator (JAMIA 2021)](https://pmc.ncbi.nlm.nih.gov/articles/PMC8757321/)、[Period tracker applications: what information are they giving? (2021)](https://journals.sagepub.com/doi/full/10.1177/17455065211049905)
- 交互模式：[Reimagining the cycle (Frontiers 2023)](https://www.frontiersin.org/journals/computer-science/articles/10.3389/fcomp.2023.1166210/full)、[Functional Design Requirements (CHI 2024)](https://dl.acm.org/doi/10.1145/3613904.3642282)、[Rethinking Menstrual Trackers (CHI 2022)](https://anupriyatuli.github.io/publications/2022_CHI.pdf)、[Designing a calm period tracker – TeenCycle](https://teencycle.com/journal/calm-period-tracker-design)
- 竞品：[Apple Cycle Tracking](https://support.apple.com/en-us/120356)、[Clue 颜色与符号说明](https://support.helloclue.com/hc/en-us/articles/39305317739037-What-do-the-different-colors-and-symbols-in-the-Cycle-and-Calendar-View-mean)、[Flo 记录经期起止](https://help.flo.health/hc/en-us/articles/360015313191-How-do-I-log-the-start-end-of-my-period-or-edit-an-already-logged-one-)、[Clue 性别化语言策略](https://helloclue.com/articles/culture/accessibility-gendered-language-at-clue)
- 隐私与免责：[Hush — Private Period Tracker](https://apps.apple.com/af/app/hush-private-period-tracker/id6770386399)、[Luna 隐私政策](https://www.trackluna.com/privacy-policy)、[OWASP MASWE-0037 通知敏感数据暴露](https://mas.owasp.org/MASWE/MASVS-PLATFORM/MASWE-0037/)、[Android 通知设计指南](https://developer.android.google.cn/design/ui/mobile/guides/home-screen/notifications?hl=zh-cn)
- 外观与无障碍：[M3 Color roles](https://m3.material.io/styles/color/roles)、[M3 Supporting pane](https://m3.material.io/foundations/layout/canonical-examples/supporting-pane)、[M3 Snackbar guidelines](https://m3.material.io/components/snackbar/guidelines)、[WCAG 1.4.1 Use of Color](https://www.w3.org/WAI/WCAG22/Understanding/use-of-color.html)、[WCAG 1.4.11 Non-text Contrast](https://www.w3.org/WAI/WCAG22/Understanding/non-text-contrast.html)、[Android 无障碍设计指南](https://developer.android.google.cn/design/ui/mobile/guides/foundations/accessibility?hl=zh-cn)、[Compose 无障碍：语义](https://developer.android.com/develop/ui/compose/accessibility/semantics)、[NN/g Error-Message Guidelines](https://www.nngroup.com/articles/error-message-guidelines/)
- 就医提示口径：[NHS Irregular periods](https://www.nhs.uk/symptoms/irregular-periods/)
