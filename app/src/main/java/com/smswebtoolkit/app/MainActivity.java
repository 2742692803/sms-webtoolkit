package com.smswebtoolkit.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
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
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 短信网页工具箱 · Android 安装版
 *
 * 以 root 权限把内置的服务端（shell HTTP 守护进程 + SmsSender.dex）
 * 部署到 /data/adb/sms-webtoolkit，启动常驻守护进程，
 * 再通过内置 WebView 访问 http://127.0.0.1:8080/。
 */
public class MainActivity extends Activity {

    private static final String DATA_DIR = "/data/adb/sms-webtoolkit";
    private static final String START_SH = DATA_DIR + "/bin/start.sh";
    private static final String STOP_SH = DATA_DIR + "/bin/stop.sh";
    private static final String LOG_FILE = DATA_DIR + "/server.log";
    private static final String AUTOSTART_SH = "/data/adb/service.d/sms-webtoolkit.sh";
    private static final String WEB_URL = "http://127.0.0.1:8080/";
    private static final int PORT = 8080;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private WebView webView;
    private TextView statusView;
    private CheckBox autoStartBox;
    private boolean rootOk = false;
    private boolean autoStartReady = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        startInit();
    }

    /* ==================== 界面 ==================== */

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFFF5F6FA);

        // 顶部控制条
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

        row2.addView(makeBtn("重启服务", new View.OnClickListener() {
            @Override public void onClick(View v) { restartService(); }
        }));
        row2.addView(makeBtn("停止服务", new View.OnClickListener() {
            @Override public void onClick(View v) { stopService(); }
        }));
        row2.addView(makeBtn("日志", new View.OnClickListener() {
            @Override public void onClick(View v) { showLog(); }
        }));

        autoStartBox = new CheckBox(this);
        autoStartBox.setText("开机自启");
        autoStartBox.setTextSize(12);
        autoStartBox.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (autoStartReady) setAutoStart(isChecked);
        });
        LinearLayout.LayoutParams cbParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cbParams.leftMargin = dp(8);
        row2.addView(autoStartBox, cbParams);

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
                return !url.startsWith("http://127.0.0.1:") && !url.startsWith("http://localhost:");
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

    /* ==================== 初始化 ==================== */

    private void startInit() {
        new Thread(() -> {
            RootResult r = execRoot("id -u");
            if (r.code != 0 || !r.out.trim().equals("0")) {
                rootOk = false;
                setStatus("❌ 未获得 root 权限");
                ui.post(this::showNoRootDialog);
                return;
            }
            rootOk = true;
            setStatus("✅ root 已授权，正在部署服务…");

            try {
                unzipPayload();
            } catch (IOException e) {
                setStatus("❌ 解压内置服务失败: " + e.getMessage());
                return;
            }

            String payload = new File(getFilesDir(), "payload").getAbsolutePath();
            // 部署到 root 目录并启动守护进程（setsid 后台常驻，脱离 App 生命周期）
            String deploy =
                    "mkdir -p " + DATA_DIR + " && " +
                    "cp -r " + shellQuote(payload) + "/. " + DATA_DIR + "/ && " +
                    "chmod 755 " + DATA_DIR + "/bin/*.sh && " +
                    "sh " + STOP_SH + " >/dev/null 2>&1; " +
                    "sh " + START_SH;
            RootResult dep = execRoot(deploy);
            if (dep.code != 0 && !dep.out.contains("已启动")) {
                setStatus("❌ 部署失败: " + firstLine(dep.out));
                return;
            }

            setStatus("⏳ 等待服务启动…");
            if (!waitForPort(8000)) {
                setStatus("❌ 服务未监听 " + PORT + " 端口，请查看日志");
                return;
            }

            RootResult ac = execRoot("test -f " + AUTOSTART_SH + " && echo 1 || echo 0");
            final boolean enabled = "1".equals(ac.out.trim());
            ui.post(() -> {
                autoStartBox.setChecked(enabled);
                autoStartReady = true;
                webView.loadUrl(WEB_URL);
            });
            setStatus("✅ 服务运行中 · 127.0.0.1:" + PORT);
        }, "sms-init").start();
    }

    private void showNoRootDialog() {
        new AlertDialog.Builder(this)
                .setTitle("需要 root 权限")
                .setMessage("本应用需要 root 权限才能读取/发送短信并常驻运行守护进程。\n\n" +
                        "请确保设备已 root（Magisk / KernelSU / APatch），并在弹出的授权提示中允许 root。")
                .setPositiveButton("重试", (d, w) -> startInit())
                .setNegativeButton("退出", (d, w) -> finish())
                .setCancelable(false)
                .show();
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

    /* ==================== 操作 ==================== */

    private void restartService() {
        if (!rootOk) { toast("尚未获得 root 权限"); return; }
        setStatus("⏳ 重启服务…");
        runAsync("sh " + START_SH, "✅ 服务已重启 · 127.0.0.1:" + PORT, () ->
                ui.post(() -> webView.reload()));
    }

    private void stopService() {
        if (!rootOk) { toast("尚未获得 root 权限"); return; }
        setStatus("⏳ 停止服务…");
        runAsync("sh " + STOP_SH, "⏹ 服务已停止", null);
    }

    private void setAutoStart(final boolean enable) {
        if (!rootOk) return;
        String cmd = enable
                ? "mkdir -p /data/adb/service.d && printf '#!/system/bin/sh\\nsh " + START_SH +
                  "\\n' > " + AUTOSTART_SH + " && chmod 755 " + AUTOSTART_SH
                : "rm -f " + AUTOSTART_SH;
        runAsync(cmd, enable ? "✅ 已开启开机自启" : "✅ 已关闭开机自启", null);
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
            lastResult = r.out + (TextUtils.isEmpty(r.err) ? "" : "\n" + r.err);
            if (okMsg != null) setStatus(r.code == 0 ? okMsg : "❌ 执行失败: " + firstLine(r.out));
            if (done != null) done.run();
        }, "sms-cmd").start();
    }

    /* ==================== root 执行 ==================== */

    private static class RootResult {
        final int code;
        final String out;
        final String err;
        RootResult(int code, String out, String err) {
            this.code = code; this.out = out; this.err = err;
        }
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
            return new RootResult(code, sb.toString(), "");
        } catch (Exception e) {
            return new RootResult(-1, "", e.getMessage() == null ? "执行异常" : e.getMessage());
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

    private static boolean waitForPort(int timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress("127.0.0.1", PORT), 250);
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
