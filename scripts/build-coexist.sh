#!/usr/bin/env bash
# 一键构建 Eta Flat coexist（Android 手机 chroot / Eta 终端环境）
#
# 解决的核心坑：chroot 下 /proc/self/mountinfo 缺少 "/" 根挂载条目，
# Gradle 9.x 的 Files.getFileStore() 会抛 "Mount point not found"。
# 必须在同一次命令里先 mount --bind / / 再跑 gradlew。
#
# 用法：
#   ./scripts/build-coexist.sh                # 默认 assembleCoexist
#   ./scripts/build-coexist.sh assembleRelease  # 指定其它 task
#   BUILD_TASK=:app:assembleCoexist ./scripts/build-coexist.sh

set -euo pipefail

# ---- 定位项目根目录（脚本在 scripts/ 下）----
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$PROJECT_ROOT"

# ---- 修复 chroot 根挂载条目（Gradle 9.x 必需）----
# 失败也不致命：某些环境根条目本就存在，或 mount 被限制。
if mount --bind / / 2>/dev/null; then
    echo "[build] 已补齐根挂载条目 (mount --bind / /)"
else
    echo "[build] 跳过 mount --bind（环境不支持或根条目已存在）"
fi

# ---- JDK：优先项目 toolchain 要求的 25，其次 21 ----
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/java" ]; then
    for candidate in /usr/lib/jvm/java-25-openjdk-aarch64 /usr/lib/jvm/java-25-openjdk-arm64 \
                     /usr/lib/jvm/java-21-openjdk-aarch64 /usr/lib/jvm/java-21-openjdk-arm64 \
                     /usr/lib/jvm/default-java; do
        if [ -x "$candidate/bin/java" ]; then
            JAVA_HOME="$candidate"
            break
        fi
    done
fi
export JAVA_HOME
echo "[build] JAVA_HOME=$JAVA_HOME"

# ---- Android SDK：读 local.properties，否则常见路径 ----
if [ -z "${ANDROID_HOME:-}" ]; then
    if [ -f local.properties ]; then
        ANDROID_HOME="$(sed -n 's/^sdk\.dir=//p' local.properties | head -1)"
    fi
fi
if [ -z "${ANDROID_HOME:-}" ]; then
    for candidate in /workspace/android-sdk /opt/android-sdk "$HOME/Android/Sdk"; do
        if [ -d "$candidate" ]; then
            ANDROID_HOME="$candidate"
            break
        fi
    done
fi
export ANDROID_HOME
export ANDROID_SDK_ROOT="$ANDROID_HOME"
echo "[build] ANDROID_HOME=$ANDROID_HOME"

# 确保 local.properties 存在（AGP 需要）
if [ ! -f local.properties ] && [ -n "${ANDROID_HOME:-}" ]; then
    echo "sdk.dir=$ANDROID_HOME" > local.properties
fi

# ---- Gradle 参数：关配置缓存 + 延长 HTTP 超时（弱网必需）----
GRADLE_TASK="${BUILD_TASK:-:app:assembleCoexist}"
GRADLE_ARGS=(
    "$GRADLE_TASK"
    --no-daemon
    --no-configuration-cache
    -Dorg.gradle.internal.http.connectionTimeout=180000
    -Dorg.gradle.internal.http.socketTimeout=180000
)

echo "[build] 执行: ./gradlew ${GRADLE_ARGS[*]}"
./gradlew "${GRADLE_ARGS[@]}"

# ---- 定位产物 ----
APK_DIR="$PROJECT_ROOT/app/build/outputs/apk"
echo "[build] 构建完成，APK 列表："
find "$APK_DIR" -name '*.apk' -newermt '-30 minutes' -exec ls -lh {} \; 2>/dev/null || true
