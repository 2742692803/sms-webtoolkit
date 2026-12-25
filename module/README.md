# SMS WebToolkit 模块说明

> ⚠️ **测试状态提醒**：本模块**未在完整的 Magisk / KernelSU 安装环境中做端到端测试**。
> 开发过程中仅在真机上把模块文件部署到临时目录、手动启动 HTTP 服务验证了各接口
> （会话合并、会话详情、发送参数校验、dex 加载、日期格式等），**未验证**
> 模块安装脚本、开机自启、权限配置在真实管理器中的完整流程。
> 请自行评估风险，安装前建议先备份。如遇到问题请提交 Issue。

一个在 Android 手机本地运行的短信收发网页服务。基于 root 权限直接查询系统短信数据库，**不依赖 adb，不需要连接电脑**。

功能与 PC 版一致：

- **会话列表**：同一号码的短信合并为一条，显示最新消息与消息数
- **会话视图**：点击号码查看完整对话（时间线气泡），可展开单条详情
- **快捷回复**：会话内直接回复，用 root 静默发送（无需 SEND_SMS 权限）
- **多端适配**：手机浏览器表格布局已优化

> 发送功能需要设备已 root（su 可用）且插有有效 SIM 卡。核心发送类 `SmsSender.dex` 已内置，**无需安装任何 App**。

## 下载

👉 **[Releases 发布页面下载](https://github.com/2742692803/sms-webtoolkit/releases)**

最新版本：`sms-webtoolkit-v1.4.0.zip`（约 17 KB）

核对校验和：

```
sha256: 7d0d06971abb6ffe25fe1719bcc72c847241e42fdd45f792c680220d64cacc54
```

> 另有 [PC 版](https://github.com/2742692803/sms-webtoolkit)：在电脑上运行，用 adb 连接手机。
> 两者功能一致，按需选择。

## 安装

> 💡 安装脚本会自动检测并移除旧版模块（`sms_viewer`），无需手动卸载。旧配置也会自动迁移到新数据目录。

1. 从发布页面下载 `sms-webtoolkit-v1.4.0.zip`
2. 打开 KernelSU / Magisk 管理器
3. 「模块」→「从本地安装」→ 选择 zip
4. 重启手机

## 使用

重启后服务自动启动，浏览器访问：

```
http://127.0.0.1:8080          # 手机本机
http://<手机局域网IP>:8080      # 同一 WiFi 下的其它设备
```

**默认密码：`123456`**，登录后可在「连接设备」页或主页面点「🔑 修改密码」修改。

### 从 KernelSU 直接打开（WebUI）

在 KernelSU 管理器 → 模块 → SMS WebToolkit 详情页，点击 **WebUI 按钮**，会自动跳转到短信工具箱界面，无需手动输入地址。

> 前提：模块已启用且手机已重启（服务开机自启）。若按钮打开后提示「服务尚未启动」，请确认模块状态。

## 配置

配置文件：`/data/adb/sms-webtoolkit/config.conf`

```sh
PORT=8080        # 监听端口
BIND_ALL=1       # 1=局域网可访问，0=仅本机
SAFE_ENTRY=      # 安全入口，默认空=关闭；设为 1 自动生成随机路径，或自定义路径
```

启用 `SAFE_ENTRY` 后，访问必须带 `/<入口>` 前缀，否则 404，可防止公网扫描。
安装/重启时会自动更新 KernelSU WebUI 跳转地址，点 WebUI 按钮即可直接进入。

修改后需重启服务或重启手机：

```sh
su -c 'sh /data/adb/modules/sms_webtoolkit/bin/stop.sh'
su -c 'sh /data/adb/modules/sms_webtoolkit/bin/start.sh'
```

## 手动控制

```sh
su -c 'sh /data/adb/modules/sms_webtoolkit/bin/start.sh'   # 启动
su -c 'sh /data/adb/modules/sms_webtoolkit/bin/stop.sh'    # 停止
```

## 数据存放

| 路径 | 内容 |
|------|------|
| `/data/adb/sms-webtoolkit/auth.conf` | 密码盐与哈希（600 权限） |
| `/data/adb/sms-webtoolkit/sessions/` | 登录会话（12 小时过期） |
| `/data/adb/sms-webtoolkit/server.log` | 服务日志 |
| `/data/adb/sms-webtoolkit/boot.log` | 开机启动日志 |

卸载模块不会自动删除该目录，如需彻底清除：

```sh
su -c 'rm -rf /data/adb/sms-webtoolkit'
```

## 技术实现

- **HTTP 服务**：`toybox nc -L` 为每个连接 fork 一个 shell 处理器
- **认证**：SHA-256 加盐哈希，Cookie 会话，5 次失败锁 60 秒
- **短信读取**：`content query --uri content://sms`，awk 解析转 JSON
- **零依赖**：只用系统自带的 toybox / awk / sed / sha256sum

## 安全提醒

- 默认 HTTP 明文传输。在公共 WiFi 下请把 `BIND_ALL` 设为 `0`
- 默认密码务必修改，服务端不会提示你是否仍在使用默认密码
- 本模块需要 root，请自行评估风险；只建议在自己的设备上使用

## 已知限制

- `nc` 单进程并发能力弱，高并发请求会排队
- 短信按时间倒序返回，暂无服务端排序选项
- 关键词搜索在 shell 侧过滤，数据量大时略慢

## 卸载

在 KernelSU/Magisk 管理器中移除模块，重启即可。服务进程会在重启时消失。
