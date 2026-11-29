# Cloudflare Tunnel for Android

一个把 [Cloudflare Tunnel](https://github.com/cloudflare/cloudflared) 移植到 Android 的开源项目：在手机进程内运行 cloudflared 引擎，把本机端口（或 ADB TCP 端口）通过 Cloudflare 暴露到公网，**无需账号、无需公网 IP、无需 root（Quick Tunnel）/ 可选 root（ADB 模式）**。

> 作者抖音：ftop学长
> 基于 cloudflared 开源项目二次开发。当前版本 v2.6.4（versionCode 21）。

## 核心价值与应用场景

本项目解决的核心问题是：**让一台处于 NAT / 防火墙之后的 Android 真机，无需公网 IP、无需自建中转服务器，即可被云端安全访问**。借助 Cloudflare 全球边缘网络与加密隧道，把设备的 **ADB（Android Debug Bridge）通道**安全地暴露到公网，从而支撑以下场景：

- **AI 驱动的远程真机调试**：APP 复制出的连接指令内含隧道域名与一键连接命令，云端 AI Agent 粘贴即可执行 `adb connect`，进而对真机下发 shell 命令、安装/卸载应用、抓取 `logcat`、截图录屏、模拟交互——把"AI 操控真机"从概念变成可复制粘贴的一条命令。
- **云端逆向与动态分析**：在不物理接触设备的前提下，从云端对目标应用进行动态调试、运行时行为观测、进程与文件系统检视；配合抓包工具可进一步做网络流量分析。适合移动端安全研究与自动化审计流程。
- **远程设备运维与自动化测试**：设备农场、CI/CD 流水线中，远端任务可直连真机执行 UI 自动化、兼容性测试与批量操作，无需设备处于同一局域网。
- **通用内网穿透**：除 ADB 外，也可把任意本机 TCP 端口映射为 `https://xxx.trycloudflare.com`，作为轻量、零配置的临时内网穿透工具。

**安全性设计**：Quick Tunnel 模式无需注册 Cloudflare 账号、不暴露设备真实 IP；流量全程经由 Cloudflare TLS 加密隧道传输；ADB 仍保留原生 RSA 授权握手——首次连接需在设备屏幕点击「允许 USB 调试」，未授权设备无法通过 `adb devices` 认证。

## 下载发行版（已编译，直接安装）

不想自己编译？直接下载签名 APK 安装即可：

| 文件 | 说明 | 下载 |
|---|---|---|
| `CloudflaredTunnel-v2.6.4.apk` | 已签名发行版，安装即用 | [点此下载](https://gitee.com/ftop/cloudflared-android/releases/download/v2.6.4/CloudflaredTunnel-v2.6.4.apk) |
| `CloudflaredTunnel-source-2.6.4.zip` | 完整源码打包 | [点此下载](https://gitee.com/ftop/cloudflared-android/releases/download/v2.6.4/CloudflaredTunnel-source-2.6.4.zip) |
| `cloudflared-linux-amd64` | 云服务器版（Linux amd64，已压缩，9.7MB），用于 `cloudflared access tcp` | [点此下载](https://gitee.com/ftop/cloudflared-android/releases/download/v2.6.4/cloudflared-linux-amd64) |
| `libcloudflared-arm64-v8a.so` | Go 引擎（arm64-v8a），放入 `app/src/main/jniLibs/arm64-v8a/` 可直接打包 | [点此下载](https://gitee.com/ftop/cloudflared-android/releases/download/v2.6.4/libcloudflared-arm64-v8a.so) |
| `libcloudflared-armeabi-v7a.so` | Go 引擎（armeabi-v7a），放入 `app/src/main/jniLibs/armeabi-v7a/` 可直接打包 | [点此下载](https://gitee.com/ftop/cloudflared-android/releases/download/v2.6.4/libcloudflared-armeabi-v7a.so) |

APK SHA-256：`c0a7761ef7254f43afda10a9862a61e3c87e28f8e00abc0dae461d9de419517b`

> 提示：如果不想自行编译 Go 引擎，直接下载上面两个 `.so` 按注释里的路径放进 `jniLibs`，即可跳过「编译指南 · 第 1 步」直接构建 APK。

### 运行截图

| 启动页 | 主界面 |
|---|---|
| ![启动页](https://gitee.com/ftop/cloudflared-android/raw/master/screenshots/01-splash.jpg) | ![主界面](https://gitee.com/ftop/cloudflared-android/raw/master/screenshots/03-main.jpg) |

<details>
<summary>帮助与关于</summary>

![帮助与关于](https://gitee.com/ftop/cloudflared-android/raw/master/screenshots/02-help.jpg)

</details>

---

## 功能特性

- **Quick Tunnel（快速隧道）**：一键把本机端口暴露成 `https://xxx.trycloudflare.com` 公网地址，无需 Cloudflare 账号。
- **Token Tunnel（具名隧道）**：填入 Zero Trust 控制台的 Tunnel Token，连接你自己的具名隧道。
- **Root 模式 + ADB over TCP**：设备已 root 时，一键执行
  `setprop service.adb.tcp.port 5555` / `stop adbd` / `start adbd`，
  让本机 adbd 监听 TCP 5555，再配合 TCP 隧道，实现**云端 ADB 远程调试**。
- **进程内引擎**：cloudflared 用 Go 编译成 c-shared `.so`，通过 JNI 在本进程 `dlopen` 加载，
  绕开 Android 的 `noexec` 限制，不需要外部可执行文件。
- **前台服务 + 看门狗**：前台 Service + WakeLock + `START_STICKY` + 自动重启，切后台/被杀后自动恢复。
- **实时日志**：日志写入文件，UI 轮询读取并瀑布式滚动显示，自动抓取隧道地址并复制。

---

## 技术原理

1. **Go 引擎层**：cloudflared 用 Go 1.27.4 以 `-buildmode=c-shared` 交叉编译为
   `libcloudflared.so`（arm64-v8a / armeabi-v7a），导出一组 JNI 函数
   （`version/init/setLogFile/run/startQuick/startToken/stop/isRunning`）。
2. **JNI 桥接层**：`CloudflaredNative.java` 通过 `System.loadLibrary("cloudflared")` 加载 `.so`，
   声明 native 方法。
3. **Java 管理层**：`TunnelManager` 负责启停、日志轮询、地址抓取、看门狗；
   `TunnelService` 是前台服务；`RootManager` 封装 `su` 命令；`MainActivity` 负责 UI。
4. **网络层**：Go 侧使用纯 Go DNS resolver + 公共 DNS fallback，避免 IPv6 本地 DNS
   （`[::1]:53`）不可用的问题。

---

## 目录结构

```
cloudflared-android/
├── app/
│   ├── build.gradle                  # 应用级构建配置（签名可选）
│   └── src/main/
│       ├── java/com/tunnel/cloudflared/
│       │   ├── CloudflaredNative.java # JNI 声明
│       │   ├── TunnelManager.java     # 引擎管理/日志/看门狗
│       │   ├── TunnelService.java     # 前台服务
│       │   ├── RootManager.java       # su / adbd TCP 封装
│       │   ├── MainActivity.java      # 主界面
│       │   └── SplashActivity.java    # 启动页
│       ├── jni/
│       │   └── cloudflared_bridge.go.example  # JNI 桥接 Go 源码模板
│       ├── jniLibs/                   # .so 引擎目录（源码树不含二进制；预编译版见 Release 附件）
│       └── res/                       # 布局/资源
├── build.gradle                      # 根构建配置（AGP 8.13.0）
├── settings.gradle                   # 仓库镜像配置（国内可用）
├── gradle/wrapper/                   # Gradle Wrapper（8.9，腾讯云镜像）
└── README.md
```

---

## 编译指南

### 环境要求

- JDK 17+
- Android SDK（compileSdk 35、Build Tools 35.x）、NDK 27.2.12479018
- Go 1.27.4+（用于编译 cloudflared 引擎）

### 第 1 步：编译 cloudflared 引擎（生成 .so）

Git **仓库源码树**不包含预编译的 `.so`（体积约 77MB，不适合纳入版本控制），但**Release 附件已提供编译好的 arm64-v8a / armeabi-v7a 两个 `.so`**（见文首下载表格）。下载后放进对应 `jniLibs/<ABI>/` 目录即可直接打包，跳过本步骤。只有当你想从零自行编译引擎时，才需要按以下步骤操作：

```bash
# 1. 准备 Go 模块
cd app/src/main/jni
cp cloudflared_bridge.go.example cloudflared_bridge.go
go mod init cloudflared-android-bridge
go get github.com/cloudflare/cloudflared/cmd/cloudflared@latest

# 2. 交叉编译 arm64-v8a
export NDK=/opt/android-sdk/ndk/27.2.12479018
export CC=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android27-clang
GOOS=android GOARCH=arm64 CGO_ENABLED=1 \
  go build -buildmode=c-shared -o ../jniLibs/arm64-v8a/libcloudflared.so .

# 3. 交叉编译 armeabi-v7a
export CC=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/armv7a-linux-androideabi27-clang
GOOS=android GOARCH=arm CGO_ENABLED=1 \
  go build -buildmode=c-shared -o ../jniLibs/armeabi-v7a/libcloudflared.so .
```

> 说明：`cloudflared_bridge.go.example` 是桥接模板，`runCloudflared` 里对上游 cloudflared
> 入口的调用需按你锁定的上游版本 API 调整（不同版本入口函数名有差异）。

### 第 2 步：构建 APK

```bash
# 配置本地 SDK 路径
echo "sdk.dir=/你的/Android/Sdk 路径" > local.properties

# 构建
./gradlew assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

不配置签名时自动使用 debug 签名，开箱即构建。若要正式签名，在 `gradle.properties` 配置：

```properties
RELEASE_KEYSTORE=release.keystore
RELEASE_STORE_PASSWORD=你的密码
RELEASE_KEY_ALIAS=你的别名
RELEASE_KEY_PASSWORD=你的密码
```

仓库镜像已配置为腾讯云/阿里云，国内网络可直接构建。

---

## 使用方法

### Quick Tunnel

1. 打开 App，选择「快速隧道」。
2. 输入本地端口（如 HTTP 服务端口），点「启动隧道」。
3. 自动复制生成的 `https://xxx.trycloudflare.com` 地址，浏览器打开即可访问本机服务。

### Root 模式 + 云端 ADB

1. 设备需已 root（Magisk / KernelSU），在 App 里开启 Root 模式。
2. 点「启动隧道」，App 自动开启 ADB over TCP 5555 并建立 TCP 隧道。
3. App 复制的内容包含隧道地址和一段给 AI 的 ADB 连接指令。
4. 在云端电脑依次执行：
   ```bash
   # 从码云 Release 下载 cloudflared（默认已配置，见 strings.xml 的 tool_download_cmd）
   curl -fL -o /usr/local/bin/cloudflared "https://gitee.com/ftop/cloudflared-android/releases/download/v2.6.4/cloudflared-linux-amd64" && chmod +x /usr/local/bin/cloudflared
   # 建立隧道
   cloudflared access tcp --hostname <你的隧道域名> --url localhost:5555
   # 另一个终端
   adb connect localhost:5555
   ```
5. 若 `adb devices` 显示 `unauthorized`，在手机屏幕点「允许 USB 调试」授权。

> 工具下载直链由 `app/src/main/res/values/strings.xml` 的 `tool_download_cmd` 配置，
> 请改成你自己的发布地址；留空则提示词只写通用下载说明。

---

## 免责声明

- 本项目仅用于学习、研究和个人合法用途，请遵守 Cloudflare 服务条款及当地法律法规。
- Root 模式和 ADB 远程调试会开放设备调试端口，请仅在可信网络环境下使用，注意安全。
- 作者不对使用本项目造成的任何损失负责。

## 许可证

本项目采用 **MIT License**，详见 [LICENSE](LICENSE)。
cloudflared 上游项目版权归 Cloudflare 所有，遵循其自身许可证。
