# 贡献指南

## 环境

- JDK 17+（推荐与宿主一致的 JBR 21）
- Android SDK（compileSdk 36）
- 本仓库独立构建（ADR-0016）：通过 Maven 构件依赖宿主发布的插件 SDK（`plugin-api`、`plugin-runtime`、`plugin-testing`、`dev-harness`），无需检出宿主仓库

## 构建与测试

```powershell
.\gradlew.bat testDebugUnitTest      # 单元测试 + 包自检（dev-harness 校验 manifest 与页面 schema）
.\gradlew.bat :plugins:lunasprout-apk:assembleDebug
```

产物在 `apk/build/outputs/apk/debug/lunasprout-apk-debug.apk`。安装到真机后，用宿主 debug 版启用插件并验证。

## 页面

只编辑 `src/main/assets/plugins/com.lifehub.plugin.lunasprout/pages-v2/*.json`，然后在宿主仓库运行：

```powershell
python tools/generate_v1_pages.py
python tools/generate_v1_pages.py --check
```

`pages/` 是生成物，不要手工编辑。

## 版本

- `manifest.version` 与 `apk/build.gradle.kts` 的 `versionName` 必须一致。
- 发布前提升 `versionCode`。
- 修改数据结构时同步提升 `dataSchemaVersion`（manifest 与 `LunaSproutApkStorage`）。

## 发布

- 推送 `v*` 标签运行 `.github/workflows/release.yml`，需要 `LIFEHUB_KEYSTORE_BASE64`、`LIFEHUB_RELEASE_STORE_PASSWORD`、`LIFEHUB_RELEASE_KEY_ALIAS`、`LIFEHUB_RELEASE_KEY_PASSWORD`。
- 工作流自 ADR-0016 起独立构建，不再检出宿主；所需 Secrets 不变（四个签名 Secrets）。
- 索引仓库的扫描 PR 合并后签名 `registry.json`。

## 提交格式

```text
[feat]: 新增经期记录编辑
[fix]: 修复跨月周期天数计算
[docs]: 更新数据字段说明
```
