# 安理易连（AUST ConnectEase）

一个面向 Android 的轻量校园网自动认证应用。当前适配与 AUST-ConnectEase 参考项目相同的 Dr.COM GET/JSONP 登录接口。它不采集账号、不上传日志，也不要求 root、Magisk、LSPosed 或 Shizuku。

## 功能

- 用 Android Wi-Fi 网络回调监听网络变化，仅在匹配的 SSID 上尝试认证。
- 通过低优先级前台通知维持用户可见的监测服务，并支持重启后恢复。
- 无定时 ping、Wi-Fi 扫描、周期性探活或唤醒锁；失败时按 10 秒至 5 分钟退避重试。
- 账号、密码、运营商后缀和门户地址使用 Android Keystore 的 AES-GCM 加密后保存在应用私有空间。
- 支持常用运营商后缀及自定义后缀；用户可以修改 SSID 和认证 URL。
- Google Material 3 界面，在支持的 Android 版本上跟随系统动态配色。

## 安装与使用

1. 安装 APK 并打开应用。
2. 填写目标 Wi-Fi 名称、自己的账号和密码，选择运营商入口，并核对认证门户地址。
3. 点击“保存设置”，然后开启“自动监听并认证”。按系统提示授予精确位置权限；Android 13 及以上还需授予附近设备权限，自动监听还需通知权限，并保持系统定位服务开启。
4. 确认 Android 已保存校园 Wi-Fi 并允许系统自动连接。应用只处理认证，不会代替系统连接 Wi-Fi。

若只想临时认证，可填写配置后点“立即登录”。自动监听开启时，通知栏提供停止操作。

## 权限与后台运行

- 开启“自动监听并认证”后，应用会启动独立的 Android 前台服务，并在通知栏显示运行状态。关闭配置页面、按 Home 返回桌面或从最近任务中划掉应用，不会主动停止这个服务；可通过通知中的“停止”或应用内开关关闭。
- Android 的“强行停止”、系统任务管理器的“停止”操作、重启后厂商未允许自启动，都会中断后台服务。被强行停止后，通常需要用户重新打开应用；应用不能绕过 Android 或厂商的后台管控。
- 所有 Android 版本均需精确位置权限和开启的系统定位服务，Android 才会向应用提供当前 SSID；Android 13 及以上还需附近设备权限。Android 13 及以上的自动监听另需通知权限。
- Android 12 及以上的后台网络回调会显式请求系统提供位置敏感的 Wi-Fi 信息。应用只读取 SSID 在本机匹配目标网络，不读取坐标，也不会上传 Wi-Fi 信息或运行日志。
- 开机自动恢复依赖系统允许应用自启动。部分厂商（包括部分 OnePlus/OxygenOS 版本）会额外限制后台应用；若重启后未恢复，请在系统设置中允许本应用自启动，并将电池策略设为“不限制”。
- 前台服务需要常驻通知，这是 Android 维持可见后台任务的机制。应用不持有唤醒锁，屏幕关闭且没有网络事件时不会定时唤醒 CPU。
- 若认证状态在 Wi-Fi 始终连接的情况下失效，且系统没有报告网络状态变化，低功耗模式不会主动轮询门户；可手动点“立即登录”，或断开后重新连接 Wi-Fi。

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
