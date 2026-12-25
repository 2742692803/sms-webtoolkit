# API 文档（命令行调用）

SMS WebToolkit 提供 HTTP JSON API，可用 `curl` 等命令行工具直接调用。

> 本文档以 **PC 版**为准；文末列出 **Android 安装版（手机端守护进程）** 的差异。

---

## 基础约定

| 项 | 说明 |
|----|------|
| 默认地址 | `http://127.0.0.1:3000`（手机端 `http://127.0.0.1:8080`） |
| 安全入口 | 默认关闭；开启后**仅未登录访问网页/登录接口时**需带 `/<入口>`，否则 404；登录成功后跳回根域名 |
| 认证方式 | 网页登录下发 `sms_session` Cookie；**外部调用 API 必须携带 API Token**（两者任一） |
| 数据格式 | JSON（`POST` 请求体为 JSON，需带 `Content-Type: application/json`） |
| 会话有效期 | 12 小时 |
| 登录限流 | 同一 IP 连续 5 次密码错误，锁定 60 秒 |
| 默认密码 | `123456`（如已修改请用新密码） |

### API Token（外部调用无需关心安全入口）

网页登录后点右上角「API Token」，可**随机生成多个** 48 位十六进制 token（保存到 `DATA_DIR/.api_tokens`，权限 600，旧版 `.api_token` 会自动迁移）。每个 token 独立有效、可单独删除或一键清空，互不干扰；弹窗中为每条 token 提供可直接复制的 `curl` 测试命令。

调用 `/api/*` 时在请求头带**任一有效 token**，**无需安全入口前缀**（即使开启了安全入口，带有效 token 的 API 请求也直接放行）：

```bash
curl -H "Authorization: Bearer <token>" "$BASE/api/sms?limit=10"
curl -H "X-API-Token: <token>" "$BASE/api/sms?limit=10"
```

仅凭 API Token 不能管理 API Token 或安全入口，以下管理接口需网页登录 Cookie：

| 接口 | 说明 |
|------|------|
| `GET /api/token/status` | 返回 `{ok:true, tokens:[...]}` 全部有效 token |
| `POST /api/token/create`（别名 `rotate`） | 生成一个新 token 并追加，已有 token 不受影响 |
| `POST /api/token/delete` | 请求体 `{"token":"..."}`，删除指定 token |
| `POST /api/token/clear`（别名 `disable`） | 清空全部 token，禁用 token 认证 |

> PC 版多设备时，token 调用默认使用首台设备；可通过 `X-Device: <serial>` 或 `?device=<serial>` 指定目标设备。

**响应通用字段**：成功返回 `{"ok": true, ...}`，失败返回 `{"ok": false, "error": "错误说明"}`。

### 保存与复用 Cookie

```bash
BASE="http://127.0.0.1:3000"
COOKIE="/tmp/sms.cookie"

# 登录一次，Cookie 保存到文件
curl -s -c "$COOKIE" -X POST "$BASE/api/login" \
  -H "Content-Type: application/json" \
  -d '{"password":"123456"}'

# 后续请求带 -b "$COOKIE"
curl -s -b "$COOKIE" "$BASE/api/devices"
```

---

## 一、认证

### `GET /api/auth/status`

查询当前是否已登录。**无需登录**。

```bash
curl -s "$BASE/api/auth/status"
```

```json
{"ok": true, "authenticated": false}
```

> 出于安全考虑，此接口**不会**返回「是否仍在使用默认密码」。

### `POST /api/login`

登录并获取会话 Cookie。**无需登录**。

| 参数 | 类型 | 说明 |
|------|------|------|
| `password` | string | 访问密码 |

```bash
curl -s -c "$COOKIE" -X POST "$BASE/api/login" \
  -H "Content-Type: application/json" \
  -d '{"password":"123456"}'
```

```json
{"ok": true}
```

失败示例：

```json
{"ok": false, "error": "密码错误，还可尝试 4 次"}
```

### `POST /api/logout`

退出登录，销毁当前会话。

```bash
curl -s -b "$COOKIE" -X POST "$BASE/api/logout"
```

### `POST /api/password`

修改访问密码。改密后**其它设备的登录全部失效**，当前会话保留。

| 参数 | 类型 | 说明 |
|------|------|------|
| `oldPassword` | string | 当前密码 |
| `newPassword` | string | 新密码，至少 6 位，且不能与旧密码相同 |

```bash
curl -s -b "$COOKIE" -X POST "$BASE/api/password" \
  -H "Content-Type: application/json" \
  -d '{"oldPassword":"123456","newPassword":"mynewpass"}'
```

### `GET /api/entry/status`

查询安全入口状态（需登录）。

```bash
curl -s -b "$COOKIE" "$BASE/api/entry/status"
```

```json
{"ok": true, "enabled": false, "entry": ""}
```

### `POST /api/entry`

管理安全入口（需登录）。入口变化后已登录会话继续有效，无需重新登录。

| `action` | 说明 |
|----------|------|
| `enable` | 开启（若未启用则生成随机入口） |
| `disable` | 关闭，恢复根路径访问 |
| `rotate` | 重置为新的随机入口 |
| `set` | 自定义入口，需提供 `value`（3–64 位字母/数字/下划线/连字符） |

```bash
# 开启随机入口
curl -s -b "$COOKIE" -X POST "$BASE/api/entry" \
  -H "Content-Type: application/json" -d '{"action":"enable"}'

# 自定义入口
curl -s -b "$COOKIE" -X POST "$BASE/api/entry" \
  -H "Content-Type: application/json" -d '{"action":"set","value":"my-secret"}'

# 关闭
curl -s -b "$COOKIE" -X POST "$BASE/api/entry" \
  -H "Content-Type: application/json" -d '{"action":"disable"}'
```

```json
{"ok": true, "enabled": true, "entry": "/eyu7vpxis4", "changed": true}
```

---

## 二、设备

### `GET /api/devices`

列出设备，含在线状态与当前选中项。

```bash
curl -s -b "$COOKIE" "$BASE/api/devices" | jq .
```

```json
{
  "ok": true,
  "devices": [
    {
      "serial": "emulator-5554",
      "alias": "",
      "type": "usb",
      "host": "",
      "port": "",
      "useRoot": false,
      "state": "device",
      "selected": true
    }
  ],
  "selected": "emulator-5554"
}
```

| 字段 | 说明 |
|------|------|
| `serial` | 设备序列号；USB 为设备名，TCP 为 `IP:端口` |
| `type` | `usb`（本地/模拟器）或 `tcp`（手动添加） |
| `state` | `device`（在线）/ `offline` / `unauthorized` |
| `useRoot` | 是否用 `su` 执行短信查询 |
| `selected` | 是否为当前会话选中设备 |

### `POST /api/devices`

通过 TCP 添加并连接设备（`adb connect`）。端口留空默认 `5555`；`host` 也支持 `1.2.3.4:5555` 整体格式。

| 参数 | 类型 | 说明 |
|------|------|------|
| `host` | string | 设备 IP 或主机名 |
| `port` | string/number | 端口，留空默认 5555，范围 1–65535 |
| `useRoot` | bool | 可选，是否启用 root 模式 |

```bash
curl -s -b "$COOKIE" -X POST "$BASE/api/devices" \
  -H "Content-Type: application/json" \
  -d '{"host":"192.168.1.50","port":"5555"}'
```

```json
{"ok": true, "serial": "192.168.1.50:5555", "state": "device", "selected": null}
```

> 连接仅建立 adb 连接，**不会自动选中设备**。需要先调用 `/api/devices/select` 选中后，短信接口才能使用。

> TCP 设备会持久化到 `.devices.json`，服务启动时自动重连。

### `POST /api/devices/select`

选中当前会话的设备。所有短信接口都针对选中设备操作。

| 参数 | 类型 | 说明 |
|------|------|------|
| `serial` | string | 设备序列号（来自 `/api/devices`） |

```bash
curl -s -b "$COOKIE" -X POST "$BASE/api/devices/select" \
  -H "Content-Type: application/json" \
  -d '{"serial":"192.168.1.50:5555"}'
```

```json
{"ok": true, "selected": "192.168.1.50:5555"}
```

> 每个登录会话独立记录选中设备，互不影响。

### `DELETE /api/devices`

移除 TCP 设备并断开 adb 连接（USB 设备不可移除）。

```bash
curl -s -b "$COOKIE" -X DELETE "$BASE/api/devices" \
  -H "Content-Type: application/json" \
  -d '{"serial":"192.168.1.50:5555"}'
```

### `POST /api/devices/rename`

重命名 TCP 设备（仅自定义设备可改名）。

```bash
curl -s -b "$COOKIE" -X POST "$BASE/api/devices/rename" \
  -H "Content-Type: application/json" \
  -d '{"serial":"192.168.1.50:5555","alias":"我的手机"}'
```

### `POST /api/devices/root`

切换设备是否使用 root（`su`）执行短信查询。TCP 设备的选择会持久化，USB 设备仅在当前进程有效。

| 参数 | 类型 | 说明 |
|------|------|------|
| `serial` | string | 设备序列号 |
| `useRoot` | bool | `true` 启用 root，`false` 关闭 |

```bash
curl -s -b "$COOKIE" -X POST "$BASE/api/devices/root" \
  -H "Content-Type: application/json" \
  -d '{"serial":"emulator-5554","useRoot":true}'
```

```json
{"ok": true, "serial": "emulator-5554", "useRoot": true, "persisted": false}
```

### `GET /api/device/info`

当前选中设备信息。

```bash
curl -s -b "$COOKIE" "$BASE/api/device/info"
```

```json
{"ok": true, "serial": "emulator-5554", "model": "PKR110", "useRoot": false}
```

### `GET /api/device/adb-info`

诊断 adb 路径与各候选路径状态（PC 版独有）。

```bash
curl -s -b "$COOKIE" "$BASE/api/device/adb-info" | jq '{resolved, probes, opt}'
```

---

## 三、短信

### `GET /api/sms`

**会话列表**：按发件人合并，每个号码只返回最新一条，附消息总数与未读数。按最新时间倒序。

| 参数 | 默认 | 说明 |
|------|------|------|
| `limit` | `100` | 返回会话数，1–2000 |
| `filter` | `all` | `all` 全部 / `unread` 有未读的会话 / `inbox` 含收件的会话 |
| `keyword` | 空 | 关键词，匹配会话内任意消息正文或号码 |

> 筛选作用于**会话**：命中筛选条件的会话仍显示自己最新一条短信，而不是被筛中的那条。

```bash
# 最近 20 个会话
curl -s -b "$COOKIE" "$BASE/api/sms?limit=20" | jq '.items[] | {address, body, count, unread, date}'

# 仅有未读的会话
curl -s -b "$COOKIE" "$BASE/api/sms?filter=unread"

# 搜索含"验证码"的会话（URL 编码）
curl -s -b "$COOKIE" --get --data-urlencode "keyword=验证码" "$BASE/api/sms"
```

```json
{
  "ok": true,
  "count": 2,
  "limit": 100,
  "device": "emulator-5554",
  "useRoot": false,
  "items": [
    {
      "id": "240",
      "address": "10684953900004",
      "body": "【腾讯云】验证码：663395，5分钟内有效",
      "date": "2026-12-20 10:55:08",
      "dateMs": 1797735308949,
      "read": 0,
      "type": "1",
      "count": 3,
      "unread": 1
    }
  ]
}
```

| 字段 | 说明 |
|------|------|
| `id` | 最新那条短信的数据库 ID |
| `read` | 最新那条是否已读：`0` 未读 / `1` 已读 |
| `type` | `1` 收件 / `2` 已发 |
| `count` | 该号码会话的消息总数 |
| `unread` | 该号码会话的未读消息数 |

### `GET /api/conversation`

查询某个号码的**完整对话历史**，按时间正序（旧→新），类似短信 App 的会话视图。

| 参数 | 说明 |
|------|------|
| `address` | 对方号码，需与 `/api/sms` 返回的 `address` 完全一致 |

```bash
curl -s -b "$COOKIE" --get --data-urlencode "address=10086" "$BASE/api/conversation" \
  | jq '.items[] | {date, type, body}'
```

```json
{
  "ok": true,
  "count": 41,
  "address": "10086",
  "device": "emulator-5554",
  "items": [
    {
      "id": "12",
      "address": "10086",
      "body": "您好，您的下次月结日为...",
      "date": "2026-07-05 08:46:37",
      "dateMs": 1783212397890,
      "read": 1,
      "type": "1"
    }
  ]
}
```

### `POST /api/sms/send`

**发送短信（root 静默）**。用内置 `SmsSender.dex` 以 root 身份调用系统 `isms` 服务，绕过厂商对 `SmsManager` 的 hook。

> ⚠️ 会**真实发出短信**，可能产生资费。需设备已 root（`su` 可用）且插有有效 SIM 卡。

| 参数 | 类型 | 说明 |
|------|------|------|
| `number` | string | 收件人号码，仅允许数字、`+`、`-`、空格，5–25 字符 |
| `text` | string | 短信内容，非空，最多 500 字 |

```bash
curl -s -b "$COOKIE" -X POST "$BASE/api/sms/send" \
  -H "Content-Type: application/json" \
  -d '{"number":"10086","text":"查询余额"}'
```

```json
{"ok": true, "device": "emulator-5554", "number": "10086", "result": "OK: sent to 10086"}
```

---

## 四、错误码

| HTTP | 含义 | 常见原因 |
|------|------|---------|
| `400` | 参数错误 | 缺少号码、密码为空、内容过长、格式不合法 |
| `401` | 未登录或密码错误 | 未带 Cookie、会话过期、密码不对 |
| `404` | 接口不存在 | 路径拼写错误或设备不存在 |
| `429` | 登录被限流 | 5 次错误密码，需等 60 秒 |
| `500` | 执行失败 | adb 错误、设备未 root、su 不可用 |
| `502` | 设备连接失败 | `adb connect` 失败、设备离线/未授权 |

---

## 五、脚本示例

### 一条命令查最新验证码

```bash
BASE="http://127.0.0.1:3000"
COOKIE="/tmp/sms.cookie"

curl -s -c "$COOKIE" -X POST "$BASE/api/login" \
  -H "Content-Type: application/json" -d '{"password":"123456"}' >/dev/null

curl -s -b "$COOKIE" --get --data-urlencode "keyword=验证码" "$BASE/api/sms?limit=5" \
  | jq -r '.items[] | "\(.date)  \(.address)  \(.body)"'
```

### 导出会话列表为 CSV

```bash
curl -s -b "$COOKIE" "$BASE/api/sms?limit=1000" \
  | jq -r '.items[] | [.date, .address, .count, .unread, .body] | @csv' > sms.csv
```

### 批量查询多个号码的对话

```bash
for addr in 10086 10086100; do
  echo "=== $addr ==="
  curl -s -b "$COOKIE" --get --data-urlencode "address=$addr" "$BASE/api/conversation" \
    | jq -r '.items[] | "\(.date) [\(.type)] \(.body)"'
done
```

### 自动化登录 + 选设备 + 发短信

```bash
#!/usr/bin/env bash
set -euo pipefail
BASE="http://127.0.0.1:3000"
COOKIE="/tmp/sms.cookie"

curl -sf -c "$COOKIE" -X POST "$BASE/api/login" \
  -H "Content-Type: application/json" -d '{"password":"123456"}' >/dev/null

curl -sf -b "$COOKIE" -X POST "$BASE/api/devices/select" \
  -H "Content-Type: application/json" -d '{"serial":"emulator-5554"}' >/dev/null

curl -sf -b "$COOKIE" -X POST "$BASE/api/sms/send" \
  -H "Content-Type: application/json" \
  -d '{"number":"10086","text":"查询余额"}'
```

> 若需登录其它设备，先 `GET /api/devices` 拿到 `serial`，再调 `/api/devices/select`。

---

## 六、Android 安装版（手机端）差异

手机端守护进程由 App 以 root 启动（默认 `http://127.0.0.1:8080`），定位为**单设备本机使用**：

- 登录成功后直接进入短信页面，无设备管理界面
- 所有设备管理接口（`/api/devices*`、`/api/device/*`）均**不存在**
- 短信查询/会话/详情/发送/改密码/安全入口等接口与 PC 版一致，响应中不再包含 `device` 字段

手机端调用示例：

```bash
BASE="http://127.0.0.1:8080"
curl -s -c /tmp/sms.cookie -X POST "$BASE/api/login" \
  -H "Content-Type: application/json" -d '{"password":"123456"}'
curl -s -b /tmp/sms.cookie "$BASE/api/sms?limit=10" | jq .
```
