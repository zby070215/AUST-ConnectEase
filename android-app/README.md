# 安理易连（AUST ConnectEase）

一个面向 Android 的轻量校园网自动认证应用。当前适配与 AUST-ConnectEase 参考项目相同的 Dr.COM GET/JSONP 登录接口。它不采集账号、不上传日志，也不要求 root、Magisk、LSPosed 或 Shizuku。

## 功能

- 监听 Android 的 Wi-Fi 网络回调，仅在匹配的 SSID 上尝试认证。
- 独立进程中的前台服务负责自动认证，Google Material 3 界面只用于配置和手动操作。
- 空闲时不扫描 Wi-Fi、不定时 ping 或探活、不持有唤醒锁。只在目标网络上认证未完成时退避重试（10 秒至 5 分钟）。
- 账号、密码、运营商后缀和门户地址使用 Android Keystore 的 AES-GCM 加密后保存在应用私有空间。
- 支持常用运营商后缀及自定义后缀；可修改目标 SSID 和认证门户地址。

## 安装与使用

1. 从本仓库的 [GitHub Releases](https://github.com/zby070215/AUST-ConnectEase/releases) 下载签名 APK。由同一签名的 `1.0.0` 升级时可直接覆盖安装，无需卸载或重新填写配置。
2. 在 Android 中保存 `AUST_Student`（或你使用的校园 Wi-Fi），开启系统自动连接。应用只负责联网认证，不代替系统连接 Wi-Fi。
3. 打开应用，填入自己的账号、密码、运营商入口和认证门户地址，点击「保存设置」。
4. 开启「自动监听并认证」并按提示授权。开启系统定位、授予精确位置权限；Android 10 及以上在「后台权限设置」中将位置权限设为「始终允许」。Android 13 及以上还需允许「附近设备」，建议允许通知以便看到后台状态和停止按钮。
5. 确认监听已运行后，点「退出界面，继续监听」关闭配置页，也可以按 Home 返回桌面。需要停止时，使用应用内开关或通知中的「停止监听」。

若只想临时认证，填写配置后点「立即登录」，无需授予后台位置权限。升级后如果旧版已启用自动监听，请打开应用一次，按提示补齐后台权限。

## 权限与后台运行

- 「退出界面，继续监听」关闭配置任务，不会主动停止 `:monitor` 进程中的前台服务。服务已运行时，可通过状态通知查看运行情况。
- 一些厂商系统会在从最近任务中划掉应用时停止**整个应用包**。独立进程也无法绕过这种停止，系统的「强行停止」或前台服务管理器中的「停止」同样会结束服务。如果通知消失，请重新打开应用恢复监听。建议用应用内的退出按钮代替从最近任务划掉。
- 开机、覆盖更新或重新打开应用时，会在已开启自动监听、权限齐全且系统允许的情况下尝试恢复。若系统限制后台运行，可在该应用的系统设置中检查自启动和电池策略；不需要全局关闭省电模式。
- 位置权限用于 Android 对 Wi-Fi 名称（SSID）和接入点标识的访问管控。应用不读取位置坐标、不主动扫描，不上传 Wi-Fi 标识或运行日志。
- 校园网使用同一个 Wi-Fi 名称覆盖多个区域时，服务会根据接入点标识、IPv4 地址或网关的变化识别漫游。链路稳定后才重新认证，不会仅凭旧接入点的联网状态跳过认证。
- 发现需要认证时，请求只走目标 Wi-Fi，不随移动数据的默认路由切换。后台监听已启用时，「立即登录」与自动认证使用同一个队列；网络超时等暂时错误会退避重试，明确的凭据错误会暂停。
- 以系统网络事件为主，另外用不会唤醒设备的低频本机复核补漏。复核不发探测包，不主动扫描，也不会开关 Wi-Fi。如果系统未报告接入点、地址、网关或验证状态变化，可以点「立即登录」手动触发。

## 安全说明

校园网参考接口通过 HTTP GET 发送认证参数时，账号和密码可能以明文出现在校园网链路中。应用不能为门户自身的 HTTP 协议增加传输加密。请先核对门户地址，并只在可信网络内使用；不要把已填写凭据的设备备份或日志分享给他人。卸载应用或清除数据会删除本地密文；Android Keystore 密钥不会导出。

默认门户地址填写为 `http://10.255.0.19`。仅填写域名或根路径时，应用会请求 `/drcom/login`，并在该路径后追加 `callback=dr1003`、`DDDDD`、`upass`、`0MKKey` 等认证参数；若填写了自定义路径，则沿用该路径。不同学校若使用不同认证协议，需要扩展 `CampusPortal`。

## 构建

使用 Android Studio 打开本目录即可。项目使用 Android Gradle Plugin 8.13.2、Gradle 8.13、Android SDK 36、JDK 17 或更高版本，以及 Google Material Components 1.14.0。

命令行构建：

```powershell
.\gradlew.bat assembleDebug
```

调试 APK 输出到 `app/build/outputs/apk/debug/app-debug.apk`。首次构建需要从 Google Maven 获取 Material Components 依赖。

### 签名发布包

1. 首次发布时，在 Git 工作区之外使用 `keytool -genkeypair -keystore release-key.jks -storetype JKS -alias aust-connectease -keyalg RSA -keysize 2048 -validity 10000` 生成签名密钥。为已发布的 APK 制作更新时，继续使用原密钥，不要重新生成。
2. 将 `keystore.properties.example` 复制到密钥所在目录并重命名为 `keystore.properties`，填写密钥库密码、别名和密钥密码。`storeFile` 相对于此配置文件的位置解析；若填写 Windows 绝对路径，请使用正斜杠。
3. 在项目根目录运行 `.\gradlew.bat assembleRelease "-PconnectEaseSigningProperties=D:/private/keystore.properties"`，把示例路径替换为实际配置文件的路径。若将配置文件放在项目根目录，可以省略 `-P` 参数。签名 APK 输出到 `app/build/outputs/apk/release/app-release.apk`。

请安全备份签名密钥和密码，不要将它们提交到 Git 或作为发布附件上传。未配置签名时，Release 构建只会生成未签名的 APK。调试版和发布版签名不同，不能直接覆盖安装；卸载调试版会清除应用内保存的配置。

## 许可

本项目按 MIT License 发布，详见 `LICENSE`。
