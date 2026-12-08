# 更新日志

**安装包下载地址（双网盘分发，复制到浏览器打开）：**

- **夸克网盘**：https://pan.quark.cn/s/402523643d68
- **百度网盘**：https://pan.baidu.com/s/1zrte_j3EfO3IE7GxD2kMuQ?pwd=af50（提取码：`af50`）

> 本仓库仅托管源码、构建脚本与 `update.json` / `CHANGELOG.md`，不上传编译好的 APK 至 GitHub Releases；应用内「检查更新」会通过国内实时镜像读取 `update.json` 并展示最新网盘链接。

---

## v4.2.1 — 2026-12-08 | versionCode 2026120801

- **选图通道加固与逃生舱**：新增系统 Photo Picker（`content://media/picker/...`）异常自动识别与一键降级 `ACTION_OPEN_DOCUMENT` 备用文档选图；暂存目录异常时自动自愈并回退至 `cacheDir`；补齐 BMP 与扩展 HEIF/MIAF 魔数、`ImageDecoder` 解码兜底及脱敏失败诊断日志。
- **启动闪退浮窗与免 Root 崩溃日志**：新增 `:crash` 独立进程原生崩溃浮窗（`CrashOverlayService`）与高优崩溃通知兜底；崩溃日志双写至免 Root 可读路径 `/storage/emulated/0/Android/data/<包名>/files/crash_reports/`，诊断包将最新崩溃堆栈置顶防止聊天框截断。

## v4.2.0 — 2026-12-07 | versionCode 2026120701

- **富格式与搜图**：新增 `image_search` 搜图工具、`eta-gallery` 叠卡浏览与 `eta-ui` 直跳，支持网络图片加载与点击预览。
- **插件连接器与授权**：新增插件连接器中心（Custom Web Connector）、Web 登录态授权存储与插件权限详情管理页。
- **本地崩溃捕获与诊断**：新增纯本地崩溃捕获自救页（`CrashReportStore` / `:crash` 独立进程）与一键复制/分享诊断包。
- **外链策略与共存隔离**：新增外链安全跳转确认弹窗（`SafeUriHandlerHost`）；完善 `coexist` 变体的系统作用域广播/Authority 隔离。
- **网盘分发更新机制**：切换为仓内 `update.json` + 多路无缓存实时镜像（`gh-proxy.com` / `ghfast.top` / `ghproxy.net`）优先检查更新，回落 GitHub Releases。

## v4.1.0 — 2026-12-05 | versionCode 2026120501

- 极简扁平主界面（`FlatMinimal`）、胶囊式输入栏与 Grok 风格侧边栏停靠栏。
- 支持聊天消息长按划选「引用追问」、消息发送时间显示（Room `v31 → v32`）与自定义壁纸背景。
- 内置 `arm64-v8a` QuickJS-NG 插件沙盒引擎与独立共存变体 `Eta Flat`（`io.github.mangi.eta.coexist`）。
