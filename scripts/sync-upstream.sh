#!/usr/bin/env bash
# 上游同步一键脚本：合并 Eta Flat 上游并重新套用我们的改动
#
# 用法：
#   ./scripts/sync-upstream.sh            # 同步上游最新 feat/chat-flat-rich-ui
#   ./scripts/sync-upstream.sh v4.2.1     # 同步指定 tag
#   ./scripts/sync-upstream.sh --check    # 只检查差异，不改动
#
# 前置：remote upstream 已指向 https://github.com/ZhengNan-dev/eta-flat

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$ROOT"

TARGET="${1:-upstream/feat/chat-flat-rich-ui}"

echo "==> 拉取上游"
git fetch upstream --tags

if [ "$TARGET" = "--check" ]; then
    echo "==> 当前 HEAD: $(git log --oneline -1)"
    echo "==> 上游最新: $(git log --oneline upstream/feat/chat-flat-rich-ui -1)"
    echo "==> 上游领先: $(git rev-list --count HEAD..upstream/feat/chat-flat-rich-ui) 个提交"
    echo "==> 本地独有: $(git rev-list --count upstream/feat/chat-flat-rich-ui..HEAD) 个提交"
    echo
    echo "上游版本:"
    git show upstream/feat/chat-flat-rich-ui:app/build.gradle.kts 2>/dev/null | grep -E "versionCode|versionName" | head -2
    exit 0
fi

echo "==> 备份当前分支"
BACKUP="backup-before-sync-$(date +%Y%m%d-%H%M%S)"
git branch "$BACKUP"
echo "    已创建 $BACKUP"

echo "==> 合并 $TARGET"
if ! git merge "$TARGET" --no-commit --no-ff; then
    echo
    echo "!!! 有冲突，需要手动解决。"
    echo "    参考 docs/UPSTREAM-SYNC.md 第三节「预期冲突与处理」。"
    echo "    常见冲突：SettingsScreen.kt 的 import 块 —— 两边都保留即可。"
    echo
    git status --short | grep -E "^(UU|AA|DD)" || true
    exit 1
fi

echo "==> 合并无冲突，校验我们的改动是否完整"

check() {
    local name="$1" pattern="$2" file="$3"
    if grep -q "$pattern" "$file" 2>/dev/null; then
        echo "    OK   $name"
    else
        echo "    MISS $name  <-- 需要手动补回"
    fi
}

check "A1 nanohttpd 依赖"        "nanohttpd"                      app/build.gradle.kts
check "A2 GatewayService 注册"    "com.gaeul.allin.GatewayService" app/src/main/AndroidManifest.xml
check "A3 网关自启"               "startEmbeddedGateway"           app/src/main/kotlin/io/github/mangi/eta/EtaApp.kt
check "A4 设置页入口"             "allinGatewayTitle"              app/src/main/kotlin/io/github/mangi/eta/ui/screens/settings/SettingsScreen.kt
check "C1 access 字段修复"        "storedAccess(a).trim()"         app/src/main/java/com/gaeul/allin/GatewayServer.java
check "C2 探针 10 分钟"           "STEADY_PROBE_INTERVAL_MS = 10L" app/src/main/java/com/gaeul/allin/GatewayKeepAlivePolicy.java
check "D  积分保底类"             "REQUEST_HEADROOM"               app/src/main/java/com/gaeul/allin/WorkBuddyCreditReserve.java
check "D  面板保底 UI"            "credit-reserve-card-workbuddy"  app/src/main/assets/dashboard.html
check "E  terminalTools 默认 true" "val terminalTools: Boolean = true" app/src/main/kotlin/io/github/mangi/eta/agent/model/provider/AgentModelClient.kt

echo
echo "==> 若上面有 MISS，用对应补丁补回："
echo "    git apply patches/01-eta-integration.patch   # A 类"
echo "    git apply patches/02-gateway-modifications.patch  # C 类"
echo "    （D 类 WorkBuddyCreditReserve.java 与面板 UI 需手工核对）"
echo
echo "==> 接下来："
echo "    ./scripts/build-coexist.sh    # 编译验证"
echo "    git commit                     # 提交合并"
