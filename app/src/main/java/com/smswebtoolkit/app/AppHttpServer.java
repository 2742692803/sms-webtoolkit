package com.smswebtoolkit.app;

import android.content.Context;
import android.net.Uri;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 免 root 测试模式的内置 HTTP 服务。
 * 使用 App 自身 ContentResolver.query("content://sms") 读取短信（普通应用权限），
 * 不依赖 root 或命令行 content 工具。
 */
public class AppHttpServer {
    public static final String VERSION = "2.0.5";

    private final Context context;
    private final int port;
    private final File dataDir;
    private final boolean bindAll;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final ConcurrentHashMap<String, Long> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> tokens = new ConcurrentHashMap<>();
    private final SimpleDateFormat dateFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private static volatile String sCachedIndex;
    private volatile String cachedIndex;

    public AppHttpServer(Context context, int port, File dataDir, boolean bindAll) {
        this.context = context;
        this.port = port;
        this.dataDir = dataDir;
        this.bindAll = bindAll;
    }

    public boolean start() {
        try {
            String host = bindAll ? "0.0.0.0" : "127.0.0.1";
            ServerSocket ss = new ServerSocket(port, 20, InetAddress.getByName(host));
            ss.setReuseAddress(true);
            serverSocket = ss;
            running = true;
            loadTokens();
            // 进程内只解压一次首页，且异步预热，不阻塞端口监听
            pool.execute(() -> {
                long t0 = System.currentTimeMillis();
                // 预热 SecureRandom：Android 上首次 nextBytes 可能阻塞数秒，
                // 若不提前触发，用户第一次登录会明显卡顿
                randomToken();
                try { MessageDigest.getInstance("SHA-256").digest(new byte[]{1}); } catch (Exception ignored) {}
                long t1 = System.currentTimeMillis();
                cachedIndex = loadIndexHtml();
                if (sCachedIndex == null) sCachedIndex = cachedIndex;
                log("warmup: secureRandom=" + (t1 - t0) + "ms, index=" +
                        (cachedIndex == null ? "missing" : cachedIndex.length() + " chars") +
                        ", total=" + (System.currentTimeMillis() - t0) + "ms");
            });
            for (int i = 0; i < 2; i++) pool.execute(() -> {});
            log("listening on " + host + ":" + port + ", index=" +
                    (cachedIndex == null ? "missing" : cachedIndex.length() + " chars"));
            pool.execute(() -> {
                while (running) {
                    try {
                        Socket client = ss.accept();
                        pool.execute(() -> handle(client));
                    } catch (Exception e) {
                        if (!running) break;
                    }
                }
            });
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        serverSocket = null;
    }

    /* ==================== HTTP ==================== */

    private static class Request {
        final String method, path, body;
        final Map<String, String> query, headers;
        Request(String method, String path, Map<String, String> query,
                Map<String, String> headers, String body) {
            this.method = method; this.path = path; this.query = query;
            this.headers = headers; this.body = body;
        }
    }

    private static class Resp {
        final String head, body;
        Resp(String head, String body) { this.head = head; this.body = body; }
    }

    /** 从同一字节流逐字节读取一行（ISO-8859-1），避免 BufferedReader 预读导致请求体错位 */
    private static String readAsciiLine(java.io.InputStream in) throws IOException {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        if (b == -1 && baos.size() == 0) return null;
        return baos.toString("ISO-8859-1");
    }

    private void handle(Socket client) {
        final Socket sock = client;
        try {
            // 请求头与请求体必须从同一个 BufferedInputStream 读取：
            // 用 BufferedReader 读头会预读缓冲掉部分 body 字节，导致随后按 Content-Length
            // 读原始字节时永远读不满而超时
            java.io.BufferedInputStream in = new java.io.BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            while (running) {
                try {
                    sock.setSoTimeout(10000);
                } catch (Exception ignored) { break; }
                String line = readAsciiLine(in);
                if (line == null) break;
                String[] parts = line.split(" ");
                if (parts.length < 2) break;
                String method = parts[0].toUpperCase(Locale.US);
                String rawPath = parts[1];
                int qIdx = rawPath.indexOf('?');
                String path = qIdx < 0 ? rawPath : rawPath.substring(0, qIdx);
                Map<String, String> query = new HashMap<>();
                if (qIdx >= 0) {
                    for (String pair : rawPath.substring(qIdx + 1).split("&")) {
                        int eq = pair.indexOf('=');
                        if (eq > 0) query.put(urlDecode(pair.substring(0, eq)), urlDecode(pair.substring(eq + 1)));
                    }
                }
                Map<String, String> headers = new HashMap<>();
                int len = 0;
                String h;
                while ((h = readAsciiLine(in)) != null) {
                    if (h.isEmpty()) break;
                    int c = h.indexOf(':');
                    if (c > 0) {
                        String k = h.substring(0, c).trim().toLowerCase(Locale.US);
                        String v = h.substring(c + 1).trim();
                        headers.put(k, v);
                        if (k.equals("content-length")) {
                            try { len = Integer.parseInt(v); } catch (Exception ignored) {}
                        }
                    }
                }
                String body = "";
                if (len > 0) {
                    // Content-Length 是字节数，必须按字节从底层流读取后再 UTF-8 解码；
                    // 若按字符读 char[len]，含中文的请求体（字节数 > 字符数）会阻塞至超时
                    byte[] buf = new byte[len];
                    int off = 0;
                    while (off < len) {
                        int n = in.read(buf, off, len - off);
                        if (n < 0) break;
                        off += n;
                    }
                    body = new String(buf, 0, off, StandardCharsets.UTF_8);
                }
                long t0 = System.currentTimeMillis();
                Resp resp;
                try {
                    resp = route(new Request(method, path, query, headers, body));
                } catch (Throwable t) {
                    // 任何路由异常都必须返回响应，否则浏览器只会看到连接中断（Failed to fetch）
                    log("ROUTE-ERR " + path + ": " + t);
                    resp = errResp("服务内部错误: " + t);
                }
                out.write(resp.head.getBytes(StandardCharsets.UTF_8));
                out.write(resp.body.getBytes(StandardCharsets.UTF_8));
                out.flush();
                log("DONE " + method + " " + path + " " + (System.currentTimeMillis() - t0) +
                        "ms len=" + resp.body.length());
                // Connection: close：每请求新建连接，避免浏览器复用
                // 已被空闲超时（SO_TIMEOUT）关闭的连接导致 POST 报 Failed to fetch
                break;
            }
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage());
            if (!msg.contains("Read timed out") && !msg.contains("Broken pipe")) log("ERR " + e);
            try {
                OutputStream out = sock.getOutputStream();
                Resp resp = errResp("HTTP 服务异常: " + msg);
                out.write(resp.head.getBytes(StandardCharsets.UTF_8));
                out.write(resp.body.getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (Exception ignored) {}
        } finally {
            try { sock.close(); } catch (Exception ignored) {}
        }
    }

    private static Resp response(int code, String body, String extra, String type) {
        String reason;
        switch (code) {
            case 200: reason = "OK"; break;
            case 401: reason = "Unauthorized"; break;
            case 404: reason = "Not Found"; break;
            case 405: reason = "Method Not Allowed"; break;
            default: reason = "Internal Server Error";
        }
        int bytes = body.getBytes(StandardCharsets.UTF_8).length;
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n" +
                "Content-Type: " + type + "\r\n" +
                "Cache-Control: no-store\r\n" +
                "Content-Length: " + bytes + "\r\n" +
                "Connection: close\r\n" + extra + "\r\n";
        return new Resp(head, body);
    }

    private static Resp response(int code, String body) {
        return response(code, body, "", "application/json; charset=utf-8");
    }

    private static Resp json(String body) { return response(200, body); }

    private Resp route(Request req) {
        loadTokens();   // App 内修改 Token 后立即生效，无需重启服务
        String entry = getEntry();
        boolean hasPrefix = !entry.isEmpty() &&
                (req.path.equals("/" + entry) || req.path.startsWith("/" + entry + "/"));
        String path = req.path;
        if (hasPrefix) {
            path = path.substring(entry.length() + 1);
            if (path.isEmpty()) path = "/";
        }
        String cookieTok = parseCookie(req.headers.get("cookie"));
        boolean session = cookieTok != null && validSession(cookieTok);
        boolean apiTok = hasValidApiToken(req);
        boolean authed = session || apiTok;

        if (!entry.isEmpty() && !hasPrefix && !authed) {
            return response(404, "404 Not Found", "", "text/plain; charset=utf-8");
        }

        if (path.equals("/") || path.equals("/index.html")) {
            if (!req.method.equals("GET") && !req.method.equals("HEAD")) return response(405, "{\"ok\":false}");
            return serveIndex(hasPrefix);
        }
        if (path.equals("/api/auth/status") && req.method.equals("GET"))
            return json("{\"ok\":true,\"authenticated\":" + session +
                    ",\"version\":\"" + VERSION + "\"}");
        if (path.equals("/api/login") && req.method.equals("POST")) return doLogin(req);
        if (path.equals("/api/logout") && req.method.equals("POST")) {
            if (cookieTok != null) sessions.remove(cookieTok);
            return json("{\"ok\":true}");
        }
        if (!authed) return response(401, "{\"ok\":false,\"error\":\"未登录或缺少有效的 API Token\"}");

        if (path.equals("/api/entry/status") && req.method.equals("GET"))
            return json("{\"ok\":true,\"enabled\":" + !entry.isEmpty() + ",\"entry\":\"" + entry + "\"}");
        if (path.equals("/api/entry") && req.method.equals("POST")) {
            if (!session) return response(401, "{\"ok\":false,\"error\":\"请在网页登录后管理安全入口\"}");
            String action = jsonString(req.body, "action");
            String next = entry;
            if ("disable".equals(action)) next = "";
            else if ("rotate".equals(action)) next = randomEntry();
            else if ("set".equals(action)) next = jsonString(req.body, "value").replaceAll("^/+|/+$", "");
            else if ("enable".equals(action) && entry.isEmpty()) next = randomEntry();
            else if (!"enable".equals(action)) return response(400, "{\"ok\":false,\"error\":\"未知操作\"}");
            saveEntry(next);
            String cur = getEntry();
            return json("{\"ok\":true,\"enabled\":" + !cur.isEmpty() + ",\"entry\":\"" + cur + "\",\"changed\":true}");
        }
        if (path.equals("/api/token/status") && req.method.equals("GET")) {
            if (!session) return response(401, "{\"ok\":false,\"error\":\"请在网页登录后管理 API Token\"}");
            return json(tokensResult());
        }
        if (path.equals("/api/token/create") || path.equals("/api/token/rotate")) {
            if (!session) return response(401, "{\"ok\":false,\"error\":\"请在网页登录后管理 API Token\"}");
            String t = randomToken();
            tokens.put(t, true);
            saveTokens();
            return json("{\"ok\":true,\"token\":\"" + t + "\",\"tokens\":" + tokenListJson() + "}");
        }
        if (path.equals("/api/token/delete") && req.method.equals("POST")) {
            if (!session) return response(401, "{\"ok\":false,\"error\":\"请在网页登录后管理 API Token\"}");
            int removed = tokens.remove(jsonString(req.body, "token")) != null ? 1 : 0;
            saveTokens();
            return json("{\"ok\":true,\"removed\":" + removed + ",\"tokens\":" + tokenListJson() + "}");
        }
        if (path.equals("/api/token/clear") || path.equals("/api/token/disable")) {
            if (!session) return response(401, "{\"ok\":false,\"error\":\"请在网页登录后管理 API Token\"}");
            tokens.clear(); saveTokens();
            return json("{\"ok\":true,\"tokens\":[]}");
        }
        if (path.equals("/api/sms") && req.method.equals("GET")) return doSms(req);
        if (path.equals("/api/conversation") && req.method.equals("GET")) return doConversation(req);
        if (path.equals("/api/sms/send") && req.method.equals("POST")) return doSend(req);
        return response(404, "{\"ok\":false,\"error\":\"该接口在免 root 测试模式下未实现\"}");
    }

    /* ==================== 业务 ==================== */

    /** 服务启动时解压一次首页，之后复用缓存，避免每次登录都读 APK 压缩包 */
    private String loadIndexHtml() {
        try (ZipInputStream zis = new ZipInputStream(context.getAssets().open("payload.zip"))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if ("webroot/index.html".equals(e.getName())) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = zis.read(buf)) > 0) bos.write(buf, 0, n);
                    return new String(bos.toByteArray(), StandardCharsets.UTF_8);
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private Resp serveIndex(boolean hasPrefix) {
        String html = cachedIndex;
        if (html == null) html = sCachedIndex;
        if (html == null) {
            html = loadIndexHtml();
            cachedIndex = html;
            sCachedIndex = html;
        }
        if (html == null) return response(500, "页面文件缺失", "", "text/plain; charset=utf-8");
        String entry = getEntry();
        String apiEntry = hasPrefix ? "/" + entry : "";
        String inject = "<script>window.__SAFE_ENTRY__=\"" + apiEntry +
                "\";window.__SAFE_ENTRY_PATH__=\"" + entry + "\";</script>";
        return response(200, html.replace("<head>", "<head>" + inject), "", "text/html; charset=utf-8");
    }

    private Resp doLogin(Request req) {
        String pw = jsonString(req.body, "password");
        Map<String, String> conf = readConf(new File(dataDir, "auth.conf"));
        String salt = conf.get("AUTH_SALT");
        String hash = conf.get("AUTH_HASH");
        boolean ok = (salt == null || hash == null) ? "123456".equals(pw)
                : sha256Hex(salt + pw).equalsIgnoreCase(hash);
        if (!ok) return response(401, "{\"ok\":false,\"error\":\"密码不正确\"}");
        String tok = randomToken();
        sessions.put(tok, System.currentTimeMillis() + 12 * 60 * 60 * 1000);
        Resp r = json("{\"ok\":true}");
        return new Resp(r.head.replace("\r\n\r\n",
                "\r\nSet-Cookie: sms_session=" + tok +
                "; Path=/; HttpOnly; SameSite=Strict; Max-Age=43200\r\n\r\n"), r.body);
    }

    private static final String ACTION_SMS_SENT = "com.smswebtoolkit.app.SMS_SENT";

    private static class SmsRow {
        final String id, address, body, date, read, type;
        final long dateMs;
        SmsRow(String id, String address, String body, long dateMs, String date, String read, String type) {
            this.id = id; this.address = address; this.body = body;
            this.dateMs = dateMs; this.date = date; this.read = read; this.type = type;
        }
    }

    /** 核心：App 自身 ContentResolver 普通应用权限查询 */
    private List<SmsRow> querySms(String where, String[] args) {
        List<SmsRow> rows = new ArrayList<>();
        try {
            android.database.Cursor c = context.getContentResolver().query(
                    Uri.parse("content://sms"),
                    new String[]{"_id", "address", "body", "date", "read", "type"},
                    where, args, "date DESC");
            if (c == null) return rows;
            try {
                int iId = c.getColumnIndex("_id"), iAddr = c.getColumnIndex("address"),
                    iBody = c.getColumnIndex("body"), iDate = c.getColumnIndex("date"),
                    iRead = c.getColumnIndex("read"), iType = c.getColumnIndex("type");
                while (c.moveToNext()) {
                    long ms = iDate >= 0 ? c.getLong(iDate) : 0L;
                    rows.add(new SmsRow(
                            iId >= 0 ? nvl(c.getString(iId)) : "",
                            iAddr >= 0 ? nvl(c.getString(iAddr)) : "",
                            iBody >= 0 ? nvl(c.getString(iBody)) : "",
                            ms, dateFmt.format(new Date(ms)),
                            iRead >= 0 ? nvl(c.getString(iRead)) : "0",
                            iType >= 0 ? nvl(c.getString(iType)) : "1"));
                }
            } finally { c.close(); }
        } catch (Exception e) {
            writeMode("error:" + String.valueOf(e.getMessage()).substring(0,
                    Math.min(120, String.valueOf(e.getMessage()).length())));
        }
        writeMode("app");
        return rows;
    }

    private Resp doSms(Request req) {
        int limit = 100;
        try { limit = Integer.parseInt(req.query.get("limit")); } catch (Exception ignored) {}
        limit = Math.max(1, Math.min(2000, limit));
        String filter = orEmpty(req.query.get("filter"));
        String keyword = orEmpty(req.query.get("keyword")).toLowerCase(Locale.US);
        List<SmsRow> rows = querySms(null, null);

        class Conv {
            SmsRow first; int count, unread; boolean hasInbox, hit;
            Conv(SmsRow r) { first = r; }
        }
        Map<String, Conv> map = new LinkedHashMap<>();
        for (SmsRow r : rows) {
            Conv c = map.get(r.address);
            if (c == null) { c = new Conv(r); map.put(r.address, c); }
            c.count++;
            if ("0".equals(r.read)) c.unread++;
            if ("1".equals(r.type)) c.hasInbox = true;
            if (keyword.isEmpty() || r.body.toLowerCase(Locale.US).contains(keyword)
                    || r.address.toLowerCase(Locale.US).contains(keyword)) c.hit = true;
        }
        StringBuilder items = new StringBuilder();
        int shown = 0;
        for (Conv c : map.values()) {
            if (!c.hit) continue;
            if ("unread".equals(filter) && c.unread == 0) continue;
            if ("inbox".equals(filter) && !c.hasInbox) continue;
            if (shown >= limit) break;
            if (shown++ > 0) items.append(',');
            SmsRow r = c.first;
            items.append("{\"id\":").append(j(r.id))
                 .append(",\"address\":").append(j(r.address))
                 .append(",\"body\":").append(j(r.body))
                 .append(",\"date\":").append(j(r.date))
                 .append(",\"dateMs\":\"").append(r.dateMs).append("\"")
                 .append(",\"read\":").append(j(r.read))
                 .append(",\"type\":").append(j(r.type))
                 .append(",\"count\":").append(c.count)
                 .append(",\"unread\":").append(c.unread).append('}');
        }
        return json("{\"ok\":true,\"count\":" + map.size() + ",\"limit\":" + limit +
                ",\"device\":\"local\",\"items\":[" + items + "]}");
    }

    /** 统一构造成功/失败 JSON，所有动态文本经 j() 转义，避免 ROM 异常消息破坏 JSON */
    private Resp okResp(String extra) {
        return json("{\"ok\":true" + extra + "}");
    }
    private Resp errResp(String msg) {
        return json("{\"ok\":false,\"error\":" + j(msg == null ? "未知错误" : msg) + "}");
    }

    /** GSM 7bit 中需转义（占 2 septet）或标准表中不存在的字符 */
    private static final String GSM_7BIT_UNSAFE = "^{}\\[\\]|~`";

    /** 本地切分长短信（divideMessage() 在 ColorOS 17 等 ROM 上可能抛异常时的降级实现） */
    private static java.util.ArrayList<String> splitLongSms(String message) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        if (message.isEmpty()) return out;
        boolean gsm7 = true;
        for (int i = 0; i < message.length(); i++) {
            char c = message.charAt(i);
            if (c > 0x7F || GSM_7BIT_UNSAFE.indexOf(c) >= 0) { gsm7 = false; break; }
        }
        int multi = gsm7 ? 153 : 67;
        int pos = 0;
        while (pos < message.length()) {
            int e = Math.min(pos + multi, message.length());
            out.add(message.substring(pos, e));
            pos = e;
        }
        return out;
    }

    /** 普通应用权限发送短信：直接使用系统 SmsManager（需 SEND_SMS 运行时权限） */
    private Resp doSend(Request req) {
        String number = jsonString(req.body, "number");
        String text = jsonString(req.body, "text");
        if (number == null || number.trim().isEmpty()) return errResp("请填写收件人");
        number = number.trim();
        if (text == null || text.isEmpty()) return errResp("请填写短信内容");
        if (text.length() > 500) return errResp("短信内容过长（最多 500 字）");
        if (!number.matches("[0-9+\\-\\s]{5,25}")) return errResp("收件人号码格式不正确");
        if (android.os.Build.VERSION.SDK_INT >= 23 && context.checkSelfPermission(
                android.Manifest.permission.SEND_SMS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED)
            return errResp("缺少发送短信权限，请在 App「🛡 权限」中授权");

        // 发送结果通过 sentIntent 广播同步等待（30 秒超时）
        final String token = randomToken();
        final int requestCode = (int) (System.currentTimeMillis() & 0x7fffffff);
        // 显式 Intent（setPackage）+ FLAG_IMMUTABLE：targetSdk 34+ 禁止
        // FLAG_MUTABLE + 隐式 Intent；回执码由系统 PendingIntent.send(code) 传递，
        // 不受 mutability 影响，IMMUTABLE 更安全且全版本兼容
        android.content.Intent sent = new android.content.Intent(ACTION_SMS_SENT)
                .setPackage(context.getPackageName())
                .putExtra("token", token);
        int flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT
                | android.app.PendingIntent.FLAG_ONE_SHOT
                | android.app.PendingIntent.FLAG_IMMUTABLE;
        android.app.PendingIntent sentIntent;
        try {
            sentIntent = android.app.PendingIntent.getBroadcast(context, requestCode, sent, flags);
        } catch (Exception e) {
            return errResp("创建发送回执失败: " + e.getMessage());
        }

        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        // 初值用 MIN_VALUE 区分「未收到回执」；发送成功回执码是 Activity.RESULT_OK (-1)
        final int[] resultCode = { Integer.MIN_VALUE };
        final android.content.BroadcastReceiver receiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context c, android.content.Intent i) {
                if (!token.equals(i.getStringExtra("token"))) return;
                resultCode[0] = getResultCode();
                latch.countDown();
            }
        };
        android.content.IntentFilter filter = new android.content.IntentFilter(ACTION_SMS_SENT);
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(receiver, filter);
            }
        } catch (Exception e) {
            return errResp("注册发送回调失败: " + e.getMessage());
        }

        try {
            android.telephony.SmsManager sm = android.telephony.SmsManager.getDefault();
            // 长短信：divideMessage() 在 ColorOS 17 等 ROM 上会调用
            // TelephonyManager.getGroupIdLevel1() 抛异常，失败时降级本地切分（借鉴 SmsForwarder）
            java.util.ArrayList<String> parts;
            try {
                parts = sm.divideMessage(text);
            } catch (Throwable t) {
                parts = splitLongSms(text);
            }
            if (parts == null || parts.isEmpty()) parts = splitLongSms(text);
            if (parts.size() > 1) {
                java.util.ArrayList<android.app.PendingIntent> sentIntents =
                        new java.util.ArrayList<>();
                for (int i = 0; i < parts.size(); i++) sentIntents.add(sentIntent);
                sm.sendMultipartTextMessage(number, null, parts, sentIntents, null);
            } else {
                sm.sendTextMessage(number, null, text, sentIntent, null);
            }
            boolean got = latch.await(30, java.util.concurrent.TimeUnit.SECONDS);
            if (!got) {
                return okResp(",\"result\":\"sent\",\"note\":\"已调用系统发送（30 秒内未收到回执，可能无 SIM 卡或运营商延迟）\"");
            }
            int code = resultCode[0];
            // 成功回执码 = Activity.RESULT_OK (-1)；0 不是标准成功码但个别 ROM 会用，一并接受
            if (code == android.app.Activity.RESULT_OK || code == 0) {
                return okResp(",\"result\":\"sent\"");
            }
            String reason;
            switch (code) {
                case android.telephony.SmsManager.RESULT_ERROR_RADIO_OFF:    reason = "无线电已关闭"; break;
                case android.telephony.SmsManager.RESULT_ERROR_NO_SERVICE:   reason = "无移动网络服务"; break;
                case android.telephony.SmsManager.RESULT_ERROR_NULL_PDU:     reason = "PDU 构造失败"; break;
                case android.telephony.SmsManager.RESULT_ERROR_GENERIC_FAILURE:
                default:                                                     reason = "通用失败（回执码 " + code + "）"; break;
            }
            return errResp("发送失败：" + reason);
        } catch (Throwable e) {
            return errResp("发送失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            try { context.unregisterReceiver(receiver); } catch (Exception ignored) {}
        }
    }

    private Resp doConversation(Request req) {
        String addr = orEmpty(req.query.get("address"));
        List<SmsRow> rows = querySms("address=?", new String[]{addr});
        StringBuilder items = new StringBuilder();
        for (int i = rows.size() - 1; i >= 0; i--) {
            if (items.length() > 0) items.append(',');
            SmsRow r = rows.get(i);
            items.append("{\"id\":").append(j(r.id))
                 .append(",\"address\":").append(j(r.address))
                 .append(",\"body\":").append(j(r.body))
                 .append(",\"date\":").append(j(r.date))
                 .append(",\"dateMs\":\"").append(r.dateMs).append("\"")
                 .append(",\"read\":").append(j(r.read))
                 .append(",\"type\":").append(j(r.type)).append('}');
        }
        return json("{\"ok\":true,\"count\":" + rows.size() +
                ",\"address\":" + j(addr) + ",\"items\":[" + items + "]}");
    }

    private void log(String msg) {
        try {
            String ts = dateFmt.format(new java.util.Date());
            java.nio.file.Files.write(new File(dataDir, "server.log").toPath(),
                    (ts + " " + msg + "\n").getBytes(StandardCharsets.UTF_8),
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception ignored) {}
    }

    /* ==================== 工具 ==================== */

    private static String nvl(String s) { return s == null ? "" : s; }
    private static String orEmpty(String s) { return s == null ? "" : s; }

    private static String parseCookie(String header) {
        if (header == null) return null;
        for (String p : header.split(";")) {
            String kv = p.trim();
            if (kv.startsWith("sms_session=")) return kv.substring("sms_session=".length());
        }
        return null;
    }

    private boolean validSession(String tok) {
        Long exp = sessions.get(tok);
        if (exp == null) return false;
        if (exp < System.currentTimeMillis()) { sessions.remove(tok); return false; }
        return true;
    }

    private boolean hasValidApiToken(Request req) {
        if (tokens.isEmpty()) return false;
        String auth = orEmpty(req.headers.get("authorization"));
        String cand = auth.startsWith("Bearer ") ? auth.substring(7).trim()
                : orEmpty(req.headers.get("x-api-token")).trim();
        return !cand.isEmpty() && tokens.containsKey(cand);
    }

    private String getEntry() {
        try { return new String(java.nio.file.Files.readAllBytes(new File(dataDir, ".entry").toPath()),
                StandardCharsets.UTF_8).trim().replaceAll("^/+|/+$", ""); }
        catch (Exception e) { return ""; }
    }

    private void saveEntry(String v) {
        try {
            File f = new File(dataDir, ".entry");
            java.nio.file.Files.write(f.toPath(), v.getBytes(StandardCharsets.UTF_8));
            f.setReadable(false, false); f.setReadable(true, true);
            f.setWritable(false, false); f.setWritable(true, true);
            writeMode("app");
        } catch (Exception ignored) {}
    }

    private Map<String, String> readConf(File f) {
        Map<String, String> out = new HashMap<>();
        if (!f.exists()) return out;
        try {
            for (String line : java.nio.file.Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                int i = line.indexOf('=');
                if (i > 0) out.put(line.substring(0, i).trim(), line.substring(i + 1).trim());
            }
        } catch (Exception ignored) {}
        return out;
    }

    private void loadTokens() {
        tokens.clear();
        File f = new File(dataDir, ".api_tokens");
        if (!f.exists()) return;
        try {
            for (String line : java.nio.file.Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                String t = line.trim();
                if (t.length() >= 16) tokens.put(t, true);
            }
        } catch (Exception ignored) {}
    }

    private void saveTokens() {
        try {
            StringBuilder sb = new StringBuilder();
            for (String t : tokens.keySet()) sb.append(t).append('\n');
            java.nio.file.Files.write(new File(dataDir, ".api_tokens").toPath(),
                    sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    private String tokensResult() {
        return "{\"ok\":true,\"tokens\":" + tokenListJson() + "}";
    }

    private String tokenListJson() {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (String t : tokens.keySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(j(t));
        }
        return sb.append(']').toString();
    }

    private void writeMode(String mode) {
        try { java.nio.file.Files.write(new File(dataDir, "query_mode").toPath(),
                mode.getBytes(StandardCharsets.UTF_8)); } catch (Exception ignored) {}
    }

    private static String sha256Hex(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b & 0xFF));
            return sb.toString();
        } catch (Exception e) { return ""; }
    }

    private static String randomToken() {
        byte[] b = new byte[24];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    private static String randomEntry() {
        String ab = "abcdefghijkmnopqrstuvwxyz23456789";
        SecureRandom r = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) sb.append(ab.charAt(r.nextInt(ab.length())));
        return sb.toString();
    }

    private static String urlDecode(String s) {
        try { return URLDecoder.decode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    private static final Pattern JSON_STR = Pattern.compile("\"([^\"]+)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");

    private static String jsonString(String body, String key) {
        Matcher m = JSON_STR.matcher(body);
        while (m.find()) {
            if (key.equals(m.group(1))) {
                return m.group(2).replace("\\\"", "\"").replace("\\\\", "\\")
                        .replace("\\n", "\n").replace("\\r", "\r").replace("\\t", "\t");
            }
        }
        return "";
    }

    /** 完整 JSON 字符串转义（含 U+0000–U+001F 控制字符） */
    private static String j(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch);
            }
        }
        return sb.append('"').toString();
    }
}
