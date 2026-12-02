# 灵记 Lingji · Monorepo

本地优先、AI 驱动的碎片化知识管理工具。本仓库采用单仓 monorepo：clone 一次即可分别构建 Android、桌面端与服务端；跨端共享代码集中在 `shared/`。

## 目录

```
lingji/
├── android/           # Android 原生应用（独立 Gradle 构建）
├── desktop/           # 桌面端 Compose Desktop（独立 Gradle 构建）
├── shared/
│   ├── agent/         # 跨端 agent（纯 Kotlin/JVM：协议、循环、提示词、端口）
│   └── core/          # 桌面/服务共用的 JVM 核心（LLM、同步、Codec82、Windows 执行器）
├── server/            # 零依赖 Python 同步服务端
├── tools/             # 仓库级脚本（更新日志、同步协议校验等）
└── docs/              # 设计与迁移文档
```

`android/` 与 `desktop/` 各自保留 Gradle Wrapper 和 `settings.gradle.kts`，可独立打开、构建、测试，不要求先构建根工程。

## 构建

### Android

需要 JDK 17、Android SDK（API 34）。

```bash
cd android
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
./gradlew :app:installDebug        # 连接设备/模拟器后
```

### 桌面端

需要 JDK 21。

```bash
cd desktop
./gradlew :core:check :desktopApp:build   # 核心测试 + 纯净度校验 + 桌面构建
./gradlew :desktopApp:run
```

### 服务端

需要 Python 3.8+，无第三方依赖。

```bash
cd server
python lingji_sync_server.py --port 8765
python lingji_sync_server.py --port 8765 --token 你的访问令牌
```

运行期数据库（`*.db`、`*.db-wal`、`*.db-shm`）与本地产物不入库。

### 工具

```bash
python tools/verify_sync_protocol.py   # 起服务端跑同步协议端到端校验
python tools/gen_changelog.py          # 生成 Android 内置更新日志
```

## 共享模块关系

- `shared/agent` 通过 Gradle **source dir** 同时注入 `android/app` 与 `desktop` 的 `:core`，两端使用同一份工具协议、四字段工作流协议、`AgentLoop` 与提示词。
- `desktop/settings.gradle.kts` 将 `:core` 指向 `../shared/core`；`shared/core` 再引入 `../shared/agent/src/main/kotlin`。
- `android/app/build.gradle.kts` 直接引入 `../../shared/agent/src/main/kotlin`。
- `shared/core` 使用 Java AWT/PowerShell 等桌面能力，**不供 Android 引用**；Android 与桌面共享的是 `shared/agent`。

修改 `shared/` 后必须同时回归两端：

```bash
cd android && ./gradlew :app:assembleDebug :app:testDebugUnitTest
cd desktop && ./gradlew :desktopApp:build
```

## 说明

- 开发快照、实验与验收证据不进入本仓库，保留在开发者本地 labs 目录。
- 各子项目的详细约定见 `android/AGENTS.md`、`desktop` 源码与 `shared/agent/README.md`。
