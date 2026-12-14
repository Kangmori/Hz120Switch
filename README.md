# 高刷开关（Hz120Switch）

给 ColorOS 用的手动刷新率开关：**把屏幕钉在你指定的那一档，游戏前打开、结束关闭。**

不需要 root，只需要手机上 **Shizuku 正在运行**（无线调试或 root 启动均可）。

> 已在 ColorOS 16 / 17（Android 16 / 17）真机测试，其他型号未真机测试。

| 主界面 | 图标 |
|---|---|
| ![主界面](docs/screenshot.png) | ![图标](docs/icon.png) |

## 功能

- **档位可选**：取 `Display.getSupportedModes()` 里本机支持的档位（不提供 60Hz：ColorOS 会把数值 60 重新抬回去）
- **三种入口**：主界面按钮、桌面快捷方式、快捷设置磁贴
- **关闭还原**：开启前备份原值，关闭时精确写回
- **按应用定档**：给每个应用单独指定档位，面板跟随前台应用（支持批量）
- **主题图标**：Android 13+ 自适应图标 / 单色主题图标

## 安装

从 Releases 下载最新 APK，安装后打开：

```powershell
adb install -r Hz120Switch.apk
```

包名 `com.dsh.hz120`，minSdk 26 / targetSdk 37，使用 debug 签名。

## 使用

1. 确认 Shizuku 正在运行，打开 App 并授权。
2. 选择档位，点「开启」。开启状态下直接点别的档位会立刻切换。
3. 快捷方式 / 磁贴是一键入口，固定使用本机最高档。
4. 「按应用定档」入口在主界面下方的厂商接口卡片里：
   - 点应用逐个选择档位，或「批量定档」多选后统一下发；
   - 与全局锁定互斥：全局锁开着时按应用定档不生效；
   - 重启或厂商服务重启后需要重新下发。

## 原理简述

- 最高档：把 `peak_refresh_rate` / `min_refresh_rate` 写成 `1`（ColorOS 的最高档特例）。
- 低于最高档：`peak_refresh_rate = N` 封顶 + `min_refresh_rate = N` 托底。
- 低于最高档（如 90Hz）：数值设置键压不住厂商控制的二级页面，所以统一调用 ColorOS 的
  `oplusscreenmode` 服务给所有应用逐包下发档位；最高档仍用设置键 `1`。
- 按应用定档：同上，只是按应用逐个选择。
- 所有写入都通过 Shizuku 以 shell（uid 2000）身份执行，并先备份原值。

## 注意

- 重启手机后 Shizuku 会停，需要重新启动 Shizuku 并再点一次开启。
- 锁定高刷后更费电、更热。
- 游戏自身渲染帧率不会因面板高刷而提高。
- 少数游戏 / 系统应用到不了非最高档（例如某些游戏只有全局最高档时才给高帧），属应用自身策略。
- ColorOS 版本更新后，相关设置键语义可能变化，升级后请重新测试。
- App 不申请网络权限，不收集任何数据。

## 构建

### Android Studio

直接打开本目录，Gradle 会从 Maven Central 拉取 Shizuku 依赖
（`dev.rikka.shizuku:api/provider:13.1.5`）。

### 命令行（不需要 Gradle）

```powershell
powershell -ExecutionPolicy Bypass -File .\build-manual.ps1

# 指定版本号
powershell -ExecutionPolicy Bypass -File .\build-manual.ps1 -VersionCode 6 -VersionName 1.4
```

脚本自动探测 Android SDK 与 JDK，流程为
`aapt2 compile → aapt2 link → aidl → javac → d8 → zipalign → apksigner`。
首次运行会自动下载 Shizuku 的 AAR 到 `libs/`（已 gitignore）。产物在
`build-manual\Hz120Switch.apk`，并打印 SHA-256。

## 目录

```
Hz120Switch/
├── app/src/main/
│   ├── AndroidManifest.xml
│   ├── aidl/com/dsh/hz120/IUserService.aidl
│   ├── java/com/dsh/hz120/
│   │   ├── MainActivity.java      # 主界面（状态 + 档位选择 + 动作）
│   │   ├── ToggleActivity.java    # 桌面快捷方式的隐形入口
│   │   ├── HzTileService.java     # 快捷设置磁贴
│   │   ├── PerAppActivity.java    # 按应用定档
│   │   ├── Shell.java             # 共享的 Shizuku shell 通道
│   │   ├── UserService.java       # 跑在 Shizuku 进程里的命令执行器
│   │   ├── DisplayConfig.java     # 刷新率设置键：读取 / 备份 / 写入 / 还原
│   │   ├── RateCatalog.java       # 本机支持的档位 + 用户选择
│   │   ├── VendorRefresh.java     # 按应用下发 / 恢复
│   │   └── VendorBridge.java      # 厂商服务 binder 调用
│   └── res/                       # 图标、字符串、快捷方式声明
├── docs/                          # 截图与图标
├── tools/                         # adb 诊断脚本
├── build-manual.ps1               # 无 Gradle 构建脚本
└── README.md
```
