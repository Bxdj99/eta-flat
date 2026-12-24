# Eta Flat

Android 端系统级 AI Agent 应用源码（arm64-v8a）。

## 构建

```bash
# 需要 JDK 25、Android SDK platform android-37
export JAVA_HOME=/你的/jdk-25
export ANDROID_HOME=/你的/Android/Sdk
./gradlew :app:assembleCoexist --offline

# 或直接：
./gradlew :app:assembleCoexist
```

产物：`app/build/outputs/apk/coexist/Eta-v*-coexist.apk`（包名 `io.github.mangi.eta.coexist`）

## 变体

| 命令 | 包名 |
|---|---|
| `:app:assembleCoexist` | `io.github.mangi.eta.coexist` |
| `:app:assembleRelease` | `io.github.mangi.eta` |
| `:app:assembleDebug` | `io.github.mangi.eta.dev` |
