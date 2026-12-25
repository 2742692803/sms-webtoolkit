package com.smswebtoolkit.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 短信网页工具箱 · Android 安装版
 *
 * 有 root 时：把内置的服务端（shell HTTP 守护进程 + SmsSender.dex）部署到
 * /data/adb/sms-webtoolkit 并启动常驻守护进程，WebView 访问本机 Web 界面。
 * 无 root 时：同样可进入 App，查看说明并修改配置（端口/监听/安全入口/密码/自启），
 * 获得 root 授权后点「启动服务」即可应用配置并启动守护进程。
 */
public class MainActivity extends Activity {

    private static final String DATA_DIR = "/data/adb/sms-webtoolkit";
    private static final String START_SH = DATA_DIR + "/bin/start.sh";
    private static final String STOP_SH = DATA_DIR + "/bin/stop.sh";
    private static final String LOG_FILE = DATA_DIR + "/server.log";
    private static final String CONFIG_FILE = DATA_DIR + "/config.conf";
    private static final String ENTRY_FILE = DATA_DIR + "/.entry";
    private static final String AUTH_FILE = DATA_DIR + "/auth.conf";
    private static final String AUTOSTART_SH = "/data/adb/service.d/sms-webtoolkit.sh";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private WebView webView;
    private TextView statusView;
    private SharedPreferences prefs;
    private boolean rootOk = false;

    private int port = 8080;
    private boolean bindAll = true;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("settings", Context.MODE_PRIVATE);
        port = loadPort();
        bindAll = prefs.getBoolean("bind_all", true);
        buildUi();
        startInit();
    }

    /* ==================== 界面 ==================== */

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFFF5F6FA);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(0xFFFFFFFF);
        bar.setPadding(dp(12), dp(10), dp(12), dp(10));

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("📱 短信网页工具箱");
        title.setTextSize(15);
        title.setTextColor(0xFF24292F);
        row1.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        statusView = new TextView(this);
        statusView.setText("正在检查 root…");
        statusView.setTextSize(12);
        statusView.setTextColor(0xFF6B7280);
        row1.addView(statusView);
        bar.addView(row1, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setGravity(Gravity.CENTER_VERTICAL);
        row2.setPadding(0, dp(8), 0, 0);

        row2.addView(makeBtn("⚙ 配置", v -> showConfigDialog()));
        row2.addView(makeBtn("启动/重启", v -> restartService()));
        row2.addView(makeBtn("停止", v -> stopService()));
        row2.addView(makeBtn("日志", v -> showLog()));

        bar.addView(row2, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        webView = new WebView(this);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                return !url.startsWith(webOrigin()) && !url.startsWith("http://localhost:");
            }
        });
        root.addView(webView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
    }

    private Button makeBtn(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(12);
        b.setPadding(dp(10), dp(4), dp(10), dp(4));
        b.setOnClickListener(listener);
        return b;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void setStatus(final String s) {
        ui.post(() -> statusView.setText(s));
    }

    private void toast(final String s) {
        ui.post(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show());
    }

    private String webOrigin() {
        return "http://127.0.0.1:" + port;
    }

    private int loadPort() {
        try {
            int p = Integer.parseInt(prefs.getString("port", "8080"));
            return (p >= 1 && p <= 65535) ? p : 8080;
        } catch (Exception e) {
            return 8080;
        }
    }

    /* ==================== 初始化 ==================== */

    private void startInit() {
        new Thread(() -> {
            RootResult r = execRoot("id -u");
            rootOk = (r.code == 0 && "0".equals(r.out.trim()));
            if (!rootOk) {
                setStatus("⚠️ 未获得 root · 可先点「⚙ 配置」");
                ui.post(this::showNoRootPage);
                return;
            }
            setStatus("✅ root 已授权，正在部署服务…");
            if (!deployAndStart()) return;
            ui.post(() -> webView.loadUrl(webOrigin() + "/"));
            setStatus("✅ 服务运行中 · 127.0.0.1:" + port);
        }, "sms-init").start();
    }

    private void showNoRootPage() {
        String html = "<!DOCTYPE html><html lang='zh-CN'><head><meta charset='UTF-8'>" +
                "<meta name='viewport' content='width=device-width,initial-scale=1'>" +
                "<style>body{font-family:-apple-system,sans-serif;background:#f5f6fa;color:#24292f;" +
                "padding:28px 20px;line-height:1.8}h1{font-size:20px;margin-bottom:12px}" +
                "p{font-size:14px;color:#6b7280;margin-bottom:10px}" +
                ".card{background:#fff;border:1px solid #e2e5ee;border-radius:12px;padding:20px}" +
                "code{background:#eef2ff;padding:2px 6px;border-radius:4px;color:#3730a3}</style></head>" +
                "<body><div class='card'><h1>🔒 等待 root 授权</h1>" +
                "<p>当前未获得 root 权限，守护进程尚未启动，短信功能不可用。</p>" +
                "<p>你也可以先点击上方 <b>⚙ 配置</b> 修改端口、监听范围、安全入口、访问密码和开机自启，配置会保存在本机。</p>" +
                "<p>设备已 root（Magisk / KernelSU / APatch）时，授权后点上方 <b>启动/重启</b> 即会应用配置并启动服务。</p>" +
                "<p>排查命令：<code>su -c id</code> 应返回 <code>uid=0</code>。</p>" +
                "</div></body></html>";
        webView.loadDataWithBaseURL("about:blank", html, "text/html", "UTF-8", null);
    }

    /** 部署内置服务并启动守护进程，返回是否成功 */
    private boolean deployAndStart() {
        try {
            unzipPayload();
        } catch (IOException e) {
            setStatus("❌ 解压内置服务失败: " + e.getMessage());
            return false;
        }

        String payload = new File(getFilesDir(), "payload").getAbsolutePath();
        String deploy =
                "mkdir -p " + DATA_DIR + " && " +
                "cp -r " + shellQuote(payload) + "/. " + DATA_DIR + "/ && " +
                "chmod 755 " + DATA_DIR + "/bin/*.sh && " +
                "sh " + STOP_SH + " >/dev/null 2>&1; " +
                "sh " + START_SH;
        RootResult dep = execRoot(deploy);
        if (dep.code != 0 && !dep.out.contains("已启动")) {
            setStatus("❌ 部署失败: " + firstLine(dep.out));
            return false;
        }
        setStatus("⏳ 等待服务启动…");
        if (!waitForPort(8000)) {
            setStatus("❌ 服务未监听 " + port + " 端口，请查看日志");
            return false;
        }
        return true;
    }

    /** 解压 assets/payload.zip 到应用私有 files/payload 目录 */
    private void unzipPayload() throws IOException {
        File outDir = new File(getFilesDir(), "payload");
        deleteRecursive(outDir);
        if (!outDir.mkdirs()) throw new IOException("无法创建目录 " + outDir);

        ZipInputStream zis = new ZipInputStream(getAssets().open("payload.zip"));
        try {
            ZipEntry e;
            byte[] buf = new byte[8192];
            while ((e = zis.getNextEntry()) != null) {
                File target = new File(outDir, e.getName());
                String canonical = target.getCanonicalPath();
                if (!canonical.startsWith(outDir.getCanonicalPath() + File.separator)) {
                    throw new IOException("非法 zip 路径: " + e.getName());
                }
                if (e.isDirectory()) {
                    target.mkdirs();
                } else {
                    File parent = target.getParentFile();
                    if (parent != null) parent.mkdirs();
                    OutputStream os = new FileOutputStream(target);
                    try {
                        int n;
                        while ((n = zis.read(buf)) > 0) os.write(buf, 0, n);
                    } finally {
                        os.close();
                    }
                }
                zis.closeEntry();
            }
        } finally {
            zis.close();
        }
    }

    private static void deleteRecursive(File f) {
        if (!f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) for (File c : children) deleteRecursive(c);
        }
        f.delete();
    }

    /* ==================== 配置面板 ==================== */

    private void showConfigDialog() {
        ScrollView sv = new ScrollView(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(16), dp(8), dp(16), dp(8));

        TextView tPort = label("服务端口（1-65535）");
        EditText ePort = input(String.valueOf(port));
        ePort.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);

        CheckBox cBind = new CheckBox(this);
        cBind.setText("监听所有网卡（关闭则仅本机 127.0.0.1）");
        cBind.setChecked(bindAll);

        TextView tEntry = label("安全入口（留空 = 关闭；仅未登录时需要）");
        LinearLayout entryRow = new LinearLayout(this);
        entryRow.setOrientation(LinearLayout.HORIZONTAL);
        EditText eEntry = input(prefs.getString("entry", ""));
        entryRow.addView(eEntry, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button bRand = makeBtn("随机", v -> eEntry.setText(randomEntry()));

        TextView tPwd = label("新访问密码（留空 = 不修改，至少 6 位）");
        EditText ePwd = input("");
        ePwd.setInputType(android.text.InputType.TYPE_CLASS_TEXT |
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);

        CheckBox cAuto = new CheckBox(this);
        cAuto.setText("开机自启（需 root）");
        cAuto.setChecked(prefs.getBoolean("autostart", false));

        form.addView(tPort); form.addView(ePort);
        form.addView(cBind);
        form.addView(tEntry); entryRow.addView(bRand); form.addView(entryRow);
        form.addView(tPwd); form.addView(ePwd);
        form.addView(cAuto);
        sv.addView(form);

        new AlertDialog.Builder(this)
                .setTitle("⚙ 服务配置")
                .setView(sv)
                .setPositiveButton("保存", (d, w) -> saveConfig(
                        ePort.getText().toString().trim(),
                        cBind.isChecked(),
                        eEntry.getText().toString().trim().replaceAll("^/+|/+$", ""),
                        ePwd.getText().toString(),
                        cAuto.isChecked()))
                .setNegativeButton("取消", null)
                .show();
    }

    private TextView label(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(12);
        t.setTextColor(0xFF6B7280);
        t.setPadding(0, dp(10), 0, dp(4));
        return t;
    }

    private EditText input(String value) {
        EditText e = new EditText(this);
        e.setText(value);
        e.setTextSize(14);
        e.setSingleLine(true);
        return e;
    }

    private void saveConfig(final String portStr, final boolean bindAllVal,
                            final String entryVal, final String newPwd,
                            final boolean autostart) {
        int newPort;
        try {
            newPort = Integer.parseInt(portStr);
            if (newPort < 1 || newPort > 65535) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            toast("端口需为 1–65535 的数字");
            return;
        }
        if (!newPwd.isEmpty() && newPwd.length() < 6) {
            toast("新密码至少 6 位");
            return;
        }
        if (!entryVal.isEmpty() && !entryVal.matches("[A-Za-z0-9_-]{3,64}")) {
            toast("安全入口需为 3–64 位字母/数字/下划线/连字符");
            return;
        }

        port = newPort;
        bindAll = bindAllVal;
        prefs.edit()
                .putString("port", String.valueOf(port))
                .putBoolean("bind_all", bindAllVal)
                .putString("entry", entryVal)
                .putBoolean("autostart", autostart)
                .apply();

        if (!rootOk) {
            toast("已保存到本机，获得 root 并启动服务后生效");
            return;
        }

        new Thread(() -> {
            StringBuilder cmd = new StringBuilder();
            cmd.append("mkdir -p ").append(DATA_DIR).append(" && ")
               .append("printf '%s' ").append(shellQuote("PORT=" + port + "\nBIND_ALL=" + (bindAllVal ? 1 : 0) + "\n"))
               .append(" > ").append(CONFIG_FILE).append(" && ")
               .append("printf '%s' ").append(shellQuote(entryVal))
               .append(" > ").append(ENTRY_FILE).append(" && ")
               .append("chmod 600 ").append(CONFIG_FILE).append(" ").append(ENTRY_FILE);

            if (!newPwd.isEmpty()) {
                String salt = readAuthSalt();
                if (TextUtils.isEmpty(salt)) salt = randomHex(8);
                String hash = sha256Hex(salt + newPwd);
                cmd.append(" && printf '%s' ")
                   .append(shellQuote("AUTH_SALT=" + salt + "\nAUTH_HASH=" + hash + "\nAUTH_DEFAULT=0\n"))
                   .append(" > ").append(AUTH_FILE)
                   .append(" && chmod 600 ").append(AUTH_FILE);
            }
            if (autostart) {
                cmd.append(" && mkdir -p /data/adb/service.d && printf '%s' ")
                   .append(shellQuote("#!/system/bin/sh\nsh " + START_SH + "\n"))
                   .append(" > ").append(AUTOSTART_SH)
                   .append(" && chmod 755 ").append(AUTOSTART_SH);
            } else {
                cmd.append(" && rm -f ").append(AUTOSTART_SH);
            }
            cmd.append(" && sh ").append(STOP_SH).append(" >/dev/null 2>&1; sh ").append(START_SH);

            RootResult r = execRoot(cmd.toString());
            if (r.code != 0 && !r.out.contains("已启动")) {
                setStatus("❌ 配置写入失败: " + firstLine(r.out));
                return;
            }
            if (!waitForPort(8000)) {
                setStatus("❌ 服务未监听 " + port + " 端口");
                return;
            }
            ui.post(() -> webView.loadUrl(webOrigin() + "/"));
            setStatus("✅ 配置已保存并生效 · 127.0.0.1:" + port);
        }, "sms-config").start();
    }

    private String readAuthSalt() {
        RootResult r = execRoot("cat " + AUTH_FILE + " 2>/dev/null");
        for (String line : r.out.split("\n")) {
            if (line.startsWith("AUTH_SALT=")) return line.substring("AUTH_SALT=".length()).trim();
        }
        return "";
    }

    private static String sha256Hex(String s) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b & 0xFF));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    private static String randomEntry() {
        String alphabet = "abcdefghijkmnopqrstuvwxyz23456789";
        SecureRandom rnd = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) sb.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
        return sb.toString();
    }

    /* ==================== 服务操作 ==================== */

    private void restartService() {
        new Thread(() -> {
            if (!rootOk) {
                RootResult r = execRoot("id -u");
                rootOk = (r.code == 0 && "0".equals(r.out.trim()));
                if (!rootOk) {
                    setStatus("⚠️ 未获得 root，无法启动守护进程");
                    ui.post(this::showNoRootPage);
                    return;
                }
            }
            setStatus("⏳ 启动/重启服务…");
            if (deployAndStart()) {
                ui.post(() -> webView.loadUrl(webOrigin() + "/"));
                setStatus("✅ 服务运行中 · 127.0.0.1:" + port);
            }
        }, "sms-start").start();
    }

    private void stopService() {
        if (!rootOk) { toast("守护进程未运行"); return; }
        setStatus("⏳ 停止服务…");
        runAsync("sh " + STOP_SH, "⏹ 服务已停止", null);
    }

    private void showLog() {
        runAsync("tail -n 60 " + LOG_FILE + " 2>/dev/null || echo '(暂无日志)'", null, () -> {
            final String log = lastResult;
            ui.post(() -> {
                ScrollView sv = new ScrollView(this);
                TextView tv = new TextView(this);
                tv.setText(log);
                tv.setTextSize(11);
                tv.setTextColor(0xFF111827);
                tv.setPadding(dp(12), dp(12), dp(12), dp(12));
                sv.addView(tv);
                new AlertDialog.Builder(this)
                        .setTitle("守护进程日志")
                        .setView(sv)
                        .setPositiveButton("关闭", null)
                        .show();
            });
        });
    }

    private volatile String lastResult = "";

    private void runAsync(final String cmd, final String okMsg, final Runnable done) {
        new Thread(() -> {
            RootResult r = execRoot(cmd);
            lastResult = r.out;
            if (okMsg != null) setStatus(r.code == 0 ? okMsg : "❌ 执行失败: " + firstLine(r.out));
            if (done != null) done.run();
        }, "sms-cmd").start();
    }

    /* ==================== root 执行 ==================== */

    private static class RootResult {
        final int code;
        final String out;
        RootResult(int code, String out) { this.code = code; this.out = out; }
    }

    private static RootResult execRoot(String command) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", command);
            pb.redirectErrorStream(true);
            p = pb.start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
            br.close();
            int code = p.waitFor();
            return new RootResult(code, sb.toString());
        } catch (Exception e) {
            return new RootResult(-1, e.getMessage() == null ? "执行异常" : e.getMessage());
        } finally {
            if (p != null) p.destroy();
        }
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        return i < 0 ? s.trim() : s.substring(0, i).trim();
    }

    private boolean waitForPort(int timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress("127.0.0.1", port), 250);
                return true;
            } catch (IOException ignored) {
                try { Thread.sleep(150); } catch (InterruptedException e) { break; }
            } finally {
                try { s.close(); } catch (IOException ignored) {}
            }
        }
        return false;
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }
}
