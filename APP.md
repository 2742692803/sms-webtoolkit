# Android 安装版（APK）

把「短信网页工具箱」做成可直接安装的 Android App，无需电脑 adb：安装后申请 root、部署并启动常驻守护进程，App 内嵌 WebView 直接访问本机 Web 界面。

## 工作方式

```
APK 安装
   │
   ├─ 申请 root（su，支持 Magisk / KernelSU / APatch）
   ├─ 解压内置 payload.zip → /data/adb/sms-webtoolkit/
   │    ├─ bin/start.sh、handler.sh、stop.sh
   │    ├─ lib/core.sh
   │    ├─ webroot/index.html
   │    └─ assets/SmsSender.dex
   ├─ root 启动常驻守护进程（setsid nc -L -p 8080 sh bin/handler.sh）
   │    └─ 独立于 App 生命周期，退出 App 后继续运行
   └─ WebView 打开 http://127.0.0.1:8080/
```

内核短信查询与发送逻辑完全复用安卓模块版（`module/`），构建时由 `build-app.sh` 自动打进 `assets/payload.zip`，不重复实现。

## 前提

- 已 root 的 Android 设备（Magisk / KernelSU / APatch，能提供 `su`）
- 手机上允许 `su` 授权弹窗（首次打开 App 时点允许）
- 守护进程默认监听 `0.0.0.0:8080`（与模块版一致）

## 构建

需要 JDK 17+、Android SDK `platforms/android-34` 与 `build-tools/34.0.0`：

```bash
./build-app.sh
# 生成 sms-webtoolkit-app.apk（自签名，v1/v2/v3）
```

脚本会自动探测 `$HOME/.sdkman/candidates/java/*`、`$HOME/cmdline-tools` 等常见路径，也可用环境变量指定：

```bash
JAVA_HOME=/path/to/jdk ANDROID_SDK=/path/to/sdk ./build-app.sh
```

首次构建会在 `app/release.keystore` 生成自签名密钥（已加入 `.gitignore`）；保留该文件可保证后续重建签名一致、支持覆盖升级安装。

## 安装

```bash
adb install -r sms-webtoolkit-app.apk
```

或把 APK 传到手机上直接点击安装。

## 界面与操作

顶部控制条：

| 按钮 | 功能 |
|------|------|
| 重启服务 | 重新执行 `bin/start.sh` 并刷新页面 |
| 停止服务 | 执行 `bin/stop.sh`，结束守护进程 |
| 日志 | 查看 `server.log` 最后 60 行 |
| 开机自启 | 写入/删除 `/data/adb/service.d/sms-webtoolkit.sh`（Magisk/KernelSU 开机自动拉起） |

状态栏显示 root 授权与服务状态；未获得 root 时会弹出提示并可重试。

## 与模块版 / 电脑版的关系

- **数据目录共用**：均使用 `/data/adb/sms-webtoolkit`（密码、会话、设备清单、安全入口配置）。
- **端口冲突**：App 版与 Magisk/KernelSU 模块版默认同为 8080，不要同时启用；`start.sh` 会先停止旧实例。
- **安全入口**：与电脑版一致，仅未登录时需要；登录成功后自动跳回根域名，之后无需入口前缀。
- **电脑版 `server.js`**：通过 adb 连接并控制设备，适合从电脑上批量管理；App 版直接在手机本机运行。

## 排错

- 提示「未获得 root 权限」：确认 Magisk/KernelSU 已授予本 App root，或检查 `su -c id` 是否返回 `uid=0`。
- 提示「服务未监听 8080 端口」：点「日志」查看 `server.log`；常见原因是 `nc -L` 不可用或端口被占用。
- 页面打不开：确认守护进程在运行（`ps -A | grep nc`），并允许 App 访问 `127.0.0.1`。
