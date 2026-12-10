# 贡献指南

## 环境

- JDK 17+（推荐与宿主一致的 JBR 21）
- Android SDK（compileSdk 36）
- 本仓库必须与 `lifehub` 仓库同级，依赖宿主构建里的 `:plugin-api`、`:plugin-runtime`、`:plugin-testing`

## 构建与测试

```powershell
cd ..\lifehub
.\gradlew.bat :plugins:lunasprout:testDebugUnitTest
.\gradlew.bat :dev-harness:validatePlugins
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
- 工作流默认检出宿主 `develop`（需包含 `:plugins:lunasprout` 接入）；宿主合并到 `main` 后可把默认 ref 改为 `main`。
- 索引仓库的扫描 PR 合并后签名 `registry.json`。

## 提交格式

```text
[feat]: 新增经期记录编辑
[fix]: 修复跨月周期天数计算
[docs]: 更新数据字段说明
```
