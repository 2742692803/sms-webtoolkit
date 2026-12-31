#!/system/bin/sh
# ===================================================================
#  SMS WebToolkit · 请求处理器
#  由 nc -L 为每个连接 fork 执行一次，标准输入为 HTTP 请求。
#  所有输出直接写入 stdout，由 nc 回传给客户端。
# ===================================================================
LC_ALL=C
export LC_ALL

# MODDIR 由调用方（handler.sh）传入服务根目录；此处仅做兜底
[ -z "$MODDIR" ] && { MODDIR=${0%/*}; MODDIR=${MODDIR%/*}; }
DATA_DIR=${SMS_WEBTOOLKIT_DATA_DIR:-/data/adb/sms-webtoolkit}
CONF_FILE=$DATA_DIR/config.conf
AUTH_FILE=$DATA_DIR/auth.conf

# ---------- 基础响应工具 ----------
hdr() {
  printf 'HTTP/1.1 %s\r\n' "$1"
  printf 'Content-Type: %s\r\n' "$2"
  printf 'Cache-Control: no-store\r\n'
  printf 'X-Content-Type-Options: nosniff\r\n'
  printf 'Connection: close\r\n'
}

reply_text() {
  hdr "$1" "text/plain; charset=utf-8"
  printf 'Content-Length: %s\r\n\r\n' "$(printf '%s' "$2" | wc -c | tr -d ' ')"
  printf '%s' "$2"
}

reply_json() {
  hdr "$1" "application/json; charset=utf-8"
  printf 'Content-Length: %s\r\n\r\n' "$(printf '%s' "$2" | wc -c | tr -d ' ')"
  printf '%s' "$2"
}

reply_html() {
  hdr "$1" "text/html; charset=utf-8"
  printf '\r\n'
  cat "$2"
}

json_esc() {
  # 将参数转为 JSON 字符串内安全形式
  printf '%s' "$1" | sed -e 's/\\/\\\\/g' -e 's/"/\\"/g' \
    -e 's/\t/\\t/g' -e 's/\r/\\r/g' | awk 'BEGIN{ORS=""}{if(NR>1)printf "\\n"; print}'
}

# ---------- 读取请求 ----------
read_request() {
  read -r REQ_LINE || return 1
  REQ_LINE=$(printf '%s' "$REQ_LINE" | tr -d '\r')
  [ -z "$REQ_LINE" ] && return 1

  METHOD=${REQ_LINE%% *}
  _rest=${REQ_LINE#* }
  FULLPATH=${_rest%% *}
  PATH_ONLY=${FULLPATH%%\?*}
  QUERY=""
  case "$FULLPATH" in
    *\?*) QUERY=${FULLPATH#*\?} ;;
  esac

  CONTENT_LENGTH=0
  COOKIE=""
  AUTH_HEADER=""
  X_API_TOKEN=""
  while read -r line; do
    line=$(printf '%s' "$line" | tr -d '\r')
    [ -z "$line" ] && break
    case "$line" in
      [Cc]ontent-[Ll]ength:*) CONTENT_LENGTH=$(printf '%s' "${line#*:}" | tr -d ' ') ;;
      [Cc]ookie:*)            COOKIE=$(printf '%s' "${line#*:}" | tr -d ' ') ;;
      [Aa]uthorization:*)     AUTH_HEADER=$(printf '%s' "${line#*:}" | tr -d '\r' | sed 's/^ *//') ;;
      [Xx]-[Aa][Pp][Ii]-[Tt][Oo][Kk][Ee][Nn]:*) X_API_TOKEN=$(printf '%s' "${line#*:}" | tr -d ' ') ;;
    esac
  done

  BODY=""
  if [ "$METHOD" = "POST" ] && [ "${CONTENT_LENGTH:-0}" -gt 0 ] 2>/dev/null; then
    BODY=$(dd bs=1 count="$CONTENT_LENGTH" 2>/dev/null)
  fi
  return 0
}

# ---------- 配置 ----------
load_config() {
  PORT=8080
  BIND_ALL=1
  [ -f "$CONF_FILE" ] && . "$CONF_FILE"
  [ -z "$PORT" ] && PORT=8080
}

# ---------- 认证 ----------
sha256_of() {
  printf '%s' "$1" | sha256sum | awk '{print $1}'
}

load_auth() {
  AUTH_SALT=""
  AUTH_HASH=""
  AUTH_DEFAULT="0"
  if [ -f "$AUTH_FILE" ]; then
    . "$AUTH_FILE"
  fi
}

save_auth() {
  umask 077
  {
    printf 'AUTH_SALT=%s\n' "$AUTH_SALT"
    printf 'AUTH_HASH=%s\n' "$AUTH_HASH"
    printf 'AUTH_DEFAULT=%s\n' "$AUTH_DEFAULT"
  } > "$AUTH_FILE"
  chmod 600 "$AUTH_FILE" 2>/dev/null
}

init_auth() {
  if [ ! -f "$AUTH_FILE" ]; then
    AUTH_SALT=$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')
    AUTH_HASH=$(sha256_of "${AUTH_SALT}123456")
    AUTH_DEFAULT=1
    save_auth
  fi
}

verify_password() {
  [ -z "$AUTH_SALT" ] && return 1
  _h=$(sha256_of "$AUTH_SALT$1")
  [ "$_h" = "$AUTH_HASH" ]
}

# 会话：token -> 过期时间戳（epoch 秒）
SESSION_DIR=$DATA_DIR/sessions

new_session() {
  _tok=$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')
  mkdir -p "$SESSION_DIR" 2>/dev/null
  _exp=$(( $(date +%s) + 43200 ))
  printf '%s\n' "$_exp" > "$SESSION_DIR/$_tok" 2>/dev/null
  chmod 600 "$SESSION_DIR/$_tok" 2>/dev/null
  echo "$_tok"
}

get_session_token() {
  _c="$COOKIE"
  while [ -n "$_c" ]; do
    _item=${_c%%;*}
    case "$_item" in
      *sms_session=*) printf '%s' "${_item#*sms_session=}" | tr -d ' ' ; return 0 ;;
    esac
    case "$_c" in
      *\;*) _c=${_c#*;} ;;
      *) break ;;
    esac
  done
  return 1
}

session_valid() {
  _t=$(get_session_token) || return 1
  [ -z "$_t" ] && return 1
  _f="$SESSION_DIR/$_t"
  [ -f "$_f" ] || return 1
  _exp=$(cat "$_f" 2>/dev/null)
  [ -z "$_exp" ] && return 1
  [ "$_exp" -lt "$(date +%s)" ] 2>/dev/null && { rm -f "$_f"; return 1; }
  return 0
}

drop_all_sessions() {
  rm -rf "$SESSION_DIR" 2>/dev/null
  mkdir -p "$SESSION_DIR" 2>/dev/null
}

# ---------- JSON 解析（取单个字符串/数字字段）----------
json_get() {
  # $1=json $2=key
  printf '%s' "$1" | awk -v key="$2" '
  BEGIN{ s=tolower(key); n=length(s); pat="\"" s "\"[ \t]*:[ \t]*\"" }
  {
    line=$0
    while (match(line, /"[A-Za-z_]+"[ \t]*:[ \t]*"/)) {
      k=substr(line,RSTART+1); sub(/".*/,"",k)
      line=substr(line, RSTART+RLENGTH)
      # 截取到下一个未转义引号
      out=""; i=1; ln=length(line)
      while (i<=ln) {
        c=substr(line,i,1)
        if (c=="\\") { out=out substr(line,i,2); i+=2; continue }
        if (c=="\"") { line=substr(line,i+1); break }
        out=out c; i++
      }
      if (tolower(k)==s) { print out; exit }
    }
  }'
}

# ---------- 短信查询 ----------
# 由 App 部署时写入 app_identity.conf：APP_PKG=<包名>、APP_UID=<应用 UID>
APP_PKG=""
APP_UID=""
load_app_identity() {
  APP_PKG=""; APP_UID=""
  [ -f "$DATA_DIR/app_identity.conf" ] && . "$DATA_DIR/app_identity.conf" 2>/dev/null
  case "$APP_UID" in ''|*[!0-9]*) APP_UID="" ;; esac
}

is_default_sms_app() {
  [ -n "$APP_PKG" ] || return 1
  _def=$(settings get secure sms_default_application 2>/dev/null | tr -d '\r\n')
  [ "$_def" = "$APP_PKG" ] && return 0
  _roles=$(cmd role get-role-holders android.app.role.SMS 2>/dev/null | tr -d '\r\n')
  case "$_roles" in *"$APP_PKG"*) return 0 ;; esac
  return 1
}

# 以普通应用 UID 身份查询（受 READ_SMS 等普通权限约束，不走 root）
query_sms_as_app() {
  [ -n "$APP_UID" ] || return 1
  _cmd="content query --uri content://sms --projection _id:address:body:date:read:type"
  [ -n "$1" ] && _cmd="$_cmd --where \"$1\""
  _out=$(su "$APP_UID" -c "$_cmd" 2>&1)
  _rc=$?
  [ "$_rc" -eq 0 ] || return 1
  case "$_out" in
    *"Permission Denial"*|*"SecurityException"*) return 1 ;;
  esac
  printf '%s\n' "$_out"
  return 0
}

set_query_mode() {
  printf '%s\n' "$1" > "$DATA_DIR/query_mode" 2>/dev/null
}

query_sms() {
  # $1=where 子句（可为空）
  _uid=$(id -u 2>/dev/null)
  if [ "$_uid" != "0" ]; then
    # 测试分支：服务以 App 自身 UID 运行时，content query 天然走普通应用权限
    set_query_mode "app"
    if [ -n "$1" ]; then
      content query --uri content://sms \
        --projection _id:address:body:date:read:type \
        --where "$1" 2>/dev/null
    else
      content query --uri content://sms \
        --projection _id:address:body:date:read:type 2>/dev/null
    fi
    return 0
  fi
  # root 运行时：若本应用已设为默认短信 App，先尝试用普通应用权限查询
  if is_default_sms_app && query_sms_as_app "$1"; then
    set_query_mode "app"
    return 0
  fi
  set_query_mode "root"
  if [ -n "$1" ]; then
    content query --uri content://sms \
      --projection _id:address:body:date:read:type \
      --where "$1" 2>/dev/null
  else
    content query --uri content://sms \
      --projection _id:address:body:date:read:type 2>/dev/null
  fi
}

# 把 content query 输出里的 date=毫秒 替换为格式化日期。
# 设备的 toybox awk 不支持 strftime，故用 shell 的 date -d @秒。
# 注意：只替换 date= 字段；同时保留毫秒值在末尾追加 dateMs= 供前端用。
format_dates_in_output() {
  awk -F'date=' '
    /^Row:/ {
      if (NF>=2) {
        rest=$2
        # 取 date= 后的毫秒数字（到逗号为止）
        ms=rest
        sub(/,.*$/,"",ms)
        gsub(/[^0-9]/,"",ms)
        if (ms!="") {
          sec=int(ms/1000)
          cmd="date -d @" sec " \"+%Y-%m-%d %H:%M:%S\""
          cmd | getline dt
          close(cmd)
          if (dt!="") {
            # 把 "date=毫秒" 换成 "date=格式化, dateMs=毫秒"
            sub(/date=[0-9]+/, "date=" dt ", dateMs=" ms, $0)
          }
        }
      }
    }
    { print }
  '
}

sms_to_json() {
  # stdin: content query 原始行  $1=limit
  awk -v lim="$1" '
  function fmtDate(ms) {
    # 日期格式化由 shell 层预处理（format_dates_in_output），这里透传
    return ms
  }
  function esc(s,   o,i,c,n) {
    o=""; n=length(s)
    for (i=1;i<=n;i++) {
      c=substr(s,i,1)
      if (c=="\\") o=o "\\\\"
      else if (c=="\"") o=o "\\\""
      else if (c=="\t") o=o "\\t"
      else if (c ~ /[[:cntrl:]]/) { }
      else o=o c
    }
    return o
  }
  BEGIN{ first=1; cnt=0; printf "[" }
  /^Row:/ {
    if (cnt>=lim) next
    ID="";AD="";BD="";DT="";RD="";TP="";DMS=""
    L=$0
    sub(/^Row: *[0-9]+ +/,"",L)
    while (L != "") {
      if (!match(L, /(^|, *)[A-Za-z_]+=/)) break
      key=substr(L, RSTART, RLENGTH)
      gsub(/^, */,"",key); sub(/=$/,"",key)
      L=substr(L, RSTART+RLENGTH)
      if (match(L, /, *[A-Za-z_]+=/)) {
        val=substr(L,1,RSTART-1)
        L=substr(L,RSTART); sub(/^, */,"",L)
      } else { val=L; L="" }
      if (key=="_id") ID=val
      else if (key=="address") AD=val
      else if (key=="body") BD=val
      else if (key=="date") DT=val
      else if (key=="dateMs") DMS=val
      else if (key=="read") RD=val
      else if (key=="type") TP=val
    }
    if (!first) printf ","
    first=0
    printf "{\"id\":\"%s\",\"address\":\"%s\",\"body\":\"%s\",\"date\":\"%s\",\"dateMs\":\"%s\",\"read\":\"%s\",\"type\":\"%s\"}", esc(ID),esc(AD),esc(BD),DT,DMS,RD,TP
    cnt++
  }
  END{ printf "]" }
  '
}

# 会话合并：按地址分组，每组取最新一条，输出 count/unread
# stdin: content query 原始行  $1=limit $2=filter $3=keyword
# 思路：先在 shell 按 date 倒序排，awk 里每个地址只取第一次出现（最新），
#       同时累计 count/unread，最后按出现顺序输出（已是时间倒序）。
sms_to_conv_json() {
  awk -v lim="$1" -v filter="$2" -v kw="$3" '
  function fmtDate(ms) {
    # 日期格式化由 shell 层预处理（format_dates_in_output），这里透传
    return ms
  }
  function parse(line,   F,L,key,val) {
    delete F
    L=line
    sub(/^Row: *[0-9]+ +/,"",L)
    while (L != "") {
      if (!match(L, /(^|, *)[A-Za-z_]+=/)) break
      key=substr(L,RSTART,RLENGTH); gsub(/^, */,"",key); sub(/=$/,"",key)
      L=substr(L,RSTART+RLENGTH)
      if (match(L, /, *[A-Za-z_]+=/)) { val=substr(L,1,RSTART-1); L=substr(L,RSTART); sub(/^, */,"",L) }
      else { val=L; L="" }
      F[key]=val
    }
  }
  /^Row:/ {
    parse($0, F)
    a=F["address"]
    # 统计该地址总数与未读
    cnt[a]++
    if (F["read"]=="0") un[a]++
    if (F["type"]=="1") inbox[a]=1
    if (kw!="" && (index(tolower(F["body"]),tolower(kw))>0 || index(tolower(a),tolower(kw))>0)) hit[a]=1
    # 每个地址只保留第一条（输入已按时间倒序）
    if (!(a in seen)) {
      seen[a]=1
      order[++n]=a
      id[a]=F["_id"]; body[a]=F["body"]; date[a]=F["date"]; dms[a]=F["dateMs"]
      read[a]=F["read"]; type[a]=F["type"]
    }
  }
  BEGIN{ first=1; shown=0; printf "[" }
  END {
    for (i=1;i<=n && shown<lim;i++) {
      a=order[i]
      if (filter=="unread" && un[a]==0) continue
      if (filter=="inbox" && !inbox[a]) continue
      if (kw!="" && !hit[a]) continue
      if (!first) printf ","
      first=0; shown++
      printf "{\"id\":\"%s\",\"address\":\"%s\",\"body\":\"%s\",\"date\":\"%s\",\"dateMs\":\"%s\",\"read\":\"%s\",\"type\":\"%s\",\"count\":%d,\"unread\":%d}", \
        esc(id[a]),esc(a),esc(body[a]),date[a],dms[a],read[a],type[a],cnt[a],un[a]
    }
    printf "]"
  }
  '
}

# ---------- 安全入口（默认关闭）----------
# 配置 SAFE_ENTRY=1 或 SAFE_ENTRY=自定义路径 后启用
load_safe_entry() {
  # 以 .entry 为唯一真相源（网页管理写入）；默认空=关闭
  if [ -f "$DATA_DIR/.entry" ]; then
    SAFE_ENTRY=$(cat "$DATA_DIR/.entry" 2>/dev/null | tr -d '\r\n')
    case "$SAFE_ENTRY" in
      ''|*[!A-Za-z0-9_-]*) SAFE_ENTRY="" ;;
    esac
  else
    # 首次启动：config.conf 里的 SAFE_ENTRY=1 生成随机入口，或自定义
    SAFE_ENTRY=""
    [ -f "$CONF_FILE" ] && . "$CONF_FILE" 2>/dev/null
    case "$SAFE_ENTRY" in
      1|auto|true)
        SAFE_ENTRY=$(od -An -N10 -tx1 /dev/urandom | tr -d ' \n' | cut -c1-10)
        printf '%s\n' "$SAFE_ENTRY" > "$DATA_DIR/.entry" 2>/dev/null
        chmod 600 "$DATA_DIR/.entry" 2>/dev/null
        ;;
      ''|*[!A-Za-z0-9_-]*) SAFE_ENTRY="" ;;
      *) printf '%s\n' "$SAFE_ENTRY" > "$DATA_DIR/.entry" 2>/dev/null
         chmod 600 "$DATA_DIR/.entry" 2>/dev/null ;;
    esac
  fi
  [ -n "$SAFE_ENTRY" ] && SAFE_ENTRY="/$SAFE_ENTRY"
}

gen_entry_token() {
  od -An -N10 -tx1 /dev/urandom | tr -d ' \n' | cut -c1-10
}

# ---------- API Token（网页随机生成，支持多个；外部调用 API 必须携带其一）----------
API_TOKENS_FILE=$DATA_DIR/.api_tokens
API_TOKEN_FILE=$DATA_DIR/.api_token   # 兼容旧版单 token
API_TOKENS=""

gen_api_token() {
  od -An -N24 -tx1 /dev/urandom | tr -d ' \n'
}

save_api_tokens() {
  umask 077
  printf '%s' "$1" > "$API_TOKENS_FILE" 2>/dev/null
  chmod 600 "$API_TOKENS_FILE" 2>/dev/null
  rm -f "$API_TOKEN_FILE" 2>/dev/null
}

load_api_tokens() {
  _raw=$( (cat "$API_TOKENS_FILE" 2>/dev/null; cat "$API_TOKEN_FILE" 2>/dev/null) | tr -d '\r' )
  API_TOKENS=$(printf '%s\n' "$_raw" |
    awk 'length($0)>=16 && length($0)<=128 && $0 !~ /[^A-Za-z0-9_-]/ && !seen[$0]++')
  [ -n "$API_TOKENS" ] && save_api_tokens "$API_TOKENS"
}

has_valid_api_token() {
  [ -n "$API_TOKENS" ] || return 1
  _cand="$X_API_TOKEN"
  if [ -z "$_cand" ]; then
    case "$AUTH_HEADER" in
      [Bb]earer\ *) _cand=$(printf '%s' "${AUTH_HEADER#* }" | tr -d ' ') ;;
    esac
  fi
  [ -n "$_cand" ] || return 1
  printf '%s\n' "$API_TOKENS" | grep -qxF "$_cand"
}

api_tokens_json() {
  printf '%s\n' "$API_TOKENS" | awk 'NF { printf "%s\"%s\"", (n++ ? "," : ""), $0 }'
}

get_lan_ip() {
  # 服务运行在手机上：优先取 Wi-Fi（wlan0）的局域网 IP，避免取到虚拟网卡
  _ip=$(ip -4 addr show wlan0 2>/dev/null | awk '/inet / {print $2}' | cut -d/ -f1 | head -1)
  [ -z "$_ip" ] && _ip=$(ip -4 addr show 2>/dev/null |
    awk '/inet / && $2 !~ /^127\./ && $2 !~ /^169\.254\./ {print $2}' | cut -d/ -f1 | head -1)
  [ -z "$_ip" ] && _ip=$(ifconfig 2>/dev/null |
    awk '/inet addr:/ && $3 !~ /^127\./ {print $3}' | sed 's/.*://' | head -1)
  printf '%s' "$_ip"
}

# 保存安全入口，并同步更新 WebUI 跳转地址
save_safe_entry() {
  _sse_val="$1"
  printf '%s\n' "$_sse_val" > "$DATA_DIR/.entry" 2>/dev/null
  chmod 600 "$DATA_DIR/.entry" 2>/dev/null
  _sse_target="http://127.0.0.1:8080/"
  [ -n "$_sse_val" ] && _sse_target="http://127.0.0.1:8080/$_sse_val/"
  if [ -f "$MODDIR/webroot/index.html" ]; then
    sed -i "s|http://127.0.0.1:8080/[A-Za-z0-9_-]*/|$_sse_target|g" \
      "$MODDIR/webroot/index.html" 2>/dev/null
  fi
}

# ---------- 页面 ----------
send_index() {
  if [ -f "$MODDIR/webroot/index.html" ]; then
    # 仅通过安全入口进入的登录页需要带前缀请求 API；已登录在根域名则为空串。
    # __SAFE_ENTRY_PATH__ 供会话过期/退出后跳回入口，仅出现在已授权返回的页面中。
    _api_entry=""
    [ "${1:-0}" = "1" ] && _api_entry="$SAFE_ENTRY"
    _tmp_html="$DATA_DIR/index.$$.html"
    sed "s|<head>|<head><script>window.__SAFE_ENTRY__=\"$_api_entry\";window.__SAFE_ENTRY_PATH__=\"$SAFE_ENTRY\";</script>|" \
      "$MODDIR/webroot/index.html" > "$_tmp_html"
    reply_html "200 OK" "$_tmp_html"
    rm -f "$_tmp_html" 2>/dev/null
  else
    reply_text "500 Internal Server Error" "页面文件缺失"
  fi
}
