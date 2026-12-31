#!/system/bin/sh
# ===================================================================
#  SMS WebToolkit · HTTP 入口（由 nc -L 针对每个连接调用）
# ===================================================================

_SELFDIR=${0%/*}
case "$_SELFDIR" in
  */bin) MODDIR=${_SELFDIR%/*} ;;
  *)     MODDIR=$_SELFDIR ;;
esac
[ -z "$MODDIR" ] && MODDIR=$_SELFDIR
export MODDIR
. "$MODDIR/lib/core.sh"

mkdir -p "$DATA_DIR/sessions" 2>/dev/null
chmod 700 "$DATA_DIR" 2>/dev/null

load_config
load_app_identity
load_auth
init_auth
load_safe_entry
load_api_tokens

read_request || exit 0

# ---------------- 安全入口：仅未登录时需要 ----------------
SESSION_OK=0
session_valid && SESSION_OK=1
API_WITH_TOKEN=0
case "$PATH_ONLY" in
  /api/*) has_valid_api_token && API_WITH_TOKEN=1 ;;
esac
HAS_ENTRY=0
if [ -n "$SAFE_ENTRY" ]; then
  case "$PATH_ONLY" in
    "$SAFE_ENTRY"|"$SAFE_ENTRY"/*) HAS_ENTRY=1 ;;
  esac
fi
# 未登录且不带入口前缀：一律 404（携带有效 API Token 的 API 调用除外）
if [ -n "$SAFE_ENTRY" ] && [ "$HAS_ENTRY" = "0" ] && [ "$SESSION_OK" = "0" ] && [ "$API_WITH_TOKEN" = "0" ]; then
  printf 'HTTP/1.1 404 Not Found\r\nContent-Length: 13\r\nConnection: close\r\n\r\n404 Not Found'
  exit 0
fi
# 已登录访问安全入口：跳转回原域名根路径
if [ "$HAS_ENTRY" = "1" ] && [ "$SESSION_OK" = "1" ]; then
  case "$PATH_ONLY" in
    "$SAFE_ENTRY"|"$SAFE_ENTRY"/)
      printf 'HTTP/1.1 302 Found\r\nLocation: /\r\nContent-Length: 0\r\nConnection: close\r\n\r\n'
      exit 0
      ;;
  esac
fi
if [ "$HAS_ENTRY" = "1" ]; then
  PATH_ONLY=${PATH_ONLY#"$SAFE_ENTRY"}
  [ -z "$PATH_ONLY" ] && PATH_ONLY="/"
fi

# ---------------- 静态页面 ----------------
case "$PATH_ONLY" in
  /|/index.html)
    if [ "$METHOD" = "GET" ] || [ "$METHOD" = "HEAD" ]; then
      send_index "$HAS_ENTRY"; exit 0
    fi
    ;;
esac

# ---------------- 未认证状态探测 ----------------
if [ "$PATH_ONLY" = "/api/auth/status" ] && [ "$METHOD" = "GET" ]; then
  if session_valid; then
    reply_json "200 OK" '{"ok":true,"authenticated":true}'
  else
    reply_json "200 OK" '{"ok":true,"authenticated":false}'
  fi
  exit 0
fi

# ---------------- 登录 ----------------
if [ "$PATH_ONLY" = "/api/login" ] && [ "$METHOD" = "POST" ]; then
  _pw=$(json_get "$BODY" "password")
  if [ -z "$_pw" ]; then
    reply_json "400 Bad Request" '{"ok":false,"error":"密码不能为空"}'
    exit 0
  fi

  # 失败计数（按天简单限流，记录在文件）
  _LF="$DATA_DIR/login_fail"
  _now=$(date +%s)
  _cnt=0; _until=0
  if [ -f "$_LF" ]; then
    read _cnt _until < "$_LF" 2>/dev/null
    _cnt=${_cnt:-0}; _until=${_until:-0}
  fi
  if [ "$_until" -gt "$_now" ] 2>/dev/null; then
    _w=$(( (_until - _now) / 1 ))
    reply_json "429 Too Many Requests" "{\"ok\":false,\"error\":\"尝试次数过多，请 ${_w} 秒后再试\"}"
    exit 0
  fi

  if verify_password "$_pw"; then
    rm -f "$_LF"
    _tok=$(new_session)
    hdr "200 OK" "application/json; charset=utf-8"
    printf "Set-Cookie: sms_session=%s; Path=/; HttpOnly; SameSite=Strict; Max-Age=43200\r\n" "$_tok"
    printf '\r\n{"ok":true}'
    exit 0
  else
    _cnt=$(( _cnt + 1 ))
    if [ "$_cnt" -ge 5 ]; then
      _until=$(( _now + 60 ))
      printf '%s %s\n' 0 "$_until" > "$_LF"
      reply_json "401 Unauthorized" '{"ok":false,"error":"尝试次数过多，已锁定 60 秒"}'
    else
      printf '%s %s\n' "$_cnt" 0 > "$_LF"
      _left=$(( 5 - _cnt ))
      reply_json "401 Unauthorized" "{\"ok\":false,\"error\":\"密码错误，还可尝试 ${_left} 次\"}"
    fi
    exit 0
  fi
fi

# ---------------- 以下接口需网页会话或有效 API Token ----------------
if ! session_valid && ! has_valid_api_token; then
  reply_json "401 Unauthorized" '{"ok":false,"error":"未登录或缺少有效的 API Token"}'
  exit 0
fi

# ---------------- API Token 管理（仅网页登录会话可操作）----------------
if [ "$PATH_ONLY" = "/api/token/status" ] && [ "$METHOD" = "GET" ]; then
  if ! session_valid; then
    reply_json "401 Unauthorized" '{"ok":false,"error":"请在网页登录后管理 API Token"}'
    exit 0
  fi
  _lan_ip=$(get_lan_ip)
  _lan_json="null"
  [ -n "$_lan_ip" ] && _lan_json="\"http://$_lan_ip:$PORT\""
  reply_json "200 OK" "{\"ok\":true,\"tokens\":[$(api_tokens_json)],\"lanUrl\":$_lan_json}"
  exit 0
fi

if [ "$PATH_ONLY" = "/api/token/create" ] || [ "$PATH_ONLY" = "/api/token/rotate" ]; then
  [ "$METHOD" = "POST" ] || { reply_json "405 Method Not Allowed" '{"ok":false,"error":" Method Not Allowed"}'; exit 0; }
  if ! session_valid; then
    reply_json "401 Unauthorized" '{"ok":false,"error":"请在网页登录后管理 API Token"}'
    exit 0
  fi
  _newtok=$(gen_api_token)
  if [ -z "$API_TOKENS" ]; then API_TOKENS="$_newtok"; else API_TOKENS="$API_TOKENS
$_newtok"; fi
  save_api_tokens "$API_TOKENS"
  reply_json "200 OK" "{\"ok\":true,\"token\":\"$_newtok\",\"tokens\":[$(api_tokens_json)]}"
  exit 0
fi

if [ "$PATH_ONLY" = "/api/token/delete" ] && [ "$METHOD" = "POST" ]; then
  if ! session_valid; then
    reply_json "401 Unauthorized" '{"ok":false,"error":"请在网页登录后管理 API Token"}'
    exit 0
  fi
  _deltok=$(json_get "$BODY" "token")
  _before=$(printf '%s\n' "$API_TOKENS" | grep -cxF "$_deltok" 2>/dev/null)
  [ -n "$_before" ] || _before=0
  API_TOKENS=$(printf '%s\n' "$API_TOKENS" | grep -vxF "$_deltok" 2>/dev/null)
  save_api_tokens "$API_TOKENS"
  reply_json "200 OK" "{\"ok\":true,\"removed\":$_before,\"tokens\":[$(api_tokens_json)]}"
  exit 0
fi

if [ "$PATH_ONLY" = "/api/token/disable" ] || [ "$PATH_ONLY" = "/api/token/clear" ]; then
  [ "$METHOD" = "POST" ] || { reply_json "405 Method Not Allowed" '{"ok":false,"error":"Method Not Allowed"}'; exit 0; }
  if ! session_valid; then
    reply_json "401 Unauthorized" '{"ok":false,"error":"请在网页登录后管理 API Token"}'
    exit 0
  fi
  API_TOKENS=""
  save_api_tokens ""
  reply_json "200 OK" '{"ok":true,"tokens":[]}'
  exit 0
fi

# ---------------- 退出 ----------------
if [ "$PATH_ONLY" = "/api/logout" ] && [ "$METHOD" = "POST" ]; then
  _t=$(get_session_token)
  [ -n "$_t" ] && rm -f "$SESSION_DIR/$_t" 2>/dev/null
  hdr "200 OK" "application/json; charset=utf-8"
  printf "Set-Cookie: sms_session=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0\r\n"
  printf '\r\n{"ok":true}'
  exit 0
fi

# ---------------- 修改密码 ----------------
if [ "$PATH_ONLY" = "/api/password" ] && [ "$METHOD" = "POST" ]; then
  _old=$(json_get "$BODY" "oldPassword")
  _new=$(json_get "$BODY" "newPassword")

  if ! verify_password "$_old"; then
    reply_json "400 Bad Request" '{"ok":false,"error":"当前密码不正确"}'
    exit 0
  fi
  if [ "${#_new}" -lt 6 ]; then
    reply_json "400 Bad Request" '{"ok":false,"error":"新密码至少 6 位"}'
    exit 0
  fi
  if [ "$_new" = "$_old" ]; then
    reply_json "400 Bad Request" '{"ok":false,"error":"新密码不能与当前密码相同"}'
    exit 0
  fi

  AUTH_SALT=$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')
  AUTH_HASH=$(sha256_of "${AUTH_SALT}${_new}")
  AUTH_DEFAULT=0
  save_auth

  # 保留当前会话，注销其它
  _keep=$(get_session_token)
  _tmpd=$(mktemp -d 2>/dev/null || echo "$DATA_DIR/tmp.$$")
  mkdir -p "$_tmpd" 2>/dev/null
  rm -rf "$SESSION_DIR" 2>/dev/null
  mkdir -p "$SESSION_DIR" 2>/dev/null
  if [ -n "$_keep" ]; then
    printf '%s\n' "$(( $(date +%s) + 43200 ))" > "$SESSION_DIR/$_keep" 2>/dev/null
    chmod 600 "$SESSION_DIR/$_keep" 2>/dev/null
  fi
  rm -rf "$_tmpd" 2>/dev/null
  chmod 700 "$SESSION_DIR" 2>/dev/null

  reply_json "200 OK" '{"ok":true}'
  exit 0
fi

# ---------------- 安全入口管理 ----------------
if [ "$PATH_ONLY" = "/api/entry/status" ] && [ "$METHOD" = "GET" ]; then
  _en=false; _ev="\"\""
  [ -n "$SAFE_ENTRY" ] && _en=true && _ev="\"$SAFE_ENTRY\""
  reply_json "200 OK" "{\"ok\":true,\"enabled\":$_en,\"entry\":$_ev}"
  exit 0
fi

if [ "$PATH_ONLY" = "/api/entry" ] && [ "$METHOD" = "POST" ]; then
  if ! session_valid; then
    reply_json "401 Unauthorized" '{"ok":false,"error":"请在网页登录后管理安全入口"}'
    exit 0
  fi
  _act=$(json_get "$BODY" "action")
  _val=$(json_get "$BODY" "value")
  _old="$SAFE_ENTRY"
  _new=""
  case "$_act" in
    enable)  _new="${_old:-/$(gen_entry_token)}" ;;
    disable) _new="" ;;
    rotate)  _new="/$(gen_entry_token)" ;;
    set)
      _v=$(printf '%s' "$_val" | sed 's|^/*||; s|/*$||')
      case "$_v" in
        ''|*[!A-Za-z0-9_-]*)
          reply_json "400 Bad Request" '{"ok":false,"error":"入口需为 3–64 位字母、数字、下划线或连字符"}'
          exit 0 ;;
      esac
      if [ "${#_v}" -lt 3 ] || [ "${#_v}" -gt 64 ]; then
        reply_json "400 Bad Request" '{"ok":false,"error":"入口需为 3–64 位字母、数字、下划线或连字符"}'
        exit 0
      fi
      _new="/$_v"
      ;;
    *) reply_json "400 Bad Request" '{"ok":false,"error":"未知操作"}'; exit 0 ;;
  esac

  save_safe_entry "${_new#/}"
  SAFE_ENTRY="$_new"
  _changed=false
  [ "$_old" != "$_new" ] && _changed=true
  _en=false; _ev="\"\""
  [ -n "$SAFE_ENTRY" ] && _en=true && _ev="\"$SAFE_ENTRY\""
  reply_json "200 OK" "{\"ok\":true,\"enabled\":$_en,\"entry\":$_ev,\"changed\":$_changed}"
  exit 0
fi

# ---------------- 查询短信 ----------------
if [ "$PATH_ONLY" = "/api/sms" ] && [ "$METHOD" = "GET" ]; then
  # 解析查询串
  LIMIT=100; FILTER=all; KEYWORD=""
  _q="$QUERY"
  while [ -n "$_q" ]; do
    _pair=${_q%%&*}
    _k=${_pair%%=*}
    _v=""
    case "$_pair" in *\=*) _v=${_pair#*=} ;; esac
    # URL 解码（仅处理 %XX 与 +）
    _v=$(printf '%b' "$(printf '%s' "$_v" | sed 's/+/ /g; s/%\([0-9A-Fa-f][0-9A-Fa-f]\)/\\x\1/g')")
    case "$_k" in
      limit)   LIMIT="$_v" ;;
      filter)  FILTER="$_v" ;;
      keyword) KEYWORD="$_v" ;;
    esac
    case "$_q" in
      *\&*) _q=${_q#*&} ;;
      *) break ;;
    esac
  done

  case "$LIMIT" in ''|*[!0-9]*) LIMIT=100 ;; esac
  [ "$LIMIT" -lt 1 ] 2>/dev/null && LIMIT=1
  [ "$LIMIT" -gt 2000 ] 2>/dev/null && LIMIT=2000

  # 查全量（不加 where），筛选在 Node/awk 侧做，作用于「会话」
  _raw=$(query_sms "" | format_dates_in_output)

  # 会话合并：按时间倒序排列（date 在第几列需确认），再交给 awk 取每个地址最新
  # content query 输出中 date= 在 read= 之前，用 sort 按 date 数值倒序
  _raw=$(printf '%s\n' "$_raw" | awk '
    /^Row:/ {
      d=""
      if (match($0, /dateMs=[0-9]+/)) d=substr($0,RSTART+7,RLENGTH-7)
      printf "%020s\t%s\n", d, $0
    }' | sort -r | cut -f2-)

  _json=$(printf '%s\n' "$_raw" | sms_to_conv_json "$LIMIT" "$FILTER" "$KEYWORD")
  [ -z "$_json" ] && _json='[]'

  _cnt=$(printf '%s' "$_json" | awk '{n=gsub(/\{"id"/,"&"); print n}')
  [ -z "$_cnt" ] && _cnt=0

  reply_json "200 OK" "{\"ok\":true,\"count\":${_cnt},\"limit\":${LIMIT},\"device\":\"local\",\"items\":${_json}}"
  exit 0
fi

# ---------------- 会话历史 ----------------
if [ "$PATH_ONLY" = "/api/conversation" ] && [ "$METHOD" = "GET" ]; then
  _addr=""
  _q="$QUERY"
  while [ -n "$_q" ]; do
    _pair=${_q%%&*}
    _k=${_pair%%=*}
    _v=""
    case "$_pair" in *\=*) _v=${_pair#*=} ;; esac
    _v=$(printf '%b' "$(printf '%s' "$_v" | sed 's/+/ /g; s/%\([0-9A-Fa-f][0-9A-Fa-f]\)/\\x\1/g')")
    [ "$_k" = "address" ] && _addr="$_v"
    case "$_q" in *\&*) _q=${_q#*&} ;; *) break ;; esac
  done
  if [ -z "$_addr" ]; then
    reply_json "400 Bad Request" '{"ok":false,"error":"缺少号码"}'
    exit 0
  fi

  _raw=$(query_sms "" | format_dates_in_output)
  # 精确匹配地址（在 Row 行里匹配 address=xxx），并按时间正序
  _filtered=$(printf '%s\n' "$_raw" | awk -v addr="$_addr" '
    /^Row:/ {
      if (match($0, /address=[^,]*/)) {
        a=substr($0,RSTART+8,RLENGTH-8)
        if (a==addr) {
          d=""
          if (match($0, /dateMs=[0-9]+/)) d=substr($0,RSTART+7,RLENGTH-7)
          printf "%020s\t%s\n", d, $0
        }
      }
    }' | sort | cut -f2-)

  _json=$(printf '%s\n' "$_filtered" | sms_to_json 2000)
  [ -z "$_json" ] && _json='[]'
  _cnt=$(printf '%s' "$_json" | awk '{n=gsub(/\{"id"/,"&"); print n}')
  [ -z "$_cnt" ] && _cnt=0

  reply_json "200 OK" "{\"ok\":true,\"count\":${_cnt},\"address\":\"$(json_esc "$_addr")\",\"device\":\"local\",\"items\":${_json}}"
  exit 0
fi

# ---------------- 发送短信（root 静默）----------------
if [ "$PATH_ONLY" = "/api/sms/send" ] && [ "$METHOD" = "POST" ]; then
  _number=$(json_get "$BODY" "number")
  _text=$(json_get "$BODY" "text")
  if [ -z "$_number" ]; then
    reply_json "400 Bad Request" '{"ok":false,"error":"请填写收件人"}'
    exit 0
  fi
  if [ -z "$_text" ]; then
    reply_json "400 Bad Request" '{"ok":false,"error":"请填写短信内容"}'
    exit 0
  fi
  case "$_number" in
    *[!0-9+\ -\ ]*) reply_json "400 Bad Request" '{"ok":false,"error":"收件人号码格式不正确"}'; exit 0 ;;
  esac

  # 用内置 dex + app_process 以 root 身份直调 isms
  DEX="$MODDIR/assets/SmsSender.dex"
  if [ ! -f "$DEX" ]; then
    reply_json "500 Internal Server Error" '{"ok":false,"error":"缺少内置 SmsSender.dex"}'
    exit 0
  fi
  # shell 单引号转义
  _sq() { printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"; }
  _cmd="app_process -Djava.class.path=$DEX /system/bin com.example.smsdemo.SmsSender $(_sq "$_number") $(_sq "$_text")"
  _res=$(su -c "$_cmd" 2>&1)
  case "$_res" in
    *OK*) reply_json "200 OK" "{\"ok\":true,\"device\":\"local\",\"number\":\"$(json_esc "$_number")\",\"result\":\"$(json_esc "$_res")\"}" ;;
    *)    reply_json "500 Internal Server Error" "{\"ok\":false,\"error\":\"$(json_esc "$_res")\"}" ;;
  esac
  exit 0
fi

reply_json "404 Not Found" '{"ok":false,"error":"Not Found"}'
exit 0
