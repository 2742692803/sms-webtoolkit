package com.smswebtoolkit.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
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
 * 短信网页工具箱 · Android 安装版（纯原生控制端）
 *
 * 只负责：申请 root、部署/启动常驻守护进程、启停服务、修改配置、查看日志。
 * 网页界面通过系统浏览器访问 http://127.0.0.1:<端口>/，App 内不嵌入 WebView。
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
    private static final int REQ_SMS_PERMISSION = 1001;
    private static final int REQ_BATTERY_OPTIMIZATION = 1002;
    private static final int REQ_NOTIF_PERMISSION = 1003;
    private static final int REQ_OVERLAY_PERMISSION = 1004;
    private static final int REQ_PICK_ICON = 1005;
    private static final int REQ_SEND_SMS_PERMISSION = 1006;
    private static final int REQ_RECV_SMS_PERMISSION = 1007;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView statusView;
    private TextView infoView;
    private SharedPreferences prefs;
    private boolean rootOk = false;
    private String preferMode = "auto";
    private AppHttpServer appServer = null;
    private AlertDialog permDialog = null;
    private View floatingView = null;
    private ImageView iconPreviewView = null;
    private AlertDialog appearanceDialog = null;
    private AlertDialog tokenDialog = null;
    private int bgColor, cardColor, textColor, mutedColor, okColor, warnColor, codeColor;
    private int btnBgColor, btnTextColor;
    private Boolean lastDark = null;

    private int port = 8080;
    private boolean bindAll = true;
    /** 进入应用（首次进入或从后台回到前台）时触发一次自动启动检查 */
    private boolean needAutoStartOnEnter = true;
    /** 防止自动启动线程与其它自动启动逻辑并发重复启动 */
    private final java.util.concurrent.atomic.AtomicBoolean autoStarting =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /** 用户手动停止后，本次进程内不再自动启动服务（点「启动」后恢复自动启动资格） */
    private boolean manualStopped = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("settings", Context.MODE_PRIVATE);
        initThemeColors();
        port = loadPort();
        bindAll = prefs.getBoolean("bind_all", true);
        preferMode = prefs.getString("run_mode", "auto");
        buildUi();
        // 进程被杀重建后 rootOk 复位；提前探测 su，使状态显示、dataDir() 与真实模式一致
        detectRootAsync();
        requestStartupPermissions();
    }

    /** 后台探测 su 授权状态（强制免 root 模式不调用 su），完成后刷新状态 */
    private void detectRootAsync() {
        if ("app".equals(preferMode)) {
            rootOk = false;
            return;
        }
        new Thread(() -> {
            RootResult r = execSuWithTimeout("id -u", 2500);
            rootOk = (r.code == 0 && "0".equals(r.out.trim()));
            ui.post(() -> {
                if (statusView != null) refreshStatus();
            });
        }, "sms-root-detect").start();
    }

    /** 首次启动自动申请 READ_SMS 与电池优化白名单（是否启动服务只由「进入应用自动启动服务」开关控制） */
    private void requestStartupPermissions() {
        if (prefs.getBoolean("init_permissions_done", false)) {
            return;
        }
        prefs.edit().putBoolean("init_permissions_done", true).apply();
        java.util.List<String> req = new java.util.ArrayList<>();
        if (android.os.Build.VERSION.SDK_INT >= 23 &&
                checkSelfPermission(android.Manifest.permission.READ_SMS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            req.add(android.Manifest.permission.READ_SMS);
        }
        if (android.os.Build.VERSION.SDK_INT >= 23 &&
                checkSelfPermission(android.Manifest.permission.SEND_SMS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            req.add(android.Manifest.permission.SEND_SMS);
        }
        if (android.os.Build.VERSION.SDK_INT >= 23 &&
                checkSelfPermission(android.Manifest.permission.RECEIVE_SMS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            req.add(android.Manifest.permission.RECEIVE_SMS);
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            req.add(android.Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!req.isEmpty()) {
            requestPermissions(req.toArray(new String[0]), REQ_SMS_PERMISSION);
        } else {
            requestBatteryOptimization();
        }
    }

    private void requestBatteryOptimization() {
        if (android.os.Build.VERSION.SDK_INT < 23) return;
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) return;
        try {
            startActivityForResult(new Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:" + getPackageName())), REQ_BATTERY_OPTIMIZATION);
        } catch (Exception ignored) {}
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_SMS_PERMISSION || requestCode == REQ_NOTIF_PERMISSION
                || requestCode == REQ_SEND_SMS_PERMISSION || requestCode == REQ_RECV_SMS_PERMISSION) {
            refreshStatus();
            if (permDialog != null && permDialog.isShowing()) {
                renderPermissionsDialog();
            } else if (requestCode == REQ_SMS_PERMISSION) {
                requestBatteryOptimization();
            }
            // SEND_SMS 授权后无需额外流程，仅刷新
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_BATTERY_OPTIMIZATION) {
            refreshStatus();
            if (permDialog != null && permDialog.isShowing()) {
                renderPermissionsDialog();
            }
        } else if (requestCode == REQ_OVERLAY_PERMISSION) {
            refreshStatus();
            if (permDialog != null && permDialog.isShowing()) renderPermissionsDialog();
            if (noRootServerRunning() && canDrawOverlays()) showFloatingBall();
        } else if (requestCode == REQ_PICK_ICON && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Bitmap bmp = loadIconFromUri(data.getData());
            if (bmp == null) { toast("无法读取图片"); return; }
            try {
                FileOutputStream out = new FileOutputStream(new File(getFilesDir(), "custom_icon.png"));
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
                out.close();
                updateIconPreview();
                toast("图标已选好，点「保存并添加到桌面」生效");
            } catch (Exception e) { toast("保存图标失败"); }
        }
    }

    private void initThemeColors() {
        boolean dark = (getResources().getConfiguration().uiMode &
                android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        lastDark = dark;
        if (dark) {
            bgColor = 0xFF111318;
            textColor = 0xFFFFFFFF; mutedColor = 0xFFE5E7EB;
            okColor = 0xFF4ADE80; warnColor = 0xFFFBBF24; codeColor = 0xFF93C5FD;
            btnBgColor = 0xFF262B36; btnTextColor = 0xFFFFFFFF;
        } else {
            bgColor = 0xFFF5F6FA;
            textColor = 0xFF24292F; mutedColor = 0xFF6B7280;
            okColor = 0xFF15803D; warnColor = 0xFFB45309; codeColor = 0xFF3730A3;
            btnBgColor = 0xFFE5E7EB; btnTextColor = 0xFF24292F;
        }
        // 与 Messages 集成版一致：卡片与页面同色，避免深色下出现突兀矩形色块
        cardColor = bgColor;
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean dark = (getResources().getConfiguration().uiMode &
                android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        if (lastDark != null && lastDark != dark) {
            initThemeColors();
            buildUi();
        }
        if (statusView != null) refreshStatus();
        applyRecentsVisibility();
        maybeAutoStartServiceOnEnter();
    }

    @Override
    protected void onStop() {
        super.onStop();
        // 从后台重新回到前台（再次进入应用）时重新触发自动启动检查
        needAutoStartOnEnter = true;
    }

    /** 配置项「进入应用自动启动服务」（默认关闭）：进入应用时若服务未运行则自动启动 */
    private void maybeAutoStartServiceOnEnter() {
        if (manualStopped) return;   // 手动停止过：不再自动拉起，直到用户点「启动」
        if (!needAutoStartOnEnter) return;
        needAutoStartOnEnter = false;
        if (!prefs.getBoolean("auto_start_on_enter", false)) return;
        if (!autoStarting.compareAndSet(false, true)) return;
        new Thread(() -> {
            try {
                if ("app".equals(preferMode)) {
                    rootOk = false;
                } else {
                    RootResult r = execSuWithTimeout("id -u", 2500);
                    rootOk = (r.code == 0 && "0".equals(r.out.trim()));
                }
                if (isPortOpen() || checkPort(300)) { refreshStatus(); return; }
                setStatus("⏳ 自动启动服务…");
                if (deployAndStart()) refreshStatus();
            } finally {
                autoStarting.set(false);
            }
        }, "sms-auto-enter").start();
    }

    /** 配置：从应用划出到桌面后，是否在后台（最近任务）中显示本应用 */
    private void applyRecentsVisibility() {
        try {
            boolean hide = prefs.getBoolean("hide_from_recents", false);
            android.app.ActivityManager am =
                    (android.app.ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return;
            java.util.List<android.app.ActivityManager.AppTask> tasks = am.getAppTasks();
            if (tasks == null) return;
            for (android.app.ActivityManager.AppTask t : tasks) {
                t.setExcludeFromRecents(hide);
            }
        } catch (Exception ignored) {}
    }

    /* ==================== 界面 ==================== */

    private void buildUi() {
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(bgColor));
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(bgColor);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setBackgroundColor(bgColor);
        content.setPadding(dp(16), dp(18), dp(16), dp(24));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(cardColor);
        card.setPadding(dp(16), dp(16), dp(16), dp(16));

        TextView title = new TextView(this);
        title.setText("📱 信息");
        title.setTextSize(18);
        title.setTextColor(textColor);
        card.addView(title);

        statusView = new TextView(this);
        statusView.setText("正在检查 root…");
        statusView.setTextSize(13);
        statusView.setTextColor(mutedColor);
        statusView.setPadding(0, dp(10), 0, 0);
        card.addView(statusView);

        infoView = new TextView(this);
        infoView.setTextSize(12);
        infoView.setTextColor(mutedColor);
        infoView.setPadding(0, dp(8), 0, 0);
        infoView.setLineSpacing(dp(3), 1f);
        card.addView(infoView);

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(Gravity.CENTER_VERTICAL);
        row1.setPadding(0, dp(16), 0, 0);
        row1.addView(makeBtn("⚙ 配置", v -> showConfigDialog()), btnParam());
        row1.addView(makeBtn("启动", v -> startService()), btnParam());
        row1.addView(makeBtn("停止", v -> stopService()), btnParam());
        card.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setGravity(Gravity.CENTER_VERTICAL);
        row2.setPadding(0, dp(8), 0, 0);
        row2.addView(makeBtn("🌐 浏览器打开", v -> openInBrowser()), btnParam());
        row2.addView(makeBtn("日志", v -> showLog()), btnParam());
        card.addView(row2);

        LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);
        row3.setGravity(Gravity.CENTER_VERTICAL);
        row3.setPadding(0, dp(8), 0, 0);
        row3.addView(makeBtn("🔄 运行模式（root / 免 root）", v -> showModeDialog()), btnParam());
        row3.addView(makeBtn("🛡 权限", v -> showPermissionsDialog()), btnParam());
        card.addView(row3);

        LinearLayout row4 = new LinearLayout(this);
        row4.setOrientation(LinearLayout.HORIZONTAL);
        row4.setGravity(Gravity.CENTER_VERTICAL);
        row4.setPadding(0, dp(8), 0, 0);
        Button btnAppearance = makeBtn("🎨 名称与图标（桌面快捷方式）", v -> showAppearanceDialog());
        row4.addView(btnAppearance, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(row4);

        LinearLayout row5 = new LinearLayout(this);
        row5.setOrientation(LinearLayout.HORIZONTAL);
        row5.setGravity(Gravity.CENTER_VERTICAL);
        row5.setPadding(0, dp(8), 0, 0);
        Button btnToken = makeBtn("🔑 API Token 管理", v -> showTokenDialog());
        row5.addView(btnToken, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(row5);

        LinearLayout row6 = new LinearLayout(this);
        row6.setOrientation(LinearLayout.HORIZONTAL);
        row6.setGravity(Gravity.CENTER_VERTICAL);
        row6.setPadding(0, dp(8), 0, 0);
        Button btnEmailFwd = makeBtn("📧 邮箱转发（新短信自动发邮箱）", v -> showEmailForwardDialog());
        row6.addView(btnEmailFwd, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(row6);

        content.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView hint = new TextView(this);
        hint.setTextSize(12);
        hint.setTextColor(mutedColor);
        hint.setPadding(dp(2), dp(16), dp(2), 0);
        hint.setLineSpacing(dp(3), 1f);
        hint.setText("使用说明：\n" +
                "1. 本应用仅用于启动/停止守护进程与修改配置，网页需在系统浏览器中打开。\n" +
                "2. 首次启动需要 root 授权（Magisk / KernelSU / APatch），用于部署服务与读写短信。\n" +
                "3. 服务独立于本应用常驻运行，退出本应用后仍可继续用浏览器访问。\n" +
                "4. 无 root 时也可进入并预置配置，获得授权后点「启动」生效。\n" +
                "5. 免 root 模式会显示前台服务通知 + 透明悬浮窗（需在「🛡 权限」授权悬浮窗，可在「⚙ 配置」关闭），避免被系统冻结导致网页卡顿。");
        content.addView(hint, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(scroll);
    }

    private Button makeBtn(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setPadding(dp(10), dp(6), dp(10), dp(6));
        applyButtonStyle(b);
        b.setOnClickListener(listener);
        return b;
    }

    private LinearLayout.LayoutParams btnParam() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        p.rightMargin = dp(6);
        return p;
    }

    /** 弹窗同步深色主题（framework 无 DayNight 主题，需手动着色） */
    private void styleCheckBox(CheckBox box) {
        boolean dark = (getResources().getConfiguration().uiMode &
                android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        box.setTextColor(textColor);
        box.setButtonTintList(android.content.res.ColorStateList.valueOf(
                dark ? 0xFFFFFFFF : 0xFF6B7280));
    }

    private void applyButtonStyle(Button b) {
        android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
        gd.setColor(btnBgColor);
        gd.setCornerRadius(dp(8));
        boolean dark = (getResources().getConfiguration().uiMode &
                android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        if (dark) gd.setStroke(dp(1), 0xFFFFFFFF);
        b.setBackground(gd);
        b.setTextColor(btnTextColor);
    }

    private void styleDialog(AlertDialog dialog) {
        if (dialog.getWindow() == null) return;
        dialog.getWindow().setBackgroundDrawable(
                new android.graphics.drawable.ColorDrawable(cardColor));
        dialog.setOnShowListener(d -> {
            int[] ids = { android.R.id.button1, android.R.id.button2, android.R.id.button3 };
            View decor = dialog.getWindow().getDecorView();
            if (decor instanceof ViewGroup) colorTextInDialog((ViewGroup) decor, ids);
            for (int id : ids) {
                Button b = dialog.getButton(id);
                if (b != null) applyButtonStyle(b);
            }
        });
    }

    private void colorTextInDialog(ViewGroup group, int[] skipIds) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View v = group.getChildAt(i);
            boolean skip = false;
            for (int id : skipIds) if (v.getId() == id) { skip = true; break; }
            if (v instanceof TextView && !skip) {
                // 包含 CheckBox / EditText 等 TextView 子类，统一使用主题文字色
                ((TextView) v).setTextColor(textColor);
            } else if (v instanceof ViewGroup) {
                colorTextInDialog((ViewGroup) v, skipIds);
            }
        }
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

    /** 浏览器打开使用的完整地址：配置了安全入口时带上 /<entry>/ */
    private String webUrl() {
        String entry = prefs.getString("entry", "").trim().replaceAll("^/+|/+$", "");
        return webOrigin() + "/" + (entry.isEmpty() ? "" : entry + "/");
    }

    private int loadPort() {
        try {
            int p = Integer.parseInt(prefs.getString("port", "8080"));
            return (p >= 1 && p <= 65535) ? p : 8080;
        } catch (Exception e) {
            return 8080;
        }
    }

    /** 刷新状态文字与服务地址（端口探测必须在后台线程，避免 NetworkOnMainThreadException） */
    private void refreshStatus() {
        new Thread(() -> {
            final boolean running = checkOurServiceOn(port, 300);
            final boolean busy = !running && checkPort(200);
            final String mode = runCmd("cat " + dataDir() + "/query_mode 2>/dev/null").out.trim();
            ui.post(() -> {
                statusView.setText(running
                        ? "✅ 服务运行中"
                        : busy ? "⚠️ 端口 " + port + " 被其它程序占用"
                        : "⚠️ 服务未启动 · 点「启动」");
                statusView.setTextColor(running ? okColor : warnColor);
                infoView.setText("访问地址：" + (running ? webUrl() : "（服务未运行）") +
                        "\n监听范围：" + (bindAll ? "所有网卡 0.0.0.0:" + port : "仅本机 127.0.0.1:" + port) +
                        "\n安全入口：" + (TextUtils.isEmpty(prefs.getString("entry", ""))
                                ? "关闭" : "/" + prefs.getString("entry", "") + "（仅未登录时需要）") +
                        "\n运行模式：" + ("app".equals(preferMode) ? "强制免 root（App UID）"
                                : "root".equals(preferMode) ? "强制 root" :
                                "自动（当前：" + (useRoot() ? "root" : "免 root") + "）") +
                        "\n短信查询模式：" + (mode.isEmpty() ? "未查询"
                                : "app".equals(mode) ? "普通应用权限" : mode));
            });
        }, "sms-status").start();
    }

    private void openInBrowser() {
        new Thread(() -> {
            if (!isPortOpen()) {
                toast("服务未运行，请先点「启动」");
                return;
            }
            ui.post(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(webUrl()));
                    startActivity(i);
                } catch (Exception e) {
                    toast("未找到可用浏览器");
                }
            });
        }, "sms-open").start();
    }

    /* ==================== 权限检查与授权 ==================== */

    private boolean hasRecvSmsPermission() {
        if (android.os.Build.VERSION.SDK_INT < 23) return true;
        return checkSelfPermission(android.Manifest.permission.RECEIVE_SMS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasSendSmsPermission() {
        if (android.os.Build.VERSION.SDK_INT < 23) return true;
        return checkSelfPermission(android.Manifest.permission.SEND_SMS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasSmsPermission() {
        if (android.os.Build.VERSION.SDK_INT < 23) return true;
        return checkSelfPermission(android.Manifest.permission.READ_SMS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private boolean ignoresBatteryOptimization() {
        if (android.os.Build.VERSION.SDK_INT < 23) return true;
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void checkRootAsync(final Runnable done) {
        new Thread(() -> {
            rootOk = "0".equals(execRoot("id -u").out.trim());
            ui.post(done);
        }, "sms-root-check").start();
    }

    private void showPermissionsDialog() {
        checkRootAsync(this::renderPermissionsDialog);
    }

    private void renderPermissionsDialog() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), dp(8));

        TextView hint = new TextView(this);
        hint.setText("点条目可申请或跳转系统设置授权；root 与免 root 模式所需权限不同。");
        hint.setTextColor(mutedColor);
        hint.setTextSize(12);
        hint.setPadding(0, dp(2), 0, dp(10));
        box.addView(hint);

        box.addView(permRow("读取短信（READ_SMS）",
                "免 root 模式查询短信必需；root 模式不需要",
                hasSmsPermission(), v -> {
                    if (android.os.Build.VERSION.SDK_INT >= 23 &&
                            checkSelfPermission(android.Manifest.permission.READ_SMS)
                                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        requestPermissions(new String[]{ android.Manifest.permission.READ_SMS }, REQ_SMS_PERMISSION);
                    }
                }));

        box.addView(permRow("忽略电池优化（后台常驻）",
                "避免系统冻结守护进程，保证网页与 API 随时可用",
                ignoresBatteryOptimization(), v -> requestBatteryOptimization()));

        final boolean notifGranted = android.os.Build.VERSION.SDK_INT < 33
                || checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED;
        box.addView(permRow("通知权限（POST_NOTIFICATIONS）",
                "免 root 模式以前台服务常驻避免被系统冻结，需要展示常驻通知",
                notifGranted, v -> {
                    if (android.os.Build.VERSION.SDK_INT >= 33 &&
                            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        requestPermissions(new String[]{ android.Manifest.permission.POST_NOTIFICATIONS }, REQ_NOTIF_PERMISSION);
                    }
                }));

        box.addView(permRow("接收短信（RECEIVE_SMS）",
                "邮箱转发功能监听新短信广播必需（关闭转发可不授）",
                hasRecvSmsPermission(), v -> {
                    if (android.os.Build.VERSION.SDK_INT >= 23 &&
                            checkSelfPermission(android.Manifest.permission.RECEIVE_SMS)
                                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        requestPermissions(new String[]{ android.Manifest.permission.RECEIVE_SMS },
                                REQ_RECV_SMS_PERMISSION);
                    }
                }));

        box.addView(permRow("发送短信（SEND_SMS）",
                "免 root 模式直接用系统 SmsManager 发送短信（root 模式不需要）",
                hasSendSmsPermission(), v -> {
                    if (android.os.Build.VERSION.SDK_INT >= 23 &&
                            checkSelfPermission(android.Manifest.permission.SEND_SMS)
                                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        requestPermissions(new String[]{ android.Manifest.permission.SEND_SMS },
                                REQ_SEND_SMS_PERMISSION);
                    }
                }));

        box.addView(permRow("悬浮窗（后台常驻）",
                "免 root 模式下显示透明悬浮窗保持进程不被系统冻结（可在「⚙ 配置」开关）",
                canDrawOverlays(), v -> {
                    if (!canDrawOverlays()) {
                        try {
                            startActivityForResult(new Intent(
                                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:" + getPackageName())), REQ_OVERLAY_PERMISSION);
                        } catch (Exception e) { toast("无法打开悬浮窗设置"); }
                    }
                }));

        box.addView(permRow("Root 授权（su）",
                "root 模式部署守护进程与静默发送短信必需；免 root 模式不需要",
                rootOk, v -> checkRootAsync(this::renderPermissionsDialog)));

        // 一键申请全部
        Button btnAll = makeBtn("一键申请全部", v -> {
            java.util.List<String> req = new java.util.ArrayList<>();
            if (!hasSmsPermission() && android.os.Build.VERSION.SDK_INT >= 23) {
                req.add(android.Manifest.permission.READ_SMS);
            }
            if (!hasSendSmsPermission() && android.os.Build.VERSION.SDK_INT >= 23) {
                req.add(android.Manifest.permission.SEND_SMS);
            }
            if (!hasRecvSmsPermission() && android.os.Build.VERSION.SDK_INT >= 23) {
                req.add(android.Manifest.permission.RECEIVE_SMS);
            }
            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                req.add(android.Manifest.permission.POST_NOTIFICATIONS);
            }
            if (!req.isEmpty()) {
                requestPermissions(req.toArray(new String[0]), REQ_SMS_PERMISSION);
            } else {
                if (!rootOk) execRoot("id -u");
                requestBatteryOptimization();
            }
        });
        btnAll.setPadding(dp(10), dp(8), dp(10), dp(8));
        box.addView(btnAll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        sv.addView(box);
        if (permDialog != null && permDialog.isShowing()) {
            permDialog.setOnDismissListener(null);
            permDialog.dismiss();
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("🛡 权限管理")
                .setView(sv)
                .setPositiveButton("完成", null)
                .create();
        styleDialog(dialog);
        permDialog = dialog;
        dialog.setOnDismissListener(d -> { if (permDialog == d) permDialog = null; });
        dialog.show();
    }

    private LinearLayout permRow(String title, String desc, boolean granted, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(10), dp(10), dp(10));

        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(14);
        t.setTextColor(textColor);
        TextView d = new TextView(this);
        d.setText(desc);
        d.setTextSize(11);
        d.setTextColor(mutedColor);
        text.addView(t);
        text.addView(d);
        row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView state = new TextView(this);
        state.setText(granted ? "✅ 已授权" : "❌ 未授权 · 点击申请");
        state.setTextSize(12);
        state.setTextColor(granted ? okColor : warnColor);
        state.setPadding(dp(8), 0, 0, 0);
        row.addView(state);
        row.setOnClickListener(onClick);
        return row;
    }

    /** 运行模式切换弹窗 */
    private void showModeDialog() {
        String[] labels = {"自动（有 root 用 root，否则免 root）", "强制 root（需授权）", "强制免 root（App UID，普通权限）"};
        String[] values = {"auto", "root", "app"};
        int checked = Math.max(0, java.util.Arrays.asList(values).indexOf(preferMode));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("🔄 运行模式")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    String next = values[which];
                    d.dismiss();
                    if ("root".equals(next) && !rootOk && !execRoot("id -u").out.trim().equals("0")) {
                        toast("未获得 root 授权，无法使用强制 root 模式");
                        return;
                    }
                    new Thread(() -> {
                        stopCurrentServiceSilently();
                        preferMode = next;
                        prefs.edit().putString("run_mode", next).apply();
                        setStatus("⏳ 切换运行模式…");
                        if (deployAndStart()) refreshStatus();
                    }, "sms-mode").start();
                })
                .setNegativeButton("取消", null)
                .create();
        styleDialog(dialog);
        dialog.show();
    }

    /** 免 root 启动内置 HTTP 服务，并同步启动前台服务防止进程被系统冻结 */
    private boolean startAppServer(File dir) {
        appServer = new AppHttpServer(this, port, dir, bindAll);
        boolean ok = appServer.start();
        if (ok) {
            WebToolkitService.start(this);
            ui.post(this::showFloatingBall);
        } else {
            appServer = null;
            WebToolkitService.stop(this);
        }
        return ok;
    }

    /* ==================== API Token 管理（App 内） ==================== */

    private String tokenFilePath() {
        return dataDir() + "/.api_tokens";
    }

    private java.util.List<String> readApiTokens() {
        java.util.List<String> list = new java.util.ArrayList<>();
        String out = runCmd("cat " + shellQuote(tokenFilePath()) + " 2>/dev/null").out;
        for (String line : out.split("\n")) {
            String t = line.trim();
            if (t.matches("[A-Za-z0-9_-]{16,128}") && !list.contains(t)) list.add(t);
        }
        return list;
    }

    private void writeApiTokens(java.util.List<String> tokens) {
        StringBuilder sb = new StringBuilder();
        for (String t : tokens) sb.append(t).append('\n');
        runCmd("mkdir -p " + shellQuote(dataDir()) + " && printf '%s' " + shellQuote(sb.toString()) +
                " > " + shellQuote(tokenFilePath()) + " && chmod 600 " + shellQuote(tokenFilePath()));
    }

    private void showTokenDialog() {
        new Thread(() -> {
            final java.util.List<String> tokens = readApiTokens();
            final String ip = getLanIp();
            ui.post(() -> renderTokenDialog(tokens, ip));
        }, "sms-token").start();
    }

    private void renderTokenDialog(final java.util.List<String> tokens, String ip) {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), dp(8));

        TextView status = new TextView(this);
        status.setTextSize(13);
        status.setTextColor(textColor);
        status.setText(tokens.isEmpty()
                ? "暂无 API Token。点「随机生成」后，外部程序带 Token 调用 /api/* 即可（无需安全入口）。"
                : "共 " + tokens.size() + " 个有效 Token（调用 /api/* 时带任一 Token，无需安全入口）：");
        status.setPadding(0, dp(2), 0, dp(8));
        box.addView(status);

        String host = (ip == null || ip.isEmpty()) ? "127.0.0.1" : ip;
        for (final String tok : tokens) {
            final String cmd = "curl -H \"Authorization: Bearer " + tok + "\" \"http://" +
                    host + ":" + port + "/api/sms?limit=1\"";

            TextView tv = new TextView(this);
            tv.setText(tok);
            tv.setTextSize(12);
            tv.setTextColor(textColor);
            tv.setTypeface(android.graphics.Typeface.MONOSPACE);
            box.addView(tv);

            TextView cmdView = new TextView(this);
            cmdView.setText(cmd);
            cmdView.setTextSize(11);
            cmdView.setTextColor(codeColor);
            box.addView(cmdView);

            LinearLayout btns = new LinearLayout(this);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            btns.setPadding(0, dp(4), 0, dp(10));
            btns.addView(makeBtn("复制命令", v -> copyToClipboard(cmd)), btnParam());
            btns.addView(makeBtn("删除", v -> deleteTokenAsync(tok)), btnParam());
            box.addView(btns);
        }

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(0, dp(8), 0, 0);
        actions.addView(makeBtn("随机生成", v -> generateTokenAsync()), btnParam());
        actions.addView(makeBtn("清空全部", v -> clearTokensAsync()), btnParam());
        box.addView(actions);

        sv.addView(box);
        if (tokenDialog != null && tokenDialog.isShowing()) {
            tokenDialog.setOnDismissListener(null);
            tokenDialog.dismiss();
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("🔑 API Token")
                .setView(sv)
                .setNegativeButton("关闭", null)
                .create();
        styleDialog(dialog);
        tokenDialog = dialog;
        dialog.setOnDismissListener(d -> { if (tokenDialog == d) tokenDialog = null; });
        dialog.show();
    }

    private void generateTokenAsync() {
        new Thread(() -> {
            java.util.List<String> next = readApiTokens();
            next.add(randomHex(24));
            writeApiTokens(next);
            toast("已生成新 Token");
            showTokenDialog();
        }, "sms-token-add").start();
    }

    private void deleteTokenAsync(final String tok) {
        new Thread(() -> {
            java.util.List<String> next = readApiTokens();
            next.remove(tok);
            writeApiTokens(next);
            toast("已删除 Token");
            showTokenDialog();
        }, "sms-token-del").start();
    }

    private void clearTokensAsync() {
        new Thread(() -> {
            writeApiTokens(new java.util.ArrayList<>());
            toast("已清空全部 Token");
            showTokenDialog();
        }, "sms-token-clear").start();
    }

    private void copyToClipboard(String text) {
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("token", text));
            toast("已复制");
        } catch (Exception e) {
            toast("复制失败");
        }
    }

    /* ==================== 自定义名称与图标（桌面快捷方式） ==================== */

    private void showAppearanceDialog() {
        ScrollView sv = new ScrollView(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(16), dp(8), dp(16), dp(8));

        TextView tip = new TextView(this);
        tip.setText("在桌面创建一个自定义名称和图标的应用快捷方式：名称可任意填写，图标可从相册选图片（Android 不支持直接修改系统设置里显示的应用名）。");
        tip.setTextSize(12);
        tip.setTextColor(mutedColor);
        tip.setPadding(0, dp(2), 0, dp(8));
        form.addView(tip);

        final CheckBox cShowIcon = new CheckBox(this);
        cShowIcon.setText("在桌面显示应用图标（默认不显示）");
        cShowIcon.setChecked(isLauncherIconVisible());
        styleCheckBox(cShowIcon);
        cShowIcon.setOnCheckedChangeListener((b, checked) -> setLauncherIconVisible(checked));
        form.addView(cShowIcon);

        form.addView(label("桌面显示名称"));
        final EditText eName = input(prefs.getString("custom_name", "信息"));
        eName.setHint("例如：短信");
        form.addView(eName);

        form.addView(label("图标"));
        LinearLayout iconRow = new LinearLayout(this);
        iconRow.setOrientation(LinearLayout.HORIZONTAL);
        iconRow.setGravity(Gravity.CENTER_VERTICAL);
        iconPreviewView = new ImageView(this);
        iconPreviewView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iconRow.addView(iconPreviewView, new LinearLayout.LayoutParams(dp(56), dp(56)));
        Button bPick = makeBtn("选择图片", v -> pickCustomIcon());
        LinearLayout.LayoutParams pickLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pickLp.leftMargin = dp(10);
        iconRow.addView(bPick, pickLp);
        Button bDefault = makeBtn("默认图标", v -> resetCustomIcon());
        iconRow.addView(bDefault, pickLp);
        form.addView(iconRow);
        updateIconPreview();

        Button bApply = makeBtn("保存并添加到桌面", v -> {
            applyCustomShortcut(eName.getText().toString());
        });
        LinearLayout.LayoutParams applyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        applyLp.topMargin = dp(14);
        form.addView(bApply, applyLp);

        sv.addView(form);
        if (appearanceDialog != null && appearanceDialog.isShowing()) appearanceDialog.dismiss();
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("🎨 名称与图标")
                .setView(sv)
                .setNegativeButton("关闭", null)
                .create();
        styleDialog(dialog);
        appearanceDialog = dialog;
        dialog.setOnDismissListener(d -> { if (appearanceDialog == d) appearanceDialog = null; });
        dialog.show();
    }

    /** 桌面图标别名是否已启用（默认不显示，通过设置→应用管理→信息→打开进入应用） */
    private boolean isLauncherIconVisible() {
        try {
            android.content.ComponentName cn =
                    new android.content.ComponentName(this, getPackageName() + ".LauncherIcon");
            return getPackageManager().getComponentEnabledSetting(cn)
                    == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        } catch (Exception e) {
            return false;
        }
    }

    private void setLauncherIconVisible(boolean show) {
        try {
            android.content.ComponentName cn =
                    new android.content.ComponentName(this, getPackageName() + ".LauncherIcon");
            getPackageManager().setComponentEnabledSetting(cn,
                    show ? android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                         : android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP);
            toast(show ? "已开启桌面图标（桌面刷新后可见）" : "已隐藏桌面图标");
        } catch (Exception e) {
            toast("设置失败：" + e.getMessage());
        }
    }

    private void updateIconPreview() {
        if (iconPreviewView == null) return;
        File f = new File(getFilesDir(), "custom_icon.png");
        if (f.exists()) {
            Bitmap bmp = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (bmp != null) { iconPreviewView.setImageBitmap(bmp); return; }
        }
        iconPreviewView.setImageResource(R.drawable.ic_launcher);
    }

    private void pickCustomIcon() {
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("image/*");
            i.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(Intent.createChooser(i, "选择图标图片"), REQ_PICK_ICON);
        } catch (Exception e) {
            toast("无法打开图片选择器");
        }
    }

    private Bitmap loadIconFromUri(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            Bitmap src = BitmapFactory.decodeStream(in);
            if (src == null) return null;
            int max = 256;
            int w = src.getWidth(), h = src.getHeight();
            if (w > max || h > max) {
                float sc = Math.min((float) max / w, (float) max / h);
                Bitmap scaled = Bitmap.createScaledBitmap(src,
                        Math.max(1, Math.round(w * sc)), Math.max(1, Math.round(h * sc)), true);
                if (scaled != src) src.recycle();
                return scaled;
            }
            return src;
        } catch (Exception e) {
            return null;
        }
    }

    private void resetCustomIcon() {
        new File(getFilesDir(), "custom_icon.png").delete();
        updateIconPreview();
        toast("已恢复默认图标，点「保存并添加到桌面」生效");
    }

    /** 用 ShortcutManager 创建/更新自定义名称与图标的桌面固定快捷方式 */
    private void applyCustomShortcut(String rawName) {
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty()) { toast("请输入桌面显示名称"); return; }
        prefs.edit().putString("custom_name", name).apply();
        if (Build.VERSION.SDK_INT < 25) { toast("系统版本过低，不支持桌面快捷方式"); return; }
        try {
            android.content.pm.ShortcutManager sm =
                    (android.content.pm.ShortcutManager) getSystemService(Context.SHORTCUT_SERVICE);
            if (sm == null) { toast("系统不支持快捷方式"); return; }
            String id = "custom_shortcut";
            Intent intent = new Intent(this, MainActivity.class);
            intent.setAction(Intent.ACTION_MAIN);
            android.content.pm.ShortcutInfo.Builder b =
                    new android.content.pm.ShortcutInfo.Builder(this, id).setIntent(intent);
            try {
                b.setShortLabel(name);
            } catch (Exception e) {
                b.setShortLabel(name.length() > 10 ? name.substring(0, 10) : name);
            }
            b.setLongLabel(name);
            File f = new File(getFilesDir(), "custom_icon.png");
            Bitmap bmp = f.exists() ? BitmapFactory.decodeFile(f.getAbsolutePath()) : null;
            if (bmp != null) {
                b.setIcon(android.graphics.drawable.Icon.createWithBitmap(bmp));
            } else {
                b.setIcon(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_launcher));
            }
            android.content.pm.ShortcutInfo si = b.build();
            boolean pinned = false;
            for (android.content.pm.ShortcutInfo s : sm.getPinnedShortcuts()) {
                if (id.equals(s.getId())) { pinned = true; break; }
            }
            if (pinned) {
                sm.updateShortcuts(java.util.Collections.singletonList(si));
                toast("桌面快捷方式已更新");
            } else if (sm.isRequestPinShortcutSupported()) {
                sm.requestPinShortcut(si, null);
                toast("请在系统弹窗中确认添加到桌面");
            } else {
                toast("当前桌面不支持固定快捷方式");
            }
            if (appearanceDialog != null && appearanceDialog.isShowing()) appearanceDialog.dismiss();
        } catch (Exception e) {
            toast("设置失败：" + e.getMessage());
        }
    }

    /* ==================== 后台保活悬浮窗（免 root 模式） ==================== */

    private boolean noRootServerRunning() {
        return !useRoot() && appServer != null;
    }

    private boolean canDrawOverlays() {
        if (Build.VERSION.SDK_INT < 23) return true;
        return android.provider.Settings.canDrawOverlays(this);
    }

    /** 显示可点击的小悬浮窗：有可见窗口时 ColorOS 判定为 floatWindow，不会冻结进程 */
    private void showFloatingBall() {
        if (floatingView != null) return;
        if (!prefs.getBoolean("keep_alive_overlay", true)) return;
        if (!canDrawOverlays()) {
            toast("建议在「🛡 权限」中授权悬浮窗，避免后台被系统冻结");
            return;
        }
        try {
            final android.view.WindowManager wm =
                    (android.view.WindowManager) getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return;
            // 1px 全透明、不可聚焦不可触摸的悬浮窗：仅保持窗口存在，不影响用户操作
            View v = new View(this);
            v.setBackgroundColor(android.graphics.Color.TRANSPARENT);
            android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(
                    Math.max(1, dp(1)), Math.max(1, dp(1)),
                    Build.VERSION.SDK_INT >= 26
                            ? android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                            : android.view.WindowManager.LayoutParams.TYPE_PHONE,
                    android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    android.graphics.PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            wm.addView(v, lp);
            floatingView = v;
        } catch (Exception ignored) {}
    }

    private void hideFloatingBall() {
        if (floatingView == null) return;
        try {
            android.view.WindowManager wm =
                    (android.view.WindowManager) getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) wm.removeView(floatingView);
        } catch (Exception ignored) {}
        floatingView = null;
    }

    private void stopCurrentServiceSilently() {
        if (appServer != null) { appServer.stop(); appServer = null; }
        if (!useRoot()) WebToolkitService.stop(this);
        ui.post(this::hideFloatingBall);
        // 清理当前 UID 下可能遗留的 nc 进程（私有 stop.sh 无法影响 root 进程）
        File payload = new File(getFilesDir(), "payload");
        if (payload.exists()) {
            execApp("sh " + shellQuote(payload.getAbsolutePath() + "/bin/stop.sh") + " >/dev/null 2>&1");
        }
        if (useRoot()) {
            runCmd("sh " + shellQuote(DATA_DIR + "/bin/stop.sh") + " >/dev/null 2>&1");
        }
    }

    /* ==================== 初始化 ==================== */

    /** 部署内置服务并启动守护进程，返回是否成功 */
    private boolean deployAndStart() {
        try {
            unzipPayload();
        } catch (IOException e) {
            setStatus("❌ 解压内置服务失败: " + e.getMessage());
            return false;
        }

        String payload = new File(getFilesDir(), "payload").getAbsolutePath();
        boolean ok;
        if (useRoot()) {
            String deploy =
                    "mkdir -p " + DATA_DIR + " && " +
                    "cp -r " + shellQuote(payload) + "/. " + DATA_DIR + "/ && " +
                    "chmod 755 " + DATA_DIR + "/bin/*.sh && " +
                    "sh " + STOP_SH + " >/dev/null 2>&1; " +
                    "sh " + START_SH;
            RootResult dep = runCmd(deploy);
            ok = dep.code == 0 || dep.out.contains("已启动");
            if (!ok) setStatus("❌ 部署失败: " + firstLine(dep.out));
        } else {
            File d = new File(dataDir());
            if (!d.exists() && !d.mkdirs()) {
                setStatus("❌ 无法创建私有数据目录 " + d);
                return false;
            }
            stopCurrentServiceSilently();
            ok = startAppServer(d);
            if (!ok) setStatus("❌ 无法监听 " + port + " 端口");
        }
        if (!ok) return false;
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
        if (!outDir.exists() && !outDir.mkdirs()) throw new IOException("无法创建目录 " + outDir);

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

    /* ==================== 邮箱转发配置 ==================== */

    private AlertDialog emailFwdDialog = null;

    private void showEmailForwardDialog() {
        ScrollView sv = new ScrollView(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(16), dp(8), dp(16), dp(8));

        CheckBox cEnable = new CheckBox(this);
        cEnable.setText("启用邮箱转发（收到新短信时发送到邮箱）");
        cEnable.setChecked(prefs.getBoolean("email_fwd_enabled", false));
        styleCheckBox(cEnable);

        TextView tHost = label("SMTP 服务器（如 smtp.qq.com / smtp.163.com）");
        EditText eHost = input(prefs.getString("email_fwd_host", "smtp.qq.com"));

        TextView tPort = label("端口（SSL 直连常用 465，STARTTLS 用 587）");
        EditText ePort = input(prefs.getString("email_fwd_port", "465"));
        ePort.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);

        CheckBox cSsl = new CheckBox(this);
        cSsl.setText("SSL/TLS 直连（465 勾选；587 不勾选）");
        cSsl.setChecked(prefs.getBoolean("email_fwd_ssl", true));
        styleCheckBox(cSsl);

        TextView tUser = label("邮箱账号（同时作为发件地址）");
        EditText eUser = input(prefs.getString("email_fwd_user", ""));

        TextView tPass = label("授权码/密码（QQ/163 邮箱需在邮箱设置里生成授权码）");
        EditText ePass = input(prefs.getString("email_fwd_pass", ""));
        ePass.setInputType(android.text.InputType.TYPE_CLASS_TEXT |
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);

        TextView tTo = label("收件人邮箱（多个用 ; 分隔）");
        EditText eTo = input(prefs.getString("email_fwd_to", ""));

        TextView tKw = label("关键词过滤（留空 = 转发全部短信）");
        EditText eKw = input(prefs.getString("email_fwd_keyword", ""));

        TextView tip = new TextView(this);
        tip.setText("需要「🛡 权限」中授予接收短信（RECEIVE_SMS）。转发记录可在下方查看。");
        tip.setTextSize(12);
        tip.setTextColor(mutedColor);
        tip.setPadding(0, dp(10), 0, dp(4));

        form.addView(cEnable);
        form.addView(tHost); form.addView(eHost);
        form.addView(tPort); form.addView(ePort);
        form.addView(cSsl);
        form.addView(tUser); form.addView(eUser);
        form.addView(tPass); form.addView(ePass);
        form.addView(tTo); form.addView(eTo);
        form.addView(tKw); form.addView(eKw);
        form.addView(tip);
        sv.addView(form);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("📧 邮箱转发")
                .setView(sv)
                .setPositiveButton("保存", (d, w) -> saveEmailForward(
                        cEnable.isChecked(),
                        eHost.getText().toString().trim(),
                        ePort.getText().toString().trim(),
                        cSsl.isChecked(),
                        eUser.getText().toString().trim(),
                        ePass.getText().toString(),
                        eTo.getText().toString().trim(),
                        eKw.getText().toString().trim(), false))
                .setNegativeButton("取消", null)
                .setNeutralButton("发送测试邮件", (d, w) -> saveEmailForward(
                        cEnable.isChecked(),
                        eHost.getText().toString().trim(),
                        ePort.getText().toString().trim(),
                        cSsl.isChecked(),
                        eUser.getText().toString().trim(),
                        ePass.getText().toString(),
                        eTo.getText().toString().trim(),
                        eKw.getText().toString().trim(), true))
                .create();
        styleDialog(dialog);
        dialog.show();
        // 中性按钮不关闭弹窗：重写点击逻辑
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            saveEmailForward(
                    cEnable.isChecked(),
                    eHost.getText().toString().trim(),
                    ePort.getText().toString().trim(),
                    cSsl.isChecked(),
                    eUser.getText().toString().trim(),
                    ePass.getText().toString(),
                    eTo.getText().toString().trim(),
                    eKw.getText().toString().trim(), true);
            sendTestEmail();
        });
        emailFwdDialog = dialog;
    }

    private void saveEmailForward(boolean enabled, String host, String portStr,
                                  boolean ssl, String user, String pass,
                                  String to, String keyword, boolean silent) {
        int port;
        try {
            port = Integer.parseInt(portStr);
        } catch (Exception e) {
            toast("端口需为数字"); return;
        }
        if (port < 1 || port > 65535) { toast("端口需为 1–65535"); return; }
        prefs.edit()
                .putBoolean("email_fwd_enabled", enabled)
                .putString("email_fwd_host", host)
                .putString("email_fwd_port", String.valueOf(port))
                .putBoolean("email_fwd_ssl", ssl)
                .putString("email_fwd_user", user)
                .putString("email_fwd_pass", pass)
                .putString("email_fwd_to", to)
                .putString("email_fwd_keyword", keyword)
                .apply();
        if (!silent) toast(enabled ? "邮箱转发已启用并保存" : "邮箱转发已关闭并保存");
    }

    private void sendTestEmail() {
        String host = prefs.getString("email_fwd_host", "").trim();
        String user = prefs.getString("email_fwd_user", "").trim();
        String pass = prefs.getString("email_fwd_pass", "");
        String to = prefs.getString("email_fwd_to", "").trim();
        if (host.isEmpty() || user.isEmpty() || pass.isEmpty() || to.isEmpty()) {
            toast("请先完整填写 SMTP 配置");
            return;
        }
        setStatus("⏳ 发送测试邮件…");
        new Thread(() -> {
            String result;
            try {
                String dateStr = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                        .format(new java.util.Date());
                new SmtpClient(host,
                        Integer.parseInt(prefs.getString("email_fwd_port", "465")),
                        prefs.getBoolean("email_fwd_ssl", true),
                        user, pass, user, to,
                        "邮箱转发测试邮件",
                        "这是一封测试邮件。\n收到即说明 SMTP 配置正确，新短信将自动转发到该邮箱。\n\n测试时间：" + dateStr)
                        .send();
                result = "OK";
            } catch (Exception e) {
                result = "FAIL: " + e.getMessage();
            }
            final String r = result;
            ui.post(() -> {
                if ("OK".equals(r)) toast("✅ 测试邮件已发送，请查收");
                else toast("❌ 测试失败: " + r);
                refreshStatus();
            });
        }, "sms-email-test").start();
    }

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
        styleCheckBox(cBind);

        TextView tPwd = label("新访问密码（留空 = 不修改，至少 6 位）");
        EditText ePwd = input("");
        ePwd.setInputType(android.text.InputType.TYPE_CLASS_TEXT |
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);

        TextView tEntry = label("安全入口（仅未登录访问网页时需要；留空关闭）");
        EditText eEntry = input(prefs.getString("entry", "").trim().replaceAll("^/+|/+$", ""));
        LinearLayout entryRow = new LinearLayout(this);
        entryRow.setOrientation(LinearLayout.HORIZONTAL);
        entryRow.addView(eEntry, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        entryRow.addView(makeBtn("设置", v -> applyEntry(
                eEntry.getText().toString().trim().replaceAll("^/+|/+$", ""))));

        LinearLayout entryActions = new LinearLayout(this);
        entryActions.setOrientation(LinearLayout.HORIZONTAL);
        entryActions.setPadding(0, dp(6), 0, 0);
        entryActions.addView(makeBtn("随机入口", v -> applyEntry(randomEntry())), btnParam());
        entryActions.addView(makeBtn("关闭入口", v -> applyEntry("")), btnParam());

        CheckBox cAuto = new CheckBox(this);
        cAuto.setText("开机自启（root）");
        cAuto.setChecked(prefs.getBoolean("autostart", false));
        styleCheckBox(cAuto);

        CheckBox cKeep = new CheckBox(this);
        cKeep.setText("后台保活悬浮窗（免 root，透明不阻挡点击）");
        cKeep.setChecked(prefs.getBoolean("keep_alive_overlay", true));
        styleCheckBox(cKeep);

        CheckBox cHideRecents = new CheckBox(this);
        cHideRecents.setText("划出应用后不在后台（最近任务）显示");
        cHideRecents.setChecked(prefs.getBoolean("hide_from_recents", false));
        styleCheckBox(cHideRecents);

        CheckBox cAutoEnter = new CheckBox(this);
        cAutoEnter.setText("进入应用自动启动服务（默认关闭）");
        cAutoEnter.setChecked(prefs.getBoolean("auto_start_on_enter", false));
        styleCheckBox(cAutoEnter);

        form.addView(tPort); form.addView(ePort);
        form.addView(cBind);
        form.addView(tPwd); form.addView(ePwd);
        form.addView(tEntry); form.addView(entryRow); form.addView(entryActions);
        form.addView(cAuto);
        form.addView(cKeep);
        form.addView(cHideRecents);
        form.addView(cAutoEnter);
        sv.addView(form);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("⚙ 服务配置")
                .setView(sv)
                .setPositiveButton("保存", (d, w) -> saveConfig(
                        ePort.getText().toString().trim(),
                        cBind.isChecked(),
                        ePwd.getText().toString(),
                        cAuto.isChecked(),
                        cKeep.isChecked(),
                        cHideRecents.isChecked(),
                        cAutoEnter.isChecked()))
                .setNegativeButton("取消", null)
                .create();
        styleDialog(dialog);
        dialog.show();
    }

    private TextView label(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(12);
        t.setTextColor(mutedColor);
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
                            final String newPwd, final boolean autostart,
                            final boolean keepOverlay, final boolean hideRecents,
                            final boolean autoStartOnEnter) {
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
        final int prevPort = port;
        final boolean prevBindAll = bindAll;
        port = newPort;
        bindAll = bindAllVal;

        new Thread(() -> {
            // 配置本身按旧端口判断服务原本是否运行；原本未运行时保存配置只写文件、不启动服务
            final boolean wasRunning = checkOurServiceOn(prevPort, 300);
            // 端口改成了其它程序正在监听的端口时，直接拒绝保存，避免写坏配置并停掉现有服务
            if (newPort != prevPort && checkPortOn(newPort, 300)
                    && !checkOurServiceOn(newPort, 300)) {
                port = prevPort;
                bindAll = prevBindAll;
                setStatus("❌ 端口 " + newPort + " 已被其它程序占用");
                ui.post(() -> toast("端口 " + newPort + " 已被其它程序占用，请更换端口"));
                refreshStatus();
                return;
            }
            prefs.edit()
                    .putString("port", String.valueOf(port))
                    .putBoolean("bind_all", bindAllVal)
                    .putBoolean("autostart", autostart)
                    .putBoolean("keep_alive_overlay", keepOverlay)
                    .putBoolean("hide_from_recents", hideRecents)
                    .putBoolean("auto_start_on_enter", autoStartOnEnter)
                    .apply();
            ui.post(() -> {
                applyRecentsVisibility();
                if (!keepOverlay) {
                    hideFloatingBall();
                } else if (!useRoot() && appServer != null) {
                    showFloatingBall();
                }
                refreshStatus();
            });
            String d = dataDir();
            StringBuilder cmd = new StringBuilder();
            cmd.append("mkdir -p ").append(d).append(" && ")
               .append("printf '%s' ").append(shellQuote("PORT=" + port + "\nBIND_ALL=" + (bindAllVal ? 1 : 0) + "\n"))
               .append(" > ").append(d + "/config.conf").append(" && ")
               .append("chmod 600 ").append(d + "/config.conf");

            if (!newPwd.isEmpty()) {
                String salt = readAuthSalt();
                if (TextUtils.isEmpty(salt)) salt = randomHex(8);
                String hash = sha256Hex(salt + newPwd);
                cmd.append(" && printf '%s' ")
                   .append(shellQuote("AUTH_SALT=" + salt + "\nAUTH_HASH=" + hash + "\nAUTH_DEFAULT=0\n"))
                   .append(" > ").append(d + "/auth.conf")
                   .append(" && chmod 600 ").append(d + "/auth.conf");
            }
            if (useRoot() && autostart) {
                cmd.append(" && mkdir -p /data/adb/service.d && printf '%s' ")
                   .append(shellQuote("#!/system/bin/sh\nsh " + START_SH + "\n"))
                   .append(" > ").append(AUTOSTART_SH)
                   .append(" && chmod 755 ").append(AUTOSTART_SH);
            } else {
                cmd.append(" && rm -f ").append(AUTOSTART_SH);
            }
            if (useRoot()) {
                // 始终先把 payload 部署到 DATA_DIR（保证脚本与页面为最新），
                // 但只有服务原本就在运行时才重启它
                String payload = new File(getFilesDir(), "payload").getAbsolutePath();
                cmd.append(" && mkdir -p ").append(DATA_DIR)
                   .append(" && cp -r ").append(shellQuote(payload)).append("/. ").append(DATA_DIR).append("/")
                   .append(" && chmod 755 ").append(DATA_DIR).append("/bin/*.sh");
                if (wasRunning) {
                    cmd.append(" && sh ").append(STOP_SH)
                       .append(" >/dev/null 2>&1; sh ").append(START_SH);
                }
                RootResult r = runCmd(cmd.toString());
                if (r.code != 0 && (wasRunning && !r.out.contains("已启动"))) {
                    setStatus("❌ 配置写入失败: " + firstLine(r.out));
                    return;
                }
            } else {
                // 免 root 模式绝不启动 nc 守护脚本，避免占用 8080 导致 AppHttpServer 绑定失败
                runCmd(cmd.toString());
                if (wasRunning) {
                    stopCurrentServiceSilently();
                    if (!startAppServer(new File(dataDir()))) {
                        setStatus("❌ 无法监听 " + port + " 端口"); return;
                    }
                }
            }
            if (wasRunning) {
                if (!waitForPort(8000)) {
                    if (checkPort(300)) {
                        setStatus("❌ 端口 " + port + " 被其它程序占用，服务未能启动");
                        toast("端口 " + port + " 已被其它程序占用，请更换端口后重新保存");
                    } else {
                        setStatus("❌ 服务未监听 " + port + " 端口");
                    }
                    return;
                }
                refreshStatus();
                toast("配置已保存并生效");
            } else {
                refreshStatus();
                toast("配置已保存（服务未运行，点「启动」后生效）");
            }
        }, "sms-config").start();
    }

    private String readAuthSalt() {
        RootResult r = runCmd("cat " + dataDir() + "/auth.conf 2>/dev/null");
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

    /* ==================== 安全入口管理 ==================== */

    private void applyEntry(final String entryVal) {
        if (!entryVal.isEmpty() && !entryVal.matches("[A-Za-z0-9_-]{3,64}")) {
            toast("安全入口需为 3–64 位字母/数字/下划线/连字符");
            return;
        }
        prefs.edit().putString("entry", entryVal).apply();
        refreshStatus();
        new Thread(() -> {
            String d = dataDir();
            String cmd = "mkdir -p " + d + " && " +
                    "printf '%s' " + shellQuote(entryVal) + " > " + d + "/.entry && " +
                    "chmod 600 " + d + "/.entry";
            RootResult r = runCmd(cmd);
            if (r.code != 0) {
                setStatus("❌ 安全入口更新失败: " + firstLine(r.out));
                return;
            }
            // 服务原本未运行时不启动服务；入口文件每次请求都会重新读取，
            // 下次启动即按新入口生效
            if (checkOurServiceOn(port, 300)) {
                if (!useRoot()) {
                    stopCurrentServiceSilently();
                    if (!startAppServer(new File(dataDir()))) {
                        setStatus("❌ 无法监听 " + port + " 端口"); return;
                    }
                }
                if (!waitForPort(8000)) {
                    setStatus("❌ 服务未监听 " + port + " 端口");
                    return;
                }
            }
            refreshStatus();
            toast(entryVal.isEmpty() ? "✅ 安全入口已关闭" : "✅ 安全入口已设为 /" + entryVal);
        }, "sms-entry").start();
    }

    private String getLanIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (ni.isLoopback() || !ni.isUp()) continue;
                String name = ni.getName().toLowerCase();
                if (name.startsWith("docker") || name.startsWith("br-") || name.startsWith("veth") ||
                    name.startsWith("virbr") || name.startsWith("tun") || name.startsWith("tap") ||
                    name.startsWith("tailscale") || name.startsWith("wg") || name.startsWith("zt") ||
                    name.startsWith("ppp")) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress()) {
                        String ip = a.getHostAddress();
                        if (!ip.startsWith("169.254.") &&
                            !ip.matches("^100\\.(6[4-9]|[7-9]\\d|1[01]\\d|12[0-7])\\..*")) return ip;
                    }
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    /* ==================== 服务操作 ==================== */

    private void startService() {
        manualStopped = false;
        new Thread(() -> {
            // 免 root 模式不调用 su，避免首次触发 root 授权弹窗导致启动阻塞
            if ("app".equals(preferMode)) {
                rootOk = false;
            } else {
                RootResult r = execSuWithTimeout("id -u", 2500);
                rootOk = (r.code == 0 && "0".equals(r.out.trim()));
                if (!rootOk) toast("将以普通应用权限启动测试服务");
            }
            if (isPortOpen()) {
                toast("服务已在运行");
                refreshStatus();
                return;
            }
            if (checkPort(300)) {
                setStatus("⚠️ 端口 " + port + " 被其它程序占用");
                toast("端口 " + port + " 已被其它程序占用，请到「⚙ 配置」更换端口");
                refreshStatus();
                return;
            }
            setStatus("⏳ 启动服务…");
            if (deployAndStart()) {
                refreshStatus();
                toast("服务已启动");
            }
        }, "sms-start").start();
    }

    private void stopService() {
        manualStopped = true;
        needAutoStartOnEnter = false;
        setStatus("⏳ 停止服务…");
        new Thread(() -> {
            // 进程被系统重建后 rootOk 会复位为 false；若直接按 useRoot() 判断，
            // 会误走免 root 分支而无法终止 root 守护进程。先重新探测 root 再停止。
            if (!"app".equals(preferMode)) {
                RootResult r = execSuWithTimeout("id -u", 2500);
                rootOk = (r.code == 0 && "0".equals(r.out.trim()));
            }
            if (rootOk) {
                runCmd("sh " + STOP_SH + " >/dev/null 2>&1");
            }
            // 同时清理免 root 侧残留（AppHttpServer / 前台服务 / 透明悬浮窗 / 私有 nc）
            stopCurrentServiceSilently();
            WebToolkitService.stop(this);
            ui.post(() -> {
                setStatus("⏹ 服务已停止");
                refreshStatus();
            });
        }, "sms-stop").start();
    }

    private void showLog() {
        if (useRoot()) {
            runAsync("tail -n 60 " + LOG_FILE + " 2>/dev/null || echo '(暂无日志)'", null, () -> {
                final String log = lastResult;
                ui.post(() -> showLogDialog("守护进程日志", log));
            });
        } else {
            // 免 root 模式：读取 AppHttpServer 写入私有数据目录的 server.log
            new Thread(() -> {
                String log = "(暂无日志)";
                try {
                    File f = new File(dataDir(), "server.log");
                    if (f.exists()) {
                        java.util.List<String> lines = java.nio.file.Files.readAllLines(
                                f.toPath(), java.nio.charset.StandardCharsets.UTF_8);
                        int from = Math.max(0, lines.size() - 60);
                        StringBuilder sb = new StringBuilder();
                        for (int i = from; i < lines.size(); i++) sb.append(lines.get(i)).append('\n');
                        if (sb.length() > 0) log = sb.toString();
                    }
                } catch (Exception e) {
                    log = "读取日志失败: " + e.getMessage();
                }
                final String out = log;
                ui.post(() -> showLogDialog("免 root 服务日志", out));
            }, "sms-log-app").start();
        }
    }

    private void showLogDialog(String title, final String log) {
        ScrollView sv = new ScrollView(this);
        TextView tv = new TextView(this);
        tv.setText(log);
        tv.setTextSize(11);
        tv.setTextColor(textColor);
        tv.setPadding(dp(12), dp(12), dp(12), dp(12));
        sv.addView(tv);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(sv)
                .setPositiveButton("关闭", null)
                .create();
        styleDialog(dialog);
        dialog.show();
    }

    private volatile String lastResult = "";

    private void runAsync(final String cmd, final String okMsg, final Runnable done) {
        new Thread(() -> {
            RootResult r = runCmd(cmd);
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

    private boolean useRoot() {
        if ("app".equals(preferMode)) return false;
        return rootOk;
    }

    private String dataDir() {
        return useRoot() ? DATA_DIR : getFilesDir().getAbsolutePath() + "/sms-webtoolkit-data";
    }

    private RootResult runCmd(String command) {
        return execPb(makePb(command, useRoot(), dataDir()));
    }

    private RootResult execApp(String command) {
        return execPb(makePb(command, false, dataDir()));
    }

    private RootResult execRoot(String command) {
        return execPb(makePb(command, true, DATA_DIR));
    }

    /** 带超时的 su 检测，避免首次授权弹窗无限等待 */
    private static RootResult execSuWithTimeout(String command, int timeoutMs) {
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", command);
            pb.redirectErrorStream(true);
            final Process p = pb.start();
            final StringBuilder sb = new StringBuilder();
            final Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(p.getInputStream(), "UTF-8"))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(line);
                    }
                } catch (Exception ignored) {}
            });
            reader.setDaemon(true);
            reader.start();
            if (!p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                p.destroy();
                return new RootResult(-1, "su 授权超时");
            }
            reader.join(500);
            return new RootResult(p.exitValue(), sb.toString());
        } catch (Exception e) {
            return new RootResult(-1, e.getMessage() == null ? "执行异常" : e.getMessage());
        }
    }

    private static ProcessBuilder makePb(String command, boolean asRoot, String dd) {
        ProcessBuilder pb = asRoot ? new ProcessBuilder("su", "-c", command)
                                   : new ProcessBuilder("sh", "-c", command);
        pb.environment().put("SMS_WEBTOOLKIT_DATA_DIR", dd);
        pb.redirectErrorStream(true);
        return pb;
    }

    private static RootResult execPb(ProcessBuilder pb) {
        Process p = null;
        try {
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

    /** 端口上是否是本工具的服务（而非被其它程序占用） */
    private boolean isPortOpen() {
        return checkOurServiceOn(port, 300);
    }

    private boolean waitForPort(int timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (checkOurServiceOn(port, 250)) return true;
            try { Thread.sleep(150); } catch (InterruptedException e) { break; }
        }
        return false;
    }

    /** 仅判断 TCP 端口是否可连接（不区分监听者） */
    private boolean checkPort(int connectTimeoutMs) {
        return checkPortOn(port, connectTimeoutMs);
    }

    private boolean checkPortOn(int p, int connectTimeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", p), connectTimeoutMs);
            return true;
        } catch (IOException ignored) {
            return false;
        } finally {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    /**
     * 识别本服务：向指定端口发 GET /api/auth/status，
     * root 与免 root 模式均会返回 {"ok":true,"authenticated":...}。
     * 单纯 TCP 连通可能是其它程序占用端口，不能据此认为服务在运行。
     */
    private boolean checkOurServiceOn(int p, int timeoutMs) {
        if (!checkPortOn(p, timeoutMs)) return false;
        // 若配置了安全入口，未登录且不带前缀的 /api/auth/status 会返回纯文本 404，
        // 因此需同时尝试带入口前缀的路径；入口来源可能是 prefs，也可能是数据目录 .entry
        java.util.LinkedHashSet<String> paths = new java.util.LinkedHashSet<>();
        paths.add("/api/auth/status");
        String e1 = prefs.getString("entry", "").trim().replaceAll("^/+|/+$", "");
        if (!e1.isEmpty() && e1.matches("[A-Za-z0-9_-]{3,64}")) paths.add("/" + e1 + "/api/auth/status");

        for (int pass = 0; pass < 2; pass++) {
          if (pass == 1) {
            // 仅当前面未命中时才读数据目录 .entry（网页端改过入口时 prefs 可能未同步）
            String e2 = runCmd("cat " + dataDir() + "/.entry 2>/dev/null").out.trim()
                    .replaceAll("^/+|/+$", "");
            if (!e2.isEmpty() && e2.matches("[A-Za-z0-9_-]{3,64}")) {
                paths.add("/" + e2 + "/api/auth/status");
            }
          }
          for (String path : paths) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress("127.0.0.1", p), timeoutMs);
                s.setSoTimeout(timeoutMs);
                java.io.OutputStream out = s.getOutputStream();
                out.write(("GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                out.flush();
                BufferedReader br = new BufferedReader(
                        new InputStreamReader(s.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null && sb.length() < 4096) sb.append(line);
                String resp = sb.toString();
                if (resp.contains("\"ok\":true") && resp.contains("\"authenticated\"")) return true;
            } catch (Exception ignored) {
            } finally {
                try { s.close(); } catch (IOException ignored) {}
            }
          }
        }
        return false;
    }
}
