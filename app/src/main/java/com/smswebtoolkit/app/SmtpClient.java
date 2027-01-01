package com.smswebtoolkit.app;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Base64;

import javax.net.SocketFactory;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 纯 Java 实现的 SMTP 客户端（无第三方依赖），支持：
 * - SSL/TLS 直连（465 端口，如 QQ/163/Gmail）
 * - 明文连接 + STARTTLS 升级（587/25 端口）
 * - AUTH LOGIN（邮箱授权码）
 *
 * 适配 sms-webtoolkit 的纯 javac 构建流程（不引入 javax.mail）。
 */
final class SmtpClient {

    final String host;
    final int port;
    final boolean ssl;          // true = 465 式 SSL 直连
    final String user;
    final String pass;
    final String from;
    final String to;
    final String subject;
    final String body;

    private Socket socket;
    private BufferedReader in;
    private BufferedWriter out;

    SmtpClient(String host, int port, boolean ssl, String user, String pass,
               String from, String to, String subject, String body) {
        this.host = host;
        this.port = port;
        this.ssl = ssl;
        this.user = user;
        this.pass = pass;
        this.from = from;
        this.to = to;
        this.subject = subject == null || subject.isEmpty() ? "(no subject)" : subject;
        this.body = body == null ? "" : body;
    }

    /** 发送邮件，失败抛异常（消息含 SMTP 服务器响应），成功返回 "OK" */
    String send() throws Exception {
        try {
            connect();
            // EHLO
            cmd("EHLO smswebtoolkit", 250);
            // STARTTLS 升级（仅非 SSL 直连时）
            if (!ssl) {
                String r = readResp();
                if (r.contains("STARTTLS")) {
                    cmd("STARTTLS", 220);
                    // Android 的 getDefault() 声明返回 SocketFactory，需向下转型才有 createSocket(Socket,...) 重载
                    SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
                    SSLSocket tls = (SSLSocket) f.createSocket(socket, host, port, true);
                    tls.startHandshake();
                    socket = tls;
                    resetStreams();
                    cmd("EHLO smswebtoolkit", 250);
                }
            }
            // AUTH LOGIN
            cmd("AUTH LOGIN", 334);
            cmd(Base64.getEncoder().encodeToString(user.getBytes("UTF-8")), 334);
            cmd(Base64.getEncoder().encodeToString(pass.getBytes("UTF-8")), 235);
            // 信封
            cmd("MAIL FROM:<" + from + ">", 250);
            for (String rcpt : to.split("[;,]")) {
                rcpt = rcpt.trim();
                if (rcpt.isEmpty()) continue;
                String r = cmd("RCPT TO:<" + rcpt + ">", -1);
                if (!r.startsWith("250") && !r.startsWith("251")) {
                    throw new IOException("收件人被拒绝: " + r);
                }
            }
            // DATA
            cmd("DATA", 354);
            out.write(buildMime());
            out.write("\r\n.\r\n");
            out.flush();
            cmd(null, 250);
            cmd("QUIT", 221);
            return "OK";
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private void connect() throws IOException {
        if (ssl) {
            socket = SSLSocketFactory.getDefault().createSocket();
            socket.connect(new InetSocketAddress(host, port), 15000);
        } else {
            socket = new Socket();
            socket.connect(new InetSocketAddress(host, port), 15000);
        }
        socket.setSoTimeout(20000);
        resetStreams();
        String greeting = readResp();
        if (!greeting.startsWith("220")) throw new IOException("服务器拒绝连接: " + greeting);
    }

    private void resetStreams() throws IOException {
        in = new BufferedReader(new InputStreamReader(socket.getInputStream(), "ISO-8859-1"));
        out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), "ISO-8859-1"));
    }

    /** 发送命令并校验响应码；expect<0 表示返回原始响应（多码兼容） */
    private String cmd(String command, int expect) throws IOException {
        if (command != null) {
            out.write(command + "\r\n");
            out.flush();
        }
        String r = readResp();
        if (expect >= 0 && !r.startsWith(String.valueOf(expect))) {
            throw new IOException("SMTP " + r);
        }
        return r;
    }

    /** 读取可能的多行响应（"250-xxx" 继续，"250 xxx" 结束） */
    private String readResp() throws IOException {
        StringBuilder sb = new StringBuilder();
        String line = in.readLine();
        if (line == null) throw new IOException("服务器中断连接");
        sb.append(line);
        while (line.length() >= 4 && line.charAt(3) == '-') {
            line = in.readLine();
            if (line == null) break;
            sb.append('\n').append(line);
        }
        return sb.toString();
    }

    /** 组装 MIME 邮件（头部 ASCII 编码词，正文 UTF-8，点转义） */
    private String buildMime() {
        StringBuilder m = new StringBuilder();
        m.append("From: \"SMS WebToolkit\" <").append(from).append(">\r\n");
        m.append("To: <").append(to.replace(';', ',')).append(">\r\n");
        m.append("Subject: =?UTF-8?B?").append(
                Base64.getEncoder().encodeToString(subject.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .append("?=\r\n");
        m.append("MIME-Version: 1.0\r\n");
        m.append("Content-Type: text/plain; charset=UTF-8\r\n");
        // 正文用 base64：命令流按 ISO-8859-1 写出，非 ASCII 字节会被替换成问号；
        // base64 全 ASCII 无损，且 MimeEncoder 自动按 76 字符换行
        m.append("Content-Transfer-Encoding: base64\r\n");
        m.append("Date: ").append(new java.util.Date().toString()).append("\r\n");
        m.append("\r\n");
        m.append(Base64.getMimeEncoder().encodeToString(
                body.getBytes(java.nio.charset.StandardCharsets.UTF_8))).append("\r\n");
        return m.toString();
    }
}
