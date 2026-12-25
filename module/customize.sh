#!/system/bin/sh
# ===================================================================
#  SMS WebToolkit · KernelSU / Magisk 模块安装脚本
# ===================================================================
SKIPUNZIP=1

ui_print "- 正在安装 SMS WebToolkit 模块"

# 目标目录
MODPATH_REAL=${MODPATH:-/data/adb/modules/sms_webtoolkit}

# 自动卸载旧模块（id=sms_viewer）。
# 旧 id 的模块目录若存在且仍启用，会与新模块同时占用 8080 端口。
# 这里先把旧模块标记为移除，使管理器在下次重启时自动清理它。
OLD_MOD=/data/adb/modules/sms_viewer
if [ -d "$OLD_MOD" ]; then
  ui_print "- 检测到旧模块 sms_viewer，自动移除"
  rm -f "$OLD_MOD/disable" 2>/dev/null
  touch "$OLD_MOD/remove" 2>/dev/null
  # 若旧模块进程正在运行，先停掉，避免端口冲突持续到重启
  if [ -f "$OLD_MOD/bin/stop.sh" ]; then
    sh "$OLD_MOD/bin/stop.sh" >/dev/null 2>&1
  fi
  ui_print "- 旧模块已标记移除，重启后生效"
fi

# 兼容旧数据目录：若存在旧的 /data/adb/sms-viewer 且新目录为空，迁移过来
OLD_DATA=/data/adb/sms-viewer
NEW_DATA=/data/adb/sms-webtoolkit
if [ -d "$OLD_DATA" ] && [ ! -f "$NEW_DATA/config.conf" ]; then
  ui_print "- 迁移旧配置到新数据目录"
  mkdir -p "$NEW_DATA" 2>/dev/null
  cp -a "$OLD_DATA/." "$NEW_DATA/" 2>/dev/null
fi

ui_print "- 解压模块文件"
unzip -o "$ZIPFILE" -x 'META-INF/*' -d "$MODPATH" >&2

# 设置权限（webroot 由 KernelSU 自动处理权限与 SELinux context，这里不碰）
ui_print "- 设置文件权限"
for d in bin lib assets META-INF; do
  [ -d "$MODPATH/$d" ] && set_perm_recursive "$MODPATH/$d" 0 0 0755 0644 2>/dev/null
done
set_perm "$MODPATH/bin/handler.sh" 0 0 0755
set_perm "$MODPATH/bin/start.sh" 0 0 0755
set_perm "$MODPATH/bin/stop.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/lib/core.sh" 0 0 0644

# 数据目录
DATA_DIR=/data/adb/sms-webtoolkit
mkdir -p "$DATA_DIR/sessions" 2>/dev/null
chmod 700 "$DATA_DIR" 2>/dev/null
chmod 700 "$DATA_DIR/sessions" 2>/dev/null

# 首次安装生成默认配置
if [ ! -f "$DATA_DIR/config.conf" ]; then
  cat > "$DATA_DIR/config.conf" <<'EOF'
# SMS WebToolkit 配置
# PORT: 监听端口
PORT=8080
# BIND_ALL: 1=局域网可访问  0=仅本机(127.0.0.1)
BIND_ALL=1
# SAFE_ENTRY: 安全入口（默认空=关闭）
# 设为 1 自动生成随机入口；或设为自定义路径如 my-secret
# 启用后必须带 /<入口> 访问，否则 404
SAFE_ENTRY=
EOF
  chmod 600 "$DATA_DIR/config.conf" 2>/dev/null
  ui_print "- 已生成默认配置：端口 8080，局域网可访问"
fi

# 若启用了安全入口，更新 WebUI 跳转地址，使 KSU 按钮直接跳到正确入口
. "$DATA_DIR/config.conf" 2>/dev/null || true
_ENTRY=""
case "$SAFE_ENTRY" in
  1|auto|true)
    [ -f "$DATA_DIR/.entry" ] && _ENTRY=$(cat "$DATA_DIR/.entry" 2>/dev/null | tr -d '\r\n')
    ;;
  [A-Za-z0-9_-]*) _ENTRY="$SAFE_ENTRY" ;;
esac
if [ -n "$_ENTRY" ]; then
  sed -i "s|http://127.0.0.1:8080/|http://127.0.0.1:8080/$_ENTRY/|g" \
    "$MODPATH/webroot/index.html" 2>/dev/null
  ui_print "- 安全入口已启用：/$_ENTRY"
fi

ui_print "- 安装完成"
ui_print "- 默认密码 123456，请登录后立即修改"
ui_print "- 访问地址：http://<手机IP>:8080${_ENTRY:+/$_ENTRY}"
ui_print "- 控制脚本：$MODPATH/bin/start.sh / stop.sh"
