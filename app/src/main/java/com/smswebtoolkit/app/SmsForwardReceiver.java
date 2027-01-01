package com.smswebtoolkit.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.provider.Telephony;
import android.telephony.SmsMessage;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 新短信到达 → 按用户配置转发到邮箱（移植自 SmsForwarder 的邮箱转发思路）。
 * 纯 Java SMTP（SmtpClient），无第三方依赖；配置存于 App prefs。
 */
public class SmsForwardReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(intent.getAction())) return;

        SharedPreferences prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
        if (!prefs.getBoolean("email_fwd_enabled", false)) return;

        String host = prefs.getString("email_fwd_host", "").trim();
        String user = prefs.getString("email_fwd_user", "").trim();
        if (host.isEmpty() || user.isEmpty()) return;

        // 解析短信（多段短信拼接）
        StringBuilder bodySb = new StringBuilder();
        String from = "";
        long date = System.currentTimeMillis();
        SmsMessage[] msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent);
        if (msgs == null || msgs.length == 0) return;
        for (SmsMessage m : msgs) {
            if (m == null) continue;
            if (from.isEmpty()) from = m.getOriginatingAddress() == null ? "" : m.getOriginatingAddress();
            bodySb.append(m.getMessageBody() == null ? "" : m.getMessageBody());
            date = Math.min(date, m.getTimestampMillis() > 0 ? m.getTimestampMillis() : date);
        }
        final String body = bodySb.toString();
        final String sender = from;
        if (body.isEmpty()) return;

        // 关键词过滤（留空 = 转发全部）
        String keyword = prefs.getString("email_fwd_keyword", "").trim();
        if (!keyword.isEmpty() && !(body.contains(keyword) || sender.contains(keyword))) return;

        final int port;
        try {
            port = Integer.parseInt(prefs.getString("email_fwd_port", "465").trim());
        } catch (Exception e) {
            return;
        }
        if (port < 1 || port > 65535) return;
        final boolean ssl = prefs.getBoolean("email_fwd_ssl", true);
        final String pass = prefs.getString("email_fwd_pass", "");
        final String to = prefs.getString("email_fwd_to", "").trim();
        final String fromAddr = user;
        final String simSlot = getSimSlot(intent);

        String dateStr = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(date));
        final String subject = "短信转发：来自 " + sender;
        final String mailBody = "收件时间：" + dateStr + "\n" +
                "发件号码：" + sender + "\n" +
                (simSlot.isEmpty() ? "" : "卡槽：" + simSlot + "\n") +
                "短信内容：\n" + body;

        new Thread(() -> {
            String result;
            try {
                new SmtpClient(host, port, ssl, user, pass, fromAddr, to, subject, mailBody).send();
                result = "OK";
            } catch (Exception e) {
                result = "FAIL: " + e.getMessage();
            }
            appendLog(context, dateStr, sender, result);
        }, "sms-email-fwd").start();
    }

    private static String getSimSlot(Intent intent) {
        try {
            int slot = intent.getIntExtra("slot", -1);
            if (slot >= 0) return "SIM" + (slot + 1);
        } catch (Exception ignored) {}
        return "";
    }

    private static void appendLog(Context context, String dateStr, String sender, String result) {
        try {
            File f = new File(context.getFilesDir(), "email_forward.log");
            String line = dateStr + "  " + sender + "  " + result + "\n";
            FileOutputStream out = new FileOutputStream(f, true);
            out.write(line.getBytes(StandardCharsets.UTF_8));
            out.close();
            // 控制日志大小：超过 64KB 时从头截断一半
            if (f.length() > 65536) {
                byte[] all = readFile(f);
                String text = new String(all, StandardCharsets.UTF_8);
                String half = text.substring(text.length() / 2);
                FileOutputStream w = new FileOutputStream(f, false);
                w.write(half.getBytes(StandardCharsets.UTF_8));
                w.close();
            }
        } catch (Exception ignored) {}
    }

    private static byte[] readFile(File f) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        java.io.FileInputStream fis = new java.io.FileInputStream(f);
        byte[] buf = new byte[8192];
        int n;
        while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
        fis.close();
        return bos.toByteArray();
    }

    /** 供 App 内「查看日志」读取 */
    static String readLog(Context context) {
        try {
            File f = new File(context.getFilesDir(), "email_forward.log");
            if (!f.exists()) return "（暂无转发记录）";
            byte[] all = readFile(f);
            String text = new String(all, StandardCharsets.UTF_8);
            String[] lines = text.split("\n");
            int from = Math.max(0, lines.length - 30);
            StringBuilder sb = new StringBuilder();
            for (int i = from; i < lines.length; i++) sb.append(lines[i]).append('\n');
            return sb.toString();
        } catch (Exception e) {
            return "读取失败: " + e.getMessage();
        }
    }
}
