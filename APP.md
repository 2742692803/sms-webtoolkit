# Android 安装版（APK）

把「短信网页工具箱」做成可直接安装的 Android App，无需电脑 adb：安装后申请 root、部署并启动常驻守护进程。**App 只负责启动服务与修改配置，不内嵌 WebView**，网页通过系统浏览器访问。

## 工作方式

```
APK 安装
   │
   ├─ 申请 root（su，支持 Magisk / KernelSU / APatch）
   ├─ 有 root：解压内置 payload.zip → /data/adb/sms-webtoolkit/
   │    ├─ bin/start.sh、handler.sh、stop.sh
   │    ├─ lib/core.sh
   │    ├─ webroot/index.html
   │    └─ assets/SmsSender.dex
   │    └─ root 启动常驻守护进程（setsid nc -L -p 8080 sh bin/handler.sh）
   │       └─ 独立于 App 生命周期，退出 App 后继续运行
   │    └─ 点「🌐 浏览器打开」调用系统浏览器访问 http://127.0.0.1:<端口>/
   └─ 无 root：同样正常进入 App，显示状态说明，可点「⚙ 配置」修改并保存配置；
      获得 root 授权后点「启动/重启」即应用配置并启动守护进程
```

内核短信查询与发送逻辑来自 `app-payload/`，构建时由 `build-app.sh` 自动打进 `assets/payload.zip`。

## 前提

- **免 root 模式**：以普通应用权限查询短信（ContentResolver）、发送短信（系统 SmsManager，需在「🛡 权限」授予 SEND_SMS）；root 模式部署守护进程与静默发送（需 `su`）
- 手机上允许 `su` 授权弹窗（首次打开 App 时点允许）
- 守护进程默认监听 `0.0.0.0:8080`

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
| ⚙ 配置 | 端口、监听范围、密码、安全入口、开机自启（root） |
| 🔄 运行模式 | 切换 自动 / 强制 root / 强制免 root（见下） |
| 🛡 权限 | 查看并授权 READ_SMS、忽略电池优化、通知权限、悬浮窗、root 授权，支持「一键申请全部」 |
| 🎨 名称与图标 | 自定义桌面快捷方式的名称和图标（名称任意填写，图标可从相册选择）|
| 📧 邮箱转发 | 新短信自动转发到指定邮箱（SMTP 配置、SSL/STARTTLS、关键词过滤、测试邮件与转发日志）|
| 启动 | 检测 root → 部署并启动守护进程（无 root 时重新请求授权） |
| 停止 | 执行 `bin/stop.sh`，结束守护进程 |
| 🌐 浏览器打开 | 调用系统浏览器打开 `http://127.0.0.1:<端口>/`；若配置了安全入口则自动带上 `/<入口>/`，直接打开登录页 |
| 日志 | root 模式查看守护进程 `server.log` 最后 60 行；免 root 模式查看 AppHttpServer 写入私有数据目录的 `server.log` 最后 60 行 |

**「⚙ 配置」面板**（无 root 时也可修改并保存到本机，获得 root 启动服务时自动应用）：

| 配置项 | 说明 |
|--------|------|
| 服务端口 | 写入 `config.conf` 的 `PORT`，显示与「🌐 浏览器打开」同步使用新端口 |
| 监听所有网卡 | 写入 `config.conf` 的 `BIND_ALL`（关闭则仅 `127.0.0.1`） |
| 新访问密码 | 按 `auth.conf` 的 salt 计算 SHA-256 写入，留空表示不修改 |
| 开机自启（root） | 仅控制写入/删除 `/data/adb/service.d/sms-webtoolkit.sh`（系统开机时由 root 启动服务），不影响进入应用时是否自动启动 |
| 后台保活悬浮窗 | 免 root 模式是否显示 1px 透明悬浮窗（默认开） |
| 划出后不在后台（最近任务）显示 | 从应用划回桌面后，是否从最近任务/后台列表隐藏本应用（`setExcludeFromRecents`，默认关） |
| 进入应用自动启动服务 | 打开应用或从后台回到应用时，若服务未运行则自动启动（root / 免 root 模式都生效，默认关） |
| 手动停止优先 | 点「停止」后，即使「进入应用自动启动服务」已开启，也不会再自动拉起；点「启动」后恢复 |

安全入口已合并进「⚙ 配置」面板：输入框 +「设置」设置自定义入口（3–64 位字母/数字/下划线/连字符），「随机入口」生成 10 位随机入口，「关闭入口」清空。仅未登录访问网页时需要，与 API Token 共存。
## 桌面图标显示（默认隐藏）

安装后**桌面不显示应用图标**：主入口只保留 `CATEGORY_INFO` 的隐藏 intent-filter，可通过系统 **设置 → 应用管理 → 信息 → 打开** 进入应用。

在应用内 **「🎨 名称与图标」** 窗口中勾选 **「在桌面显示应用图标（默认不显示）」** 即可启用/隐藏桌面图标（通过 `PackageManager.setComponentEnabledSetting` 启用/禁用 `.LauncherIcon` 别名，桌面刷新后生效）。

## 自定义名称与图标

点「🎨 名称与图标（桌面快捷方式）」：
- 名称：任意填写，用于桌面快捷方式显示
- 图标：点「选择图片」从相册选择（自动缩放到 256px 存到 `files/custom_icon.png`），或点「默认图标」恢复
- 点「保存并添加到桌面」：通过 `ShortcutManager.requestPinShortcut` 弹出系统确认框添加桌面快捷方式；已添加过的会直接更新

安卓不允许普通应用直接修改系统设置里显示的应用名，所以通过桌面固定快捷方式实现自定义；应用本身的图标已设置为内置的蓝色聊天图标。

## 权限

首次启动会自动申请 `READ_SMS`（读取短信）与「忽略电池优化」（后台常驻）；之后可通过 **🛡 权限** 界面随时检查状态、逐项授权或「一键申请全部」：

| 权限 | 用途 |
|------|------|
| 读取短信 `READ_SMS` | 免 root 模式查询短信必需；root 模式不需要 |
| 忽略电池优化 | 防止系统冻结守护进程，保证网页与 API 随时可用 |
| 通知权限 `POST_NOTIFICATIONS` | 免 root 模式以前台服务常驻时显示常驻通知 |
| 悬浮窗 `SYSTEM_ALERT_WINDOW` | 免 root 模式显示 1px 全透明、不可点击的悬浮窗，保持进程可见避免被系统冻结（可在「⚙ 配置」关闭「后台保活悬浮窗」） |
| Root 授权 `su` | root 模式部署守护进程与静默发送短信必需；免 root 模式不需要 |

应用不再检查是否为默认短信 App，免 root 模式仅依赖 `READ_SMS`。

免 root 模式启动服务时会同时启动前台服务（通知栏常驻「Web 服务运行中」）并在桌面显示一个 **1px 全透明、不可聚焦、不可触摸** 的悬浮窗（需在「🛡 权限」中授权悬浮窗），不影响用户任何点击操作。ColorOS 的「超级冻结」会无视前台服务直接冻结后台进程，而有可见悬浮窗时进程处于 floatWindow 重要级别不会被冻结；停止服务时悬浮窗与前台服务同步结束。「⚙ 配置」中新增「后台保活悬浮窗（免 root，透明不阻挡点击）」开关，默认开启，可随时关闭/开启。

## 运行模式（root / 免 root）

控制页「🔄 运行模式」提供三种模式（保存到本机）：

| 模式 | 行为 |
|------|------|
| 自动（默认） | 有 root 授权用 root 守护进程，否则用 App 内置 `AppHttpServer` 以普通应用权限运行 |
| 强制 root | 部署到 `/data/adb/sms-webtoolkit`，root 守护进程 |
| 强制免 root | 不申请 root：App 内置 HTTP 服务监听端口，用 `ContentResolver.query("content://sms")` 读取短信，数据目录为 App 私有 `filesDir/sms-webtoolkit-data` |

免 root 模式无 shell 日志；状态区会显示「运行模式」「短信查询模式」。

## 与电脑版的关系

- **安全入口**：与电脑版一致，仅未登录时需要；登录成功后自动跳回根域名，之后无需入口前缀。
- **API Token**：与电脑版一致，网页登录后点「API Token」可随机生成多个 token，逐条删除/清空；外部调用 `/api/*` 带任一 `Authorization: Bearer <token>` 或 `X-API-Token` 即可，与安全入口共存、无需关心安全入口前缀；token 保存在 `/data/adb/sms-webtoolkit/.api_tokens`。
- **电脑版 `server.js`**：默认端口 3000，通过 adb 连接并控制设备，适合从电脑上批量管理；App 版默认端口 8080，直接在手机本机运行。
- **数据目录各自独立**：App 版守护进程使用 `/data/adb/sms-webtoolkit`（密码、会话、安全入口配置），电脑版使用项目目录或 `DATA_DIR`。

## 集成到 Fossify Messages

本 App 的守护进程与控制端也已集成进 Fossify Messages，可直接使用完整原生短信 App（含 MMS、备份、拦截、主题等）并内置「设置 → Web service & API」入口：

- 仓库：<https://github.com/2742692803/Messages>
- 集成说明：<https://github.com/2742692803/Messages/blob/main/WEB_TOOLKIT.md>
- 中文文档：<https://github.com/2742692803/Messages/blob/main/README_CN.md>

两个版本共用 `/data/adb/sms-webtoolkit` 与 8080 端口，不要同时启用。

## 排错

- 状态栏显示「未获得 root」：App 仍可进入并修改配置；确认 Magisk/KernelSU 已授予本 App root 后点「启动/重启」，或检查 `su -c id` 是否返回 `uid=0`。
- 提示「服务未监听 8080 端口」：点「日志」查看 `server.log`；常见原因是 `nc -L` 不可用或端口被占用。
- 浏览器打不开：确认守护进程在运行（`ps -A | grep nc`）；若配置了安全入口，未登录时需先访问 `http://127.0.0.1:<端口>/<入口>` 登录。
