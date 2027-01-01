# SMS WebToolkit · 短信网页工具箱

一个本地/局域网使用的 Android 短信工具。PC 版通过 `adb shell content query` 读取设备短信，浏览器页面实时展示；并支持 **静默发送（root 设备走 root 通道；无 root 设备尝试 shell 通道，部分 ROM 不允许）**、多设备管理与远程设备（TCP）连接。Android 安装版定位为**单设备本机使用**，输入密码后直接进入短信页面。

## 功能

- **查看短信**：通过 `content://sms` 读取，无需 root（定制 ROM 受限时可切换 root 模式）
- **发送短信**：主界面直接发送，采用 **root 静默方式**（su + `app_process` 直调 isms），绕过厂商对 `SmsManager` 的 hook
- **多设备管理**（PC 版）：USB/模拟器 + TCP 远程设备，按会话切换
- **root 模式开关**：查看与发送均可按需启用 root
- **邮箱转发**（Android 安装版）：收到新短信自动通过 SMTP 发送到指定邮箱，支持 SSL/STARTTLS、关键词过滤与测试邮件（代码来源见下方「代码来源与致谢」）

## 两个版本

本项目提供两种运行形态，按你的需求选择：

| 版本 | 运行环境 | 是否需要电脑 | 下载 |
|------|---------|-------------|------|
| **PC 版**（本仓库） | 电脑 + Node.js | 需要 | `git clone` 或 [下载源码](https://github.com/2742692803/sms-webtoolkit/archive/refs/heads/main.zip) |
| **Android 安装版（APK）** | 手机（需 root） | **不需要** | 👉 [**下载 APK**](https://github.com/2742692803/sms-webtoolkit/releases/download/v2.0.5/sms-webtoolkit-app.apk) |

### Android 安装版（APK）

不想用电脑？直接安装 APK：以 root 权限部署常驻守护进程，App 只用于启动/停止服务和修改配置，网页用系统浏览器打开 `http://127.0.0.1:8080/`，**不需要 adb、不需要连接电脑**。

1. 在 [Releases 发布页面](https://github.com/2742692803/sms-webtoolkit/releases) 下载 [`sms-webtoolkit-app.apk`](https://github.com/2742692803/sms-webtoolkit/releases/download/v2.0.5/sms-webtoolkit-app.apk)（或本地执行 `./build-app.sh` 构建）
2. 安装并打开 App，首次点「启动/重启」时允许 root 授权（Magisk / KernelSU / APatch）
3. 点「🌐 浏览器打开」或直接访问 `http://<手机IP>:8080`，默认密码 `123456`

配置（端口、监听范围、安全入口、密码、开机自启）与启动/停止服务均在 App 内完成，详见 [APP.md](APP.md)。

> 想把本功能集成进完整的原生短信 App？见 [Fossify Messages 集成版](https://github.com/2742692803/Messages)（保留 Messages 全部功能，内置 WebToolkit 控制端，详见 [WEB_TOOLKIT.md](https://github.com/2742692803/Messages/blob/main/WEB_TOOLKIT.md)）。

## 快速上手（PC 版）

```bash
node server.js
```

浏览器打开 http://127.0.0.1:3000

> **默认密码 `123456`**，登录后可在「连接设备」页或主页面点击「🔑 修改密码」修改。
> 服务端不会主动提示当前是否仍在使用默认密码。

## 特点

- **三步流程**：密码登录 → 连接/选择设备 → 查看短信
- **多设备管理**：USB/模拟器与 TCP 远程设备共存，按会话独立切换
- **远程连接**：输入 IP 与端口即可连接手机，端口留空默认 `5555`
- **无需 root**：直接调用 Android `content://sms` 内容提供者
- **局域网可用**：默认监听 `0.0.0.0`
- **密码保护**：默认密码登录，登录后可修改；5 次失败锁定 60 秒
- **零依赖**：仅使用 Node.js 内置模块，无需 `npm install`

> ⚠️ **安全提醒**：服务默认以明文 HTTP 暴露到局域网，且能读取全部短信（含验证码）。
> 请及时修改默认密码，不要在不可信网络下运行。

## 环境要求

- Node.js 16+
- `adb`（Android SDK Platform Tools）
- 目标设备已开启调试并授权

## 使用流程

页面共三步：

1. **输入密码**（首次为 `123456`）
2. **连接设备**：填写设备 IP 与端口，或从已发现/已保存的列表里选一个
3. **查看短信**

### 手机端准备（远程连接）

```bash
# 手机与电脑同一局域网，先开启 TCP 调试
adb tcpip 5555

# 之后在网页里填手机 IP，端口留空即可（默认 5555）
```

> 部分手机重启后需重新执行 `adb tcpip 5555`。
> 若连接提示「未授权」，请在手机上确认调试授权弹窗。

### 无线调试（Android 11+，免 USB、免 `adb tcpip`）

网页「设备管理」面板新增 **📡 无线调试** 区块：

1. 手机：开发者选项 → 开启 **无线调试**（与电脑同一局域网）
2. 网页点 **「🔍 扫描设备」**：通过 mDNS（`_adb-tls-connect` / `_adb-tls-pairing`）自动发现设备
   - 标记「可直接连接」的服务：点「连接」即可加入设备列表
   - 标记「待配对」的服务：点「配对」→ 手机在无线调试页点「使用配对码配对设备」→ 在弹窗填入显示的地址与 6 位配对码
3. 配对成功后自动查找连接端口并连接；未自动找到时按提示用「添加新设备」手动连接


## 配置项

| 变量 | 默认值 | 说明 |
|------|--------|------|
| `PORT` | `3000` | 监听端口 |
| `HOST` | `0.0.0.0` | 监听地址。设为 `127.0.0.1` 则仅本机可访问 |
| `DATA_DIR` | 项目目录 | 凭证与设备清单存放位置 |
| `ADB_DEVICE` | 空 | 预置一个 TCP 设备，格式 `IP:端口` |
| `SAFE_ENTRY` | 空（关闭） | 安全入口，见下节 |

示例：

```bash
PORT=8080 HOST=127.0.0.1 node server.js
ADB_DEVICE=192.168.1.50:5555 node server.js
SAFE_ENTRY=1 node server.js   # 开启随机安全入口
```

### 安全入口（类似 1Panel，默认关闭）

登录后点主页面右上角「🔒 安全入口」，在网页里开启/关闭/重置/自定义入口。
**仅未登录时需要**：未登录时不带专属路径访问一律 404，防公网扫描；
访问 `/<入口>` 登录成功后自动跳回根域名，之后正常使用无需入口前缀。
登录过期或退出后会自动跳回安全入口，详见 [DEPLOY.md](DEPLOY.md)。

### API Token（与安全入口共存）

登录后点右上角「API Token」可随机生成**多个** token，逐条删除或一键清空，每条都附带可复制的 `curl` 测试命令。外部程序调用 `/api/*` 时带上任一 `Authorization: Bearer <token>` 或 `X-API-Token: <token>`，**无需关心安全入口**。
详见 [API.md](API.md)。

## 部署

完整部署说明（后台运行、端口配置、面板部署、排错）见 [DEPLOY.md](DEPLOY.md)。

## 多设备管理

- **本地设备**（USB / 模拟器）：由 `adb devices` 自动发现，只读展示
- **TCP 设备**：由你在页面添加，保存在 `.devices.json`，重启后自动重连

每个登录会话独立记录「当前选中设备」，多人同时使用互不干扰。

设备操作：

| 操作 | 说明 |
|------|------|
| 使用 | 切换当前会话的设备 |
| 移除 | 仅 TCP 设备可移除，同时断开 adb 连接 |

## 接口

除 `/api/auth/status` 和 `/api/login` 外，所有接口都需要有效会话（Cookie）。

完整的接口参数、返回格式与 `curl` 命令行示例见 **[API.md](API.md)**。

简要列表：

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/auth/status` | 探测当前是否已登录 |
| POST | `/api/login` | 登录，获取 Cookie |
| POST | `/api/logout` | 退出登录 |
| POST | `/api/password` | 修改密码 |
| GET / POST / DELETE | `/api/devices` | 设备列表 / 连接 TCP 设备 / 移除设备 |
| POST | `/api/devices/select` | 选中设备 |
| POST | `/api/devices/rename` | 重命名 TCP 设备 |
| POST | `/api/devices/root` | 切换 root 查询模式 |
| GET | `/api/device/info` | 当前设备信息 |
| GET | `/api/device/adb-info` | adb 路径诊断 |
| GET | `/api/sms` | 会话列表（合并同一号码） |
| GET | `/api/conversation` | 指定号码的完整对话 |
| POST | `/api/sms/send` | 静默发送（root 设备走 root 通道）短信 |

## 安全说明

本项目按「可信局域网内自用」设计：

1. **明文传输**：默认 HTTP，无 TLS。公共网络下请把 `HOST` 设为 `127.0.0.1`
2. **默认密码**：初次为 `123456`，服务端不会提示是否仍为默认，请立即修改
3. **无 IP 限制**：任何能访问端口的人都可进入登录页，建议配合防火墙收窄网段
4. **会话有效期**：12 小时；改密码会使其它设备登录失效
5. **输入校验**：设备 IP 与端口做严格格式校验，拒绝 shell 元字符，避免命令注入

### 敏感文件

| 文件 | 内容 | 是否入库 |
|------|------|----------|
| `.auth.json` | 密码盐与 scrypt 哈希 | 否（已忽略） |
| `.devices.json` | 已保存的设备 IP 清单 | 否（已忽略） |

两者均以 `0600` 权限写入，分发项目时不会带走你的密码和设备地址。

## 目录结构

```
sms-viewer/
├── server.js      # 后端：认证、设备管理、adb 查询与 root 静默发送
├── index.html     # 前端：登录 / 连接设备 / 短信列表 / 发送
├── assets/
│   └── SmsSender.dex  # 内置发送类（app_process 加载，root 直调 isms）
├── app/           # Android 安装版源码（纯原生控制端）
│   └── src/main/java/com/smswebtoolkit/app/MainActivity.java
├── app-payload/   # App 内置 root 守护进程（打进 APK 的 assets/payload.zip）
│   ├── bin/             # 请求处理器与服务启停
│   ├── lib/core.sh      # HTTP/认证/短信解析
│   ├── webroot/index.html  # 手机端前端
│   └── assets/SmsSender.dex
├── build-app.sh   # Android APK 构建脚本
├── APP.md         # Android 安装版说明
├── API.md         # API 文档（命令行调用）
├── DEPLOY.md      # 部署指南
├── LICENSE        # MIT
├── .gitignore
└── README.md
```

## 已知限制

- 依赖 `adb`，设备掉线时查询会报错（有 25 秒超时保护）
- 短信按设备默认顺序返回（通常时间倒序），未做服务端排序
- 关键词过滤在 Node 侧完成，全量数据先读入内存
- 本地设备（USB/模拟器）不支持重命名，仅 TCP 设备可命名

## 代码来源与致谢

Android 安装版的 **邮箱转发功能**（`app/src/main/java/com/smswebtoolkit/app/SmtpClient.java`、`SmsForwardReceiver.java` 及相关配置界面）移植自开源项目 **[SmsForwarder（短信转发器）](https://github.com/pppscn/SmsForwarder)** 的邮箱转发设计与实现思路（作者 pppscn，BSD 许可）。原项目使用 Kotlin 与 javax.mail 生态，本项目中为满足纯 `javac` 无第三方依赖的构建方式，以纯 Java 重新实现了 SMTP 客户端（支持 SSL/STARTTLS、AUTH LOGIN、base64 正文编码）。

感谢原项目对短信转发场景的开源贡献。

## 许可

[MIT](LICENSE)

本工具能读取设备全部短信（含验证码），仅供个人学习与自用。使用者需自行确保符合当地法律法规。
