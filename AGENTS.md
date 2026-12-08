# Eta Flat 项目交接与开发规范

本文件供后续新开对话的 AI Agent 与开发者快速接手 **Eta Flat** 仓库，避免重复踩坑或遗漏本机环境约定。

---

## 1. 项目定位与 Git 工作流

- **项目说明**：基于 `Mangi-11/Eta`（`v4.0.0`）持续演进（当前 `v4.2.1`）的极简扁平 UI、聊天背景自定义、原生富格式渲染、轻量 QuickJS-NG 插件底座与实时任务清单客户端（桌面显示名 `Eta Flat`）。仓库仅托管源码与 `update.json` / `CHANGELOG.md`，不提交或上传编译产物 APK，发布包统一走双网盘。
- **活跃主开发分支**：`feat/chat-flat-rich-ui`（远端默认分支）。
- **远端仓库布局**：
  - `origin`：`https://github.com/ZhengNan-dev/eta-flat.git`（Eta Flat 公开衍生仓库，所有新增功能提交与推送均指向此处）
  - `upstream`：`https://github.com/Mangi-11/Eta.git`（上游原作者仓库，可按需 `git fetch upstream` 同步原版修复）
- **敏感文件安全红线**：
  - 根目录 `eta-personal-release.jks`、`keystore.properties`、`local.properties` 已由 `.gitignore` 严格忽略。
  - **严禁**强制 `git add -f`、将密钥内容写入任何源码/日志/Markdown，或推送至任何远端。

---

## 2. 构建环境与常用命令（Windows PowerShell）

执行 Gradle 或原生构建前，请按本机实际工具链位置配置对应环境变量（若使用本地代理拉取依赖，可自行配置 `HTTP_PROXY` / `HTTPS_PROXY`）：

```powershell
Set-Location '<path-to-repo>'
$env:JAVA_HOME = '<path-to-jdk-25>'
$env:GRADLE_USER_HOME = '<path-to-gradle-home>' # 若需指定自定义 Gradle 缓存目录
$env:ANDROID_HOME = '<path-to-android-sdk>'     # 或在未追踪的 local.properties 中设置 sdk.dir
$env:ANDROID_NDK_HOME = '<path-to-android-ndk-r27c>' # 仅重编 libeta_quickjs.so 时需要
```

- **Gradle 构建产物命令**：
  - **主力机共存正式版（推荐，约 10.3 MB）**：
    `.\gradlew.bat :app:assembleCoexist`
    输出 `app\build\outputs\apk\coexist\Eta-v4.1.0-coexist.apk`（包名 `io.github.mangi.eta.coexist`，桌面名 `Eta Flat`，自动读取本地 `keystore.properties` 签名或 `ETA_RELEASE_*` 环境变量，开启 R8 混淆与资源裁剪，仅保留 `arm64-v8a`）。
  - **主线包名正式版**：
    `.\gradlew.bat :app:assembleRelease`
    输出 `app\build\outputs\apk\release\Eta-v4.1.0.apk`（包名 `io.github.mangi.eta`，若本地无 `keystore.properties` 且未设 `ETA_RELEASE_*` 环境变量则自动回退 `debug` 签名）。
  - **Debug 调试版**：
    `.\gradlew.bat :app:assembleDebug`（包名 `io.github.mangi.eta.dev`，桌面名 `Eta Dev`，未开启 R8 压缩）。
- **原生 QuickJS-NG 引擎重编（可选）**：
  - `libeta_quickjs.so` 由上游 `quickjs-ng`（commit `6ec23107805f2bec02cd06d70eceee037c6095b9`）与 `scripts/native/quickjs/eta_quickjs_jni.c` 编译而成，已预先内置于 `app/src/main/jniLibs/arm64-v8a/libeta_quickjs.so`。如需重新编译，可拉取对应源码后通过 `-NdkPath` / `-QuickJsDir` 参数调用 `scripts/build-quickjs-native.ps1`。
- **定向单元测试命令（推荐验收基线）**：
  ```powershell
  .\gradlew.bat :app:testDebugUnitTest `
    --tests "io.github.mangi.eta.ui.*" `
    --tests "io.github.mangi.eta.data.model.ChatBackgroundSettingsTest" `
    --tests "io.github.mangi.eta.data.db.EtaDatabaseMigrationTest" `
    --tests "io.github.mangi.eta.agent.plugin.*" `
    --tests "io.github.mangi.eta.agent.tasklist.*" `
    --tests "io.github.mangi.eta.agent.model.AgentPromptBuilderTest" `
    --tests "io.github.mangi.eta.agent.virtualdisplay.CanvasRoutingPolicyTest"
  ```
  > 注：Windows 宿主机直接跑无过滤全量 `:app:testDebugUnitTest` 时，部分依赖 Linux POSIX 权限、root shell、符号链接或本地终端的测试用例会因宿主机系统差异失败。汇报测试结果时须如实说明测试范围。
- **Git 推送鉴权提示**：若在 Windows 下遇到 Git Credential Manager 多账号交互阻塞，可临时设置 `$env:GCM_INTERACTIVE='never'`、`$env:GIT_TERMINAL_PROMPT='0'` 并通过 `git -c credential.username=<your-github-username> push origin feat/chat-flat-rich-ui` 指定凭据账号。

---

## 3. 魔改核心代码地图（相对 `app/src/main/kotlin/io/github/mangi/eta/`）

### 3.1 扁平极简主界面与交互
- 壳层与样式切换：`ui/components/chat/shell/ChatShellStyle.kt`、`FlatChatChrome.kt`、`FlatAttachmentPopup.kt`
- 对话主体、胶囊输入框与无缝卡片：`ui/components/chat/AgentChatBody.kt`、`AgentChatInputBar.kt`、`ChatMessageItem.kt`、`AgentWorkProcess.kt`
- 侧边栏（Grok 极简停靠栏）：`ui/components/pane/ConversationPanePanel.kt`、`FlatConversationPaneComponents.kt`
- 可搜索扁平设置页：`ui/screens/settings/SettingsScreen.kt`、`FlatSettingsComponents.kt`

### 3.2 自定义聊天背景与消息底衬
- 配置模型与存储：`data/model/AppearanceSettings.kt`、`data/datastore/SettingsDataStore.kt`
- 渲染层、渐变预设与图片储存：`ui/components/chat/shell/ChatBackgroundLayer.kt`、`ChatBackgroundPresets.kt`、`ChatBackgroundStorage.kt`
- 设置界面区块：`ui/screens/settings/ChatBackgroundSettingsSection.kt`

### 3.3 富格式 Markdown 渲染引擎
- 解析入口与模型桥接：`ui/markdown/MarkdownModel.kt`、`MarkdownDocumentBuilder.kt`、`MarkdownContent.kt`
- 富格式解析与交互状态：`ui/markdown/rich/RichBlockModels.kt`、`RichBlockParser.kt`、`RichMarkdownInteraction.kt`
- 原生图表：`ui/markdown/rich/EtaLineChart.kt`、`EtaBarChart.kt`、`EtaDonutChart.kt`
- 离线 Mermaid：`ui/markdown/rich/MermaidPreviewCard.kt`、`MermaidFullscreenDialog.kt`（资源：`app/src/main/assets/mermaid/mermaid.min.js`、`mermaid_preview.html`）
- 图集与网络图管线：`ui/markdown/rich/EtaImageGridCard.kt`、`ui/components/chat/ChatNetworkImageLoader.kt`、`ui/components/ChatImageViewer.kt`
- 静态任务卡 / 交互表单 / 可编辑文档 / 代码高亮：`ui/markdown/rich/EtaTaskStatusCard.kt`、`EtaInteractiveUiCard.kt`、`EtaDocumentCard.kt`、`EtaDocumentEditorDialog.kt`、`CodeSyntaxHighlighter.kt`
- 模型系统提示词约定：`agent/model/AgentPromptBuilder.kt`

### 3.4 Agent 实时任务清单与底部进度条
- 工具目录、快照与执行器：`agent/tasklist/AgentTaskListToolCatalog.kt`、`TaskListSnapshot.kt`、`TaskListToolExecutor.kt`
- 工具接入与 IPC：`agent/tool/AgentLocalTools.kt`、`agent/runtime/ipc/AgentRuntimeWire.kt`
- 底部可折叠进度条、工作过程归档与去重：`ui/components/chat/LiveTaskProgressBar.kt`、`ArchivedTaskListWorkRow.kt`、`AgentWorkSteps.kt`

### 3.5 共存变体、签名与清单隔离
- 构建配置：`app/build.gradle.kts`
- 共存桌面名称（`Eta Flat`）：`app/src/coexist/res/values/strings.xml`、`values-b+zh+Hans/strings.xml`、`values-b+zh+Hant/strings.xml`
- 动态权限/Provider 与虚拟屏自包名兼容：`app/src/main/AndroidManifest.xml`、`agent/virtualdisplay/CanvasRoutingPolicy.kt`

### 3.6 QuickJS-NG 插件底座、划选追问与消息时间（v4.1.0）
- 原生 JS 沙盒与桥接：`scripts/native/quickjs/eta_quickjs_jni.c`、`scripts/build-quickjs-native.ps1`、`agent/plugin/js/`
- 插件包模型、管理、确认安装与工具目录：`agent/plugin/model/`、`agent/plugin/runtime/`、`agent/plugin/tool/`、`app/src/main/assets/builtin_skills/plugin-builder/SKILL.md`
- 插件界面与状态：`ui/screens/plugins/`、`ui/components/plugin/`、`ui/state/AgentPluginsStore.kt`
- 两步划选“引用追问”与统一消息操作面板：`ui/components/chat/ChatMessageFormatting.kt`、`ChatMessageActionSheet.kt`、`ChatMessageItem.kt`、`AgentChatInputBar.kt`
- 消息时间开关与数据库升级：`data/db/EtaDatabase.kt`（`v31 → v32` 新增 `created_at`）、`data/model/AppearanceSettings.kt`、`ui/screens/settings/AppearanceSettingsScreen.kt`

---

## 4. 设计底线与已知踩坑红线

1. **扁平模式性能优化**：`ChatShellMode.FlatMinimal` 必须保持跳过 `rememberGlassBackdrop` 与毛玻璃离屏采样的路径（见 `AgentChatBody.kt`），禁止无意引入全屏高频重绘。
2. **绘制期零分配与防重绘**：`Canvas` / `drawBehind` 内禁止每帧新建 `Path`、`Stroke` 等对象，须通过 `remember` + `.rewind()` 复用；列表/网格/表单控件须维持 `@Immutable` 数据模型与稳定 `key(...)`。
3. **输入框稳定性**：保持 `AgentChatInputBar` 中 `BasicTextField` 所在 `Layout` 结构稳定，避免状态切换时拆重建焦点导致点击无法弹出软键盘。
4. **壁纸兼容与审美约束**：新增或改动卡片背景时，须同时兼容纯色背景、渐变预设与自定义壁纸，避免突兀色块；背景模糊度与卡片透明度维持无极滑动调节。
5. **侧边栏布局约定**：保留 Grok 风格精简底部栏（搜索 / 权限 / 设置），新建对话入口收口在右上角顶栏，不恢复侧边栏冗余蓝色新建按钮。
6. **主线包名兼容与测试红线**：不要修改 `core/ModuleConfig.kt` 中的 `ETA_PACKAGE`（`AssistantBindingTest` 硬断言主线包名）；`AndroidManifest.xml` 新增权限或 `Provider` `authorities` 必须使用 `${applicationId}` 前缀，确保 `coexist` 与原版互不冲突。
7. **包体体积红线**：打 Release / Coexist 包必须维持 R8 压缩裁剪、`abiFilters += "arm64-v8a"` 与三语资源过滤（`en` / `b+zh+Hans` / `b+zh+Hant`），同时保留 `assets/mermaid/` 离线引擎完整可用。
