---
name: plugin-builder
description: 创建、修复 Eta Flat 原生插件，或将外部插件包（dsh-Go / Operit ToolPkg）移植适配为 .etaplugin 格式。在用户要求新建插件、修改插件、移植外部插件或修复报错插件时使用。
---

# Eta Flat 插件开发与移植指南

本指南用于从零创建 Eta Flat 原生插件，或将第三方插件包（如 `dsh-Go`、`Operit ToolPkg`）移植转化为原生 `.etaplugin`。

## 一、强制工作流（必须严格遵守）

1. **新建 / 修改插件**：
   - 在工作区创建插件目录（如 `plugins/<plugin_id>/`），写出 `manifest.json`、`main.js` 及静态资源 `resources/`。
   - **必须调用 `plugin_validate(dir_path)`** 检查格式、权限交叉声明、JS 同步模型规范与 QuickJS 语法；若报错必须自修直至 `ok: true`。
   - 校验通过后调用 **`plugin_stage_install(dir_path, source_label)`**，等待用户在界面点击「确认安装」，绝不假装已自动安装。
2. **移植外部插件（dsh-Go / Operit）**：
   - 先解包查看 `package.json` / `manifest.json` 与核心脚本，做**三色可行性体检**：
     - **可直接移植**：外部 API 调用、文本/数据处理工具、原生面板表单、纯数据展示卡片、本地快捷操作、桌宠剧本与 WebP 素材。
     - **需降级改写**：依赖 Node 生态包（改为 `Eta.http.request` 调轻量 REST API 或改走标准 JS）。
     - **不可移植（直接如实告知用户并拒绝硬转）**：修改宿主外观/换肤、强依赖 WebView 网页岛、读取第三方私有会话库、闭源加密 WASM/原生二进制。
   - 原样保留可用的 `resources/` 图片/动图素材，按下方 API 映射表改写为 `manifest.json` + 同步 JS `main.js`。
   - 同样必须过 **`plugin_validate` → `plugin_stage_install`** 闭环。

---

## 二、`manifest.json` 规范（schema_version: 1）

```json
{
  "schema_version": 1,
  "id": "com.eta.plugin.example",
  "name": "示例插件",
  "description": "一句话说明插件用途",
  "version": "1.0.0",
  "author": "Eta User",
  "category": "plugin",
  "entry": "main.js",
  "permissions": ["storage", "network", "tools.register"],
  "contributes": {
    "panels": [
      { "id": "main", "title": "插件面板", "icon": "dashboard" }
    ]
  }
}
```

可用权限白名单（用哪项必须声明哪项，未声明调用直接报错）：
- `storage`：插件隔离键值存储（上限 256 KB）
- `fs`：插件私有目录文件读写（单文件上限 512 KB）
- `network`：访问公网 HTTP/HTTPS 接口（单次超时 ≤ 15s）
- `network.local`：访问 `127.0.0.1` / `localhost` / PRoot 本地服务 / 局域网私有 IP
- `tools.register`：向大模型注册可调用的本地插件工具
- `auth`：启用账号连接器托管登录态（`web_login` 限白名单域名 Cookie 注入）或加密 Token（`token`）
- `clipboard` / `chat.read` / `overlay`：预留扩展权限

若制作**站点连接器**，可设置 `"category": "connector"`，在 `permissions` 加入 `"auth"` 并配置 `auth` 块：
- **网页登录模式（`web_login`）**：用户点击内置浏览器登录后，宿主自动向 `cookie_domains` 白名单域名注入 Cookie，JS 侧不可直接读取 Cookie 原文：
  ```json
  "auth": {
    "type": "web_login",
    "login_url": "https://example.com/login",
    "cookie_domains": ["example.com", "cdn.example.com"],
    "check_cookie": "session_id",
    "hint": "在内置浏览器登录后即可拉取内容"
  }
  ```
- **API Token 模式（`token`）**：系统通过 Android Keystore 加密保存表单字段，供脚本调用 `Eta.auth.getField(key)` 读取：
  ```json
  "auth": {
    "type": "token",
    "hint": "填写你的访问令牌",
    "fields": [{ "key": "token", "label": "API Token", "placeholder": "sk-...", "secret": true, "required": true }]
  }
  ```

---

## 三、QuickJS 全同步阻塞 API（严禁使用 async/await / fetch / require）

Eta 插件在 QuickJS 沙箱中以**全同步阻塞模型**运行在后台线程：
- **禁止** `require(...)`、`import ...`、`process.*`、`Buffer.*`、`fetch(...)`、`setTimeout(...)`、`async/await`。
- 如需拆分多文件，使用同步 `Eta.include("lib/helper.js")`。

核心全局对象 `Eta`：
- `Eta.storage.get(key, fallback)` / `Eta.storage.set(key, value)` / `Eta.storage.remove(key)`
- `Eta.fs.read(path)` / `write(path, text)` / `exists(path)` / `list(path)` / `remove(path)` / `mkdir(path)` / `readJson(path, fb)` / `writeJson(path, obj)`
- `Eta.http.request({ method, url, headers, body, timeoutMs, useAuth })` → 同步返回 `{ ok, status, headers, body }`
  - 简写：`Eta.http.get(url, headers)`、`Eta.http.post(url, body, headers)`
  - 传入 `useAuth: true`（需声明 `"auth"` 权限）时，宿主会自动向白名单域名请求注入用户登录态 Cookie。
  - 二进制下载：`Eta.http.download({ url, path, headers, useAuth })`（需声明 `"fs"` 与网络权限）→ 同步流式保存到插件私有 `downloads/` 目录（硬限 15 MiB），返回 `{ ok, status, path, absolutePath, bytes, contentType }`。
- `Eta.auth.isConnected()` / `Eta.auth.getField(key)`（需声明 `"auth"` 权限；`getField` 仅适用于 `token` 模式，不暴露 `web_login` Cookie 原文）
- `Eta.tools.register({ name, description, parameters }, function(args) { return { ... }; })`
  - 注意：`name` 必须为 `^[a-z][a-z0-9_]{1,47}$`。插件不常驻后台，模型调用时宿主重新执行 `main.js` 并触发对应 handler。
- `Eta.ui.render(viewJson)`：输出原生面板 JSON 树。
- `Eta.on("panel.open", fn)` / `Eta.on("action", function(payload) { ... })`：响应面板打开与控件交互（`payload.id`、`payload.value`）。
- `Eta.log(msg)` / `Eta.permission(key)`

---

## 四、原生 UI 视图组件目录（`Eta.ui.render`）

根节点通常为 `column`（兼容 `stack`），上限：JSON ≤ 32 KiB、节点 ≤ 120、嵌套 ≤ 8 层。
不要写硬编码颜色或 CSS，只用语义 `tone`：`normal` | `muted` | `good` | `warn` | `bad` | `info`。

可用节点：
- 布局：`{ type: "column", gap: 10, padding: 16, children: [...] }`、`{ type: "row", gap: 8, children: [...] }`、`divider`、`{ type: "spacer", size: 8 }`
- 文本与提示：`{ type: "text", text, size: 14, bold: false, tone }`、`{ type: "callout", text, tone }`
- 数据展示：
  - `{ type: "metric", label, value, caption, tone }`
  - `{ type: "keyValue", items: [{ label, value, tone }] }`
  - `{ type: "progress", label, value, max: 100, caption, tone }`
  - `{ type: "list", items: [{ title, subtitle, trailing, tone, action }] }`
  - `{ type: "table", columns: ["列1", "列2"], rows: [["a", "b"]] }`
  - `{ type: "chart", kind: "line"|"bar"|"donut", title, unit, categories: [...], series: [{ name, values: [...] }] }`
  - `{ type: "steps", title, items: [{ label, status: "done"|"current"|"todo"|"failed", detail }] }`
- 交互控件：
  - `{ type: "button", text, action: "btn_id", primary: true }`
  - `{ type: "actions", items: [{ label, action, style: "primary"|"plain" }] }`
  - `{ type: "switch", label, detail, checked, action: "sw_id" }`
  - `{ type: "slider", label, min, max, step, value, suffix, action: "sl_id" }`
  - `{ type: "options", id: "opt_id", multi: false, selected, options: [{ label, value, description }] }`
  - `{ type: "textInput", label, value, placeholder, submitLabel, action: "inp_id" }`
- 媒体：`{ type: "image", src: "resources/demo.webp", height: 180, caption }`

---

## 五、外部插件移植对照速查

| 外部来源 | 原写法 | 改写为 Eta Flat |
| --- | --- | --- |
| `dsh-Go` | `package.json` → `dshGo` | `manifest.json` (`contributes.panels` / `permissions`) |
| `dsh-Go` | `ctx.tools.register(defineTool(...))` | `Eta.tools.register({ name, description, parameters }, fn)` |
| `dsh-Go` | `await fetch(...)` | `Eta.http.request(...)`（同步返回，去掉 `async`/`await`） |
| `dsh-Go` | `dshGo.panel(..., { view })` | `Eta.on("panel.open", () => Eta.ui.render(view))` |
| `Operit` | `manifest.json` (`toolpkg_id`, `main`) | `id`, `entry`, 补全显式 `permissions` |
| `Operit` | `ToolPkg.readResource` / `Storage` | `Eta.fs.*` / `Eta.storage.*` |
