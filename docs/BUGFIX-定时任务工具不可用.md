# Eta 定时任务工具不可用 — 缺陷报告

**基线**：Eta Flat v4.1.0（基于上游 Eta v4.0.0），commit `8fe15176`
**报告日期**：2026-12-06
**影响版本**：v4.0.0 起（含 v4.1.0）

---

## 一、缺陷 1：`ModelConfig.terminalTools` 默认值与 `Prefs` 默认值矛盾

### 位置

`app/src/main/kotlin/io/github/mangi/eta/agent/model/provider/AgentModelClient.kt:382`

### 现象

定时任务中模型调用 `terminal` / `run_command`，收到：

```json
{"ok":false,"code":"AUTOMATION_ACTION_UNAVAILABLE",
 "message":"自动任务暂不支持创建其他任务或操作主屏；需要独立虚拟屏执行环境"}
```

工具确实在工具列表里、也确实被调用了，但执行前被拒。

### 根因

同一个开关在两处定义了不同的默认值：

| 位置 | 键/字段 | 默认值 |
|---|---|---|
| `config/Prefs.kt:61` | `AGENT_TERMINAL_TOOLS to ...` | `true` |
| `agent/model/provider/AgentModelClient.kt:382` | `val terminalTools: Boolean = ...` | **`false`** ← 矛盾 |

`RuntimeConfigRepository.buildRuntimeConfig()` 构造 `ModelConfig` 时**没有传 `terminalTools`**（第 298–333 行，参数列表里只有 `providerId`/`baseUrl`/`model`/`systemPrompt` 等，`terminalTools`、`browserTools`、`deviceDirectTools` 三个本地工具开关全部缺席），因此该字段取 data class 默认值 `false`。定时任务走的正是这条路径。

对照同级的其它开关，默认值都是一致的：

```kotlin
val terminalTools: Boolean = false,      // ← 唯一与 Prefs 不一致的
val browserTools: Boolean = true,        // 与 Prefs 一致
val deviceDirectTools: Boolean = true,   // 与 Prefs 一致
```

由于 `buildRuntimeConfig` 对这三个字段都不传值，`browserTools` / `deviceDirectTools` 因为 data class 默认值恰好等于 Prefs 默认值而**没有暴露问题**，只有 `terminalTools` 因为默认值是 `false` 而出错。

### 修复

```diff
--- a/app/src/main/kotlin/io/github/mangi/eta/agent/model/provider/AgentModelClient.kt
+++ b/app/src/main/kotlin/io/github/mangi/eta/agent/model/provider/AgentModelClient.kt
@@ -379,7 +379,7 @@ internal object AgentModelClient {
         val vertexProject: String = "",
         val vertexLocation: String = GeminiProviderSetting.DEFAULT_VERTEX_LOCATION,
         val hostedWebSearchEnabled: Boolean = false,
-        val terminalTools: Boolean = false,
+        val terminalTools: Boolean = true,
         val browserTools: Boolean = true,
         val deviceDirectTools: Boolean = true,
         val deviceSensitiveReadTools: Boolean = false,
```

只影响「用户从未设置过该开关」的情况；显式设置过时仍以设置为准，开关功能不受影响。

---

## 二、缺陷 2：定时任务预设把 `terminalTools` 写死为 `false`

### 位置

`app/src/main/kotlin/io/github/mangi/eta/data/model/ScheduledTaskModels.kt`（`ScheduledTaskPresetCatalog.all`）

### 现象

用户从预设创建定时任务后，即使全局开关是 `true`，任务内仍然没有终端工具，且在编辑器里找不到明显提示。

### 根因

4 个内置预设中有 3 个把 `terminalTools` 写死为 `false`：

| 预设 id | browserTools | terminalTools | mcpTools | guiTools |
|---|---|---|---|---|
| `evening_briefing` | true | **false** | false | false |
| `morning_digest` | true | **false** | true | false |
| `web_watcher` | true | **false** | false | false |
| `weekly_review` | false | true | false | false |

运行时 `ScheduledTaskRunner.applyTaskPolicyToModelConfig()` 用 `&&` 取交集：

```kotlin
terminalTools = globalTerminalTools && task.capabilities.terminalTools,
```

全局 `true` 与预设 `false` 相交结果为 `false`，任务内终端工具被静默关闭。

### 建议

这不是崩溃级 bug，但存在两个体验问题：

1. **默认收紧不合理**：简报类任务同样可能需要执行命令（例如调用本地脚本取数据）。建议默认 `terminalTools = true`，由用户按需关闭。
2. **缺少可见提示**：任务创建后界面上没有「本任务已禁用终端工具」的明显标识，用户难以察觉为何工具不生效。建议在任务详情页展示实际生效的能力矩阵（全局 ∩ 任务）。

---

## 三、缺陷 3（已在上游修复，仅记录）：`beforeToolExecution` 误拦终端工具

### 历史情况

在 **v3.3.x** 时代，`AgentRuntimeRunExecutor.beforeToolExecution` 曾把纯后台的 shell 能力与「操作主屏」归为同一类拒绝条件：

```kotlin
if (AgentTaskScheduler.isRegistered(request.runId) &&
    (toolName in AgentTaskTools.names || toolName in setOf("terminal", "run_command") ||
     (!session.mainScreenFallbackApproved.get() && (...requiresAccessibility...)))) {
    ToolExecutionDecision.Reject("AUTOMATION_ACTION_UNAVAILABLE", "...")
}
```

`terminal` / `run_command` 不在 `VirtualScreenRoutingPolicy` 的 `uiTools` / `unavailableTools` / `coordinateTools` / `nodeTools` 任一集合内，既不需要无障碍也不需要虚拟屏，属于分类错误。

### 当前状态

**v4.0.0 / v4.1.0 已重构移除该逻辑**。当前 `beforeToolExecution` 只做两件事：

```kotlin
beforeToolExecution = { toolName ->
    val requiresAccessibility = AgentToolRequirements.requiresAccessibility(toolName)
    if (!requiresAccessibility &&
        !AgentOverlayVisibilityPolicy.requiresEntrySurfaceDismissal(toolName)) {
        ToolExecutionDecision.Allow
    } else {
        // 仅检查无障碍服务可用性与入口窗口关闭状态
    }
}
```

`AUTOMATION_ACTION_UNAVAILABLE`、`AgentTaskTools.names`、`setOf("terminal", "run_command")` 三个符号在全仓 `app/src/main` 内已无引用。

**结论：无需修复，此节仅供版本追溯。**

---

## 四、附：GUI 工具被拦（非代码缺陷，配置问题）

排查过程中另遇到定时任务无法操作界面、报 `ACCESSIBILITY_PROTECTION_UNAVAILABLE`。

**根因**：设备上 Eta 无障碍服务未启用。

`AgentAccessibilityKeeper.ensureAvailable()` 的判定顺序：

```kotlin
if (serviceAvailable()) return available          // 服务已连上 → 直接放行
if (!protectionAvailable() || !protectionEnabled())
    return failure("ACCESSIBILITY_UNAVAILABLE", ...)
if (!requestRecovery())
    return failure("ACCESSIBILITY_PROTECTION_UNAVAILABLE", ...)
```

服务未连上、且 system_server 保护后端不可用时，fail closed。

**处理**：开启无障碍服务后 `AgentAccessibilityService.isAvailable()` 返回 `true`，第一步即放行，不依赖保护后端。属于使用配置问题，非代码缺陷。

---

## 五、复现与验证

### 复现缺陷 1

1. 全新安装，不改动「终端工具」开关
2. 创建任意定时任务，`capabilities.terminalTools = true`
3. 任务内调用 `terminal`
4. 观察返回 `AUTOMATION_ACTION_UNAVAILABLE`

### 验证修复

```bash
# 检查编译产物中默认值已为 true
javap -p -c app/build/intermediates/built_in_kotlinc/coexist/compileCoexistKotlin/classes/\
io/github/mangi/eta/agent/model/provider/AgentModelClient\$ModelConfig.class \
  | grep -A2 "terminalTools:Z"
# 期望：putfield 前为 iconst_1（true），而非 iconst_0
```

---

## 六、优先级建议

| 缺陷 | 严重度 | 建议 |
|---|---|---|
| 缺陷 1：默认值矛盾 | **高** | 一行修复，影响所有定时任务的终端能力 |
| 缺陷 2：预设写死 false | 中 | 建议改默认值 + 界面提示生效能力 |
| 缺陷 3：beforeToolExecution | — | 已在 v4.0.0 修复，无需处理 |
| 附：无障碍配置 | — | 文档补充说明即可 |
