# Eta Flat + 内置 All In 网关：上游同步手册

> 本文档记录本仓库相对上游的全部改动。下次上游更新时，按本手册执行即可，
> 不需要重新推导任何一处修改。

## 一、仓库与分支约定

| 名称 | 地址 | 用途 |
|---|---|---|
| `upstream` | https://github.com/ZhengNan-dev/eta-flat | Eta Flat 上游 |
| `origin` | https://github.com/Bxdj99/eta-flat | 本仓库（私有） |

- 本仓库长期工作在 `main`。
- 上游的活跃开发分支是 **`feat/chat-flat-rich-ui`**（不是 `main`）。
  上游 `main` 长期停留在 4.0.0，新版本都发在 `feat/chat-flat-rich-ui` 并打 `vX.Y.Z` tag。
- **同步时以上游 `feat/chat-flat-rich-ui` 或最新 tag 为基准**，不要用 `upstream/main`。

## 二、我们对上游做的全部改动

共 4 类，按「是否需要重新套用」排列。

### A. Eta 侧代码改动（每次同步后必须重新套用）

| # | 文件 | 改动内容 |
|---|---|---|
| A1 | `app/build.gradle.kts` | dependencies 增加 `nanohttpd:2.3.1`、`zstd-jni:1.5.7-28@aar` |
| A2 | `app/src/main/AndroidManifest.xml` | ①加 `FOREGROUND_SERVICE_DATA_SYNC` 权限<br>②注册 `com.gaeul.allin.GatewayService`（foregroundServiceType=dataSync\|specialUse）<br>③注册 `com.gaeul.allin.MainActivity`（theme=`@android:style/Theme.DeviceDefault.NoActionBar`）<br>④注册 `com.gaeul.allin.LoginActivity` |
| A3 | `app/src/main/kotlin/io/github/mangi/eta/EtaApp.kt` | `onCreate()` 主进程分支末尾调用 `startEmbeddedGateway()`；新增该方法，内部 `runCatching { GatewayService.requestHealthCheck(this, "eta_app_start") }` |
| A4 | `app/src/main/kotlin/io/github/mangi/eta/ui/screens/settings/SettingsScreen.kt` | ①加 `LocalContext`、`Icons.Rounded.SettingsEthernet` 导入<br>②加 `val allinGatewayTitle = stringResource(R.string.allin_gateway_entry)`<br>③在 MCP 行之后插入 `SettingsRowSpec`，点击 `startActivity` 打开 `com.gaeul.allin.MainActivity` |
| A5 | `app/src/main/res/values/allin_values.xml` | 新增，含 `allin_gateway_entry` 等字符串 |
| A6 | `app/src/main/res/drawable/allin_ic_tile_gateway.xml` | 新增，网关图标 |

### B. 网关源码合并（上游不提供，每次同步后需整目录拷回）

来源：https://github.com/xunianooo/All-in 的 App 版（Java 实现）。

```
app/src/main/java/com/gaeul/allin/     ← 226 个 .java
app/src/main/java/fi/iki/elonen/       ← 3 个 .java（定制 NanoHTTPD）
app/src/main/assets/dashboard.html     ← 面板
app/src/main/assets/default_config.json
app/src/main/assets/default_quirks.json
app/src/main/assets/icon.png
app/src/main/assets/licenses.html
app/src/main/assets/quirks_trust.json
app/src/main/assets/provider-icons/
app/src/main/assets/allin-licenses/    ← 原 licenses/ 改名，避免与 Eta 冲突
app/src/main/assets/THIRD_PARTY_NOTICES.md
```

**注意**：上游 App 的 `res/` 资源（图标、values、xml）**不要整目录拷**，
会覆盖 Eta 自己的 `ic_launcher`。只保留 A5、A6 两个改过名的文件。

### C. 我们对网关源码的修改（每次同步后必须重新套用）

| # | 文件 | 改动内容 | 原因 |
|---|---|---|---|
| C1 | `GatewayServer.java` 的 `providerHasCredential()` | `a.optString("token","")` → `storedAccess(a)` | **上游 bug**：只认 `token` 字段，但账号凭据存在 `access`，导致所有供应商 `callable=false`，拉不出模型 |
| C2 | `GatewayKeepAlivePolicy.java` | `STEADY_PROBE_INTERVAL_MS` 45s → 10min | Eta 常驻，45 秒高频自检纯属耗电 |
| C3 | `KeepAliveScheduler.java` | `schedule()` 与 `rearmAfterDelivery()` 改为直接 `cancel()` 并返回 | 关闭 15 分钟 AlarmManager 闹钟；网关与 Eta 同生命周期，闹钟是重复唤醒 |
| C4 | `GatewayService.java` | 通知跳转 `MainActivity.class` → `setClassName(packageName, "io.github.mangi.eta.ui.MainActivity")` | 面板合并后跳 Eta 主界面 |
| C5 | `GatewayService.java` / `GatewayTileService.java` | `R.drawable.ic_tile_gateway` → `io.github.mangi.eta.R.drawable.ic_notification` / `allin_ic_tile_gateway`；`getString(R.string...)` → 字面量 | 包名不同，`com.gaeul.allin.R` 不存在 |
| C6 | 新增 `WorkBuddyCreditReserve.java` | 见 D | 积分保底 |

### D. 自研功能：WorkBuddy 国内版积分保底

**背景**：WorkBuddy 国内版账号积分耗尽会向手机发提示短信。保底让每个号始终留余量。

| 文件 | 内容 |
|---|---|
| `WorkBuddyCreditReserve.java`（新增） | 策略类。`applies()` 仅 `workbuddy`；`DEFAULT_RESERVE=10`；`REQUEST_HEADROOM=35`；`blocks()` 判定 `remaining - 35 < reserve` |
| `AccountPoolPolicy.java` | `routingAccounts()` 末尾调用新增的 `applyCreditReserve()`，过滤低于门槛的账号；全挡则回退原列表 |
| `GatewayServer.java` | ①`buildTarget()` 里 `eligible.isEmpty()` 分支加保底拒绝，写入 `ROUTE_SIGN_IN_HINT`<br>②新增 `/api/providers/credit-reserve` GET/POST 接口 |
| `assets/dashboard.html` | WorkBuddy 卡片内新增「积分保底」区块 + `loadCreditReserve`/`toggleCreditReserve`/`saveCreditReserve` 三个函数 |

**设计要点**：
- 门槛 = 保底(10) + 单次预留(35) = 45 分。35 分来自真实日志（常规 0.3~0.44，峰值 31.54）。
- 只对 `workbuddy`（国内版）生效，国际版 `workbuddy-ai` 不受限。
- 余额未知不拦截；全部账号低于门槛时回退原列表并给出明确原因。
- 面板可调，设 0 即关闭。

### E. 其他

| 文件 | 内容 |
|---|---|
| `scripts/build-coexist.sh`（新增） | 一键构建脚本，含 chroot 的 `mount --bind / /` 修复 |
| `app/src/main/kotlin/.../AgentModelClient.kt` | `terminalTools` 默认值 `false` → `true`（定时任务终端工具修复） |

## 三、同步操作步骤

```bash
cd /workspace/eta-flat-work

# 1. 拉上游
git fetch upstream --tags

# 2. 确认上游最新版本
git log --oneline upstream/feat/chat-flat-rich-ui -3
git show upstream/feat/chat-flat-rich-ui:app/build.gradle.kts | grep versionName

# 3. 备份当前工作
git branch backup-before-sync-$(date +%Y%m%d)

# 4. 合并上游（预期有冲突，冲突点见下）
git merge upstream/feat/chat-flat-rich-ui

# 5. 套用 A 类改动（对照第二节 A1~A6）
# 6. 套用 C 类改动（对照 C1~C5）
# 7. 确认 D 类自研功能仍在
# 8. 编译
./scripts/build-coexist.sh
```

### 预期冲突与处理

| 冲突文件 | 处理方式 |
|---|---|
| `app/build.gradle.kts` | 保留上游的版本号/依赖，手动追加 A1 的两行依赖 |
| `AndroidManifest.xml` | 保留上游全部内容，手动追加 A2 的权限与三个组件 |
| `EtaApp.kt` | 保留上游 `onCreate`，末尾追加 `startEmbeddedGateway()` 调用与方法 |
| `SettingsScreen.kt` | 保留上游，重新加 A4 的导入、变量与 `SettingsRowSpec` |
| `app/src/main/java/`、`assets/` | 上游没有这些目录，一般无冲突；若有则保留我们的版本 |

## 四、验证清单

同步编译后逐项确认：

- [ ] `grep -c "credit-reserve" app/src/main/assets/dashboard.html` ≥ 1
- [ ] `grep -n "storedAccess(a)" app/src/main/java/com/gaeul/allin/GatewayServer.java` 有输出
- [ ] `grep -n "STEADY_PROBE_INTERVAL_MS = 10L" .../GatewayKeepAlivePolicy.java` 有输出
- [ ] 装包后：`curl -s http://127.0.0.1:3425/api/health` 返回 `ok:true`
- [ ] 面板 → 供应商 → WorkBuddy 卡片能看到「积分保底」
- [ ] `/api/providers` 里 workbuddy 的 `callable` 为 `true`
- [ ] 网关随 Eta 启动自动拉起（`isForeground=true`）

## 五、已知坑

1. **chroot 下 Gradle 报 `Mount point not found`** → 必须同命令内先 `mount --bind / /`。
2. **aapt2 架构不符**（AGP 9.1.1 拉的是 x86-64）→ 用 `android.aapt2FromMavenOverride` 指向 arm64 版。
3. **装包报 `Can't open file`** → 不能从 `/storage/emulated/0` 装，先 `cp` 到 `/data/local/tmp`。
4. **root 改完配置 Eta 读不到** → 必须 `chown u0_a644:u0_a644`。
5. **改配置后网关不生效** → 必须重启 GatewayService（它启动时读入内存）。
6. **git push 报 HTTP 408** → `git config http.postBuffer 524288000`，必要时分步推。
7. **上游 `main` 不是最新** → 用 `feat/chat-flat-rich-ui` 或 tag。
