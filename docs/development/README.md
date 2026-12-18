# 构建与验证

[文档索引](../README.md) · [架构](../architecture/README.md) · [同步联调](sync.md) · [发布流程](../release/README.md)

保留完整仓库结构。Android 和桌面各自使用 Gradle Wrapper，都会引用仓库内的共享源码。下面每节从仓库根目录的新终端开始，示例使用 Windows PowerShell。使用 POSIX shell 时，将 `.\gradlew.bat` 换成 `sh gradlew`。Windows 打包和设备工具验证需在 Windows 上执行。

| 变更 | 回归范围 |
| --- | --- |
| `android/` | Android 编译、单测和可用设备上的相应场景 |
| `desktop/` 或 `shared/core/` | 桌面完整构建，检查 `:core:check` 和对应 UI 场景 |
| `shared/agent/` | Android 构建和单测、桌面完整构建、共享协议和工具测试 |
| 同步协议或主动任务 | 上述两端及[两套服务端的协议回归](sync.md) |

## Android

使用 JDK 17 与 Android SDK Platform 36。`compileSdk` 是 36，`targetSdk` 是 34，`minSdk` 是 26。首次打开工程时选择 `android/`。本机 SDK 路径见 `android/local.properties` 的 `sdk.dir`。调整时保留已有签名字段，不将该文件入库。

```powershell
cd android
.\gradlew.bat :app:compileDebugKotlin :app:assembleDebug :app:testDebugUnitTest
```

需要完整构建时执行 `.\gradlew.bat build`。按[设备安装约定](../../android/AGENTS.md#验证与安装)确认目标后，在同一终端安装并启动。

```powershell
adb devices
.\gradlew.bat :app:installDebug
adb shell am start -n com.lingji.app/.MainActivity
```

### 首页碎片回归

[验收清单](../../NEXT.md)覆盖切换会话、编辑、整理失败与重复归档。`HomeFragmentViewModelTest` 运行在 JVM 上。`HomeFragmentPanelTest` 和 `HomeFragmentPersistenceTest` 使用测试设备。要用两个进程验证同一份独立库，先在测试模拟器装好 debug 与 androidTest 包，再从 `android/` 执行以下命令。

```powershell
.\gradlew.bat :app:installDebugAndroidTest
$id = [guid]::NewGuid().ToString()
$case = 'com.lingji.app.HomeFragmentPersistenceTest#restartKeepsOrderTimesAndExactlyOneArchive'
$runner = 'com.lingji.app.test/androidx.test.runner.AndroidJUnitRunner'
adb shell am instrument -w -e class $case -e restartId $id -e restartPhase write $runner
adb shell am instrument -w -e class $case -e restartId $id -e restartPhase read $runner
```

两次共用一个新 UUID。先确认写入通过，再检查读取结果中的顺序、原文、时间与唯一归档目标。手势导航等场景见[真机待测清单](../../android/docs/compose/real-device-tests.md)。

## 桌面端

使用 JDK 21，打开 `desktop/`。先跑核心测试和依赖边界检查，再验证完整工程。

```powershell
cd desktop
.\gradlew.bat :core:check :desktopApp:build
.\gradlew.bat build
.\gradlew.bat :desktopApp:run
```

打包命令及路径见 [Windows 程序目录和 MSI](../../desktop/README.md#启动)。涉及书库、导入导出、待办时关注 `LibraryWorkspaceTest`、`AndroidParityTest` 和 `NotebookPdfTest`。完成 `:desktopApp:createDistributable` 后，在 `desktop/` 下用独立目录验证首次写入和重启。

```powershell
$exe = '.\desktopApp\build\compose\binaries\main\app\Lingji\Lingji.exe'
$run = Join-Path $env:TEMP ('lingji-test-' + [guid]::NewGuid())
New-Item -ItemType Directory -Path $run | Out-Null
& $exe --data "$run\data" --ui $run | Out-Host
& $exe --data "$run\data" --check $run | Out-Host
```

在首次自动化退出后再运行 `--check`。检查同一目录中的日志、截图与 SQLite 持久化结果。每轮换新目录，避免覆盖旧证据。

### 桌面 Agent

[入口参数](../../desktop/desktopApp/src/main/kotlin/com/lingji/desktop/Main.kt)中的 `--agent-tools-smoke` 和 `--agent-task` 都需要紧跟证据目录。下例复用上节的 `$exe` 与 `$run` 变量。先准备本地测试页面，再按需选用命令。

```powershell
& $exe --data "$run\data" --agent-tools-smoke "$run\tools" --agent-smoke-url 'http://127.0.0.1:8080/'
& $exe --data "$run\data" --agent-task "$run\task" --agent-task-question-file "$run\question.txt"
```

第二条读取 UTF-8 任务文件，需要在该测试库里配置可用模型。任务可能调用真实模型或操作前台窗口。使用独立测试环境并检查 [AgentTaskAutomation.kt](../../desktop/desktopApp/src/main/kotlin/com/lingji/desktop/ui/AgentTaskAutomation.kt) 中的输出。

## 其他入口

- [接入模型供应商](providers.md) · [同步测试和模拟器联调](sync.md)
- [发布与签名](../release/README.md) · [构建、设备及网络排查](../troubleshooting/README.md)
