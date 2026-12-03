package com.tunnel.cloudflared;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 本地 API Key 鉴权反向代理。
 *
 * 背景：Cloudflare 不给 trycloudflare.com 域名发放密钥，Quick Tunnel 也没有可用于
 * 非交互客户端的入口认证。因此把隧道指向本代理的端口，由代理校验密钥后再转发到
 * 真实的上游服务，入口认证落在 App 进程内。
 *
 * 每个连接只处理一个请求（对上游声明 Connection: close），这样请求体边界只依赖
 * 本次请求自身的 Content-Length 或 chunked 编码，不需要维护跨请求连接状态。
 *
 * 只监听 127.0.0.1，外部无法绕过隧道直连本代理。
 */
public final class ApiKeyProxy implements Closeable {

    private static final int MAX_HEADER_LINE_BYTES = 8 * 1024;
    private static final int MAX_HEADER_LINES = 100;
    private static final int MAX_HEADER_TOTAL_BYTES = 32 * 1024;
    private static final int MAX_CONCURRENT_CONNECTIONS = 32;
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int IO_TIMEOUT_MS = 60000;
    private static final int AUTH_FAIL_LIMIT = 20;
    private static final long AUTH_FAIL_WINDOW_MS = 60000L;
    private static final int BUFFER_SIZE = 16 * 1024;

    private final int upstreamPort;
    private final byte[] expectedKey;
    private final ServerSocket serverSocket;
    private final ThreadPoolExecutor workers;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<String, FailWindow> failures = new HashMap<String, FailWindow>();

    private Thread acceptThread;

    private ApiKeyProxy(int upstreamPort, String apiKey, ServerSocket socket) {
        this.upstreamPort = upstreamPort;
        this.expectedKey = apiKey.getBytes(StandardCharsets.UTF_8);
        this.serverSocket = socket;
        this.workers = new ThreadPoolExecutor(
                0,
                MAX_CONCURRENT_CONNECTIONS,
                30L,
                TimeUnit.SECONDS,
                new SynchronousQueue<Runnable>(),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable runnable) {
                        Thread thread = new Thread(runnable, "cf-apikey-proxy");
                        thread.setDaemon(true);
                        return thread;
                    }
                });
    }

    /** 在 127.0.0.1 的随机空闲端口上启动代理，转发到 upstreamPort。 */
    public static ApiKeyProxy start(int upstreamPort, String apiKey) throws IOException {
        String key = apiKey == null ? "" : apiKey.trim();
        if (key.isEmpty()) {
            throw new IOException("API 密钥为空");
        }
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 50);
        ApiKeyProxy proxy = new ApiKeyProxy(upstreamPort, key, socket);
        proxy.startAcceptLoop();
        return proxy;
    }

    /** 代理实际监听的端口，隧道应该指向这里。 */
    public int getPort() {
        return serverSocket.getLocalPort();
    }

    private void startAcceptLoop() {
        running.set(true);
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running.get()) {
                    final Socket client;
                    try {
                        client = serverSocket.accept();
                    } catch (IOException e) {
                        if (running.get()) {
                            TunnelManager.log("鉴权代理 accept 失败: " + e.getMessage());
                        }
                        continue;
                    }
                    try {
                        workers.execute(new Runnable() {
                            @Override
                            public void run() {
                                handleClient(client);
                            }
                        });
                    } catch (RejectedExecutionException e) {
                        closeQuietly(client);
                        TunnelManager.log("鉴权代理并发已满，丢弃一个连接");
                    }
                }
            }
        }, "cf-apikey-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void handleClient(Socket client) {
        Socket upstream = null;
        try {
            client.setSoTimeout(IO_TIMEOUT_MS);
            client.setTcpNoDelay(true);
            InputStream clientIn = client.getInputStream();
            OutputStream clientOut = client.getOutputStream();

            HeaderReader reader = new HeaderReader(clientIn);
            String requestLine = reader.readLine();
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            List<String> headers = readHeaders(reader);
            if (headers == null) {
                sendJson(clientOut, 400, "Bad Request", "malformed request headers");
                return;
            }

            String remote = client.getInetAddress() == null
                    ? "unknown" : client.getInetAddress().getHostAddress();
            if (isBlocked(remote)) {
                sendJson(clientOut, 429, "Too Many Requests", "too many failed attempts");
                return;
            }
            if (!isAuthorized(headers, remote)) {
                sendJson(clientOut, 401, "Unauthorized", "missing or invalid api key");
                return;
            }
            if (hasUpgrade(headers)) {
                sendJson(clientOut, 501, "Not Implemented",
                        "websocket upgrade is not supported through the api key proxy");
                return;
            }

            upstream = new Socket();
            upstream.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),
                    upstreamPort), CONNECT_TIMEOUT_MS);
            upstream.setSoTimeout(IO_TIMEOUT_MS);
            upstream.setTcpNoDelay(true);
            OutputStream upstreamOut = upstream.getOutputStream();
            InputStream upstreamIn = upstream.getInputStream();

            writeUpstreamRequest(upstreamOut, requestLine, headers);

            // 客户端声明 Expect: 100-continue 时由代理补发，避免请求体卡住上游等待。
            if (wantsContinue(headers)) {
                clientOut.write("HTTP/1.1 100 Continue\r\n\r\n"
                        .getBytes(StandardCharsets.ISO_8859_1));
                clientOut.flush();
            }

            forwardRequestBody(clientIn, upstreamOut, headers);
            upstreamOut.flush();
            // 部分上游要看到 EOF 才回响应，请求体转发完后关闭写方向。
            try {
                upstream.shutdownOutput();
            } catch (IOException ignored) {
            }

            String method = requestLine.split(" ", 2)[0].toUpperCase(Locale.ROOT);
            relayResponse(upstreamIn, clientOut, "HEAD".equals(method));
            clientOut.flush();
        } catch (SocketTimeoutException e) {
            TunnelManager.log("鉴权代理：连接超时");
        } catch (IOException e) {
            TunnelManager.log("鉴权代理转发失败: " + e.getMessage());
        } catch (Throwable t) {
            TunnelManager.log("鉴权代理内部错误: " + t);
        } finally {
            closeQuietly(upstream);
            closeQuietly(client);
        }
    }

    private List<String> readHeaders(HeaderReader reader) throws IOException {
        List<String> headers = new ArrayList<String>();
        for (int i = 0; i < MAX_HEADER_LINES; i++) {
            String line = reader.readLine();
            if (line == null) {
                return null;
            }
            if (line.isEmpty()) {
                return headers;
            }
            headers.add(line);
        }
        return null;
    }

    /** 同时接受 X-API-Key 与 Authorization: Bearer，便于各类客户端直接调用。 */
    private boolean isAuthorized(List<String> headers, String remote) {
        String presented = null;
        for (String line : headers) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            if ("x-api-key".equals(name)) {
                presented = value;
                break;
            }
            if ("authorization".equals(name) && presented == null
                    && value.regionMatches(true, 0, "Bearer ", 0, 7)) {
                presented = value.substring(7).trim();
            }
        }
        if (presented == null || presented.isEmpty()) {
            recordFailure(remote);
            return false;
        }
        // 定长比较，避免按字节提前返回泄露前缀信息。
        boolean ok = MessageDigest.isEqual(
                presented.getBytes(StandardCharsets.UTF_8), expectedKey);
        if (!ok) {
            recordFailure(remote);
            return false;
        }
        clearFailures(remote);
        return true;
    }

    private boolean isBlocked(String remote) {
        synchronized (failures) {
            FailWindow window = failures.get(remote);
            if (window == null) {
                return false;
            }
            if (System.currentTimeMillis() - window.windowStart > AUTH_FAIL_WINDOW_MS) {
                failures.remove(remote);
                return false;
            }
            return window.count >= AUTH_FAIL_LIMIT;
        }
    }

    private void recordFailure(String remote) {
        synchronized (failures) {
            long now = System.currentTimeMillis();
            FailWindow window = failures.get(remote);
            if (window == null || now - window.windowStart > AUTH_FAIL_WINDOW_MS) {
                failures.put(remote, new FailWindow(now));
                return;
            }
            window.count++;
        }
    }

    private void clearFailures(String remote) {
        synchronized (failures) {
            failures.remove(remote);
        }
    }

    private static boolean hasUpgrade(List<String> headers) {
        for (String line : headers) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            if ("upgrade".equals(line.substring(0, colon).trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static boolean wantsContinue(List<String> headers) {
        for (String line : headers) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            if ("expect".equals(line.substring(0, colon).trim().toLowerCase(Locale.ROOT))
                    && line.substring(colon + 1).trim().toLowerCase(Locale.ROOT)
                    .contains("100-continue")) {
                return true;
            }
        }
        return false;
    }

    private void writeUpstreamRequest(OutputStream out, String requestLine,
                                      List<String> headers) throws IOException {
        StringBuilder sb = new StringBuilder(256);
        sb.append(requestLine).append("\r\n");
        for (String line : headers) {
            if (isRequestHopByHop(line)) {
                continue;
            }
            sb.append(line).append("\r\n");
        }
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    /** 鉴权头与连接管理头不向上游透传，避免密钥泄漏到被代理的服务。 */
    private static boolean isRequestHopByHop(String headerLine) {
        int colon = headerLine.indexOf(':');
        if (colon <= 0) {
            return true;
        }
        String name = headerLine.substring(0, colon).trim().toLowerCase(Locale.ROOT);
        if ("x-api-key".equals(name) || "authorization".equals(name)
                || "connection".equals(name) || "proxy-connection".equals(name)
                || "keep-alive".equals(name) || "te".equals(name)
                || "trailer".equals(name) || "upgrade".equals(name)
                || "expect".equals(name)) {
            return true;
        }
        return false;
    }

    private void forwardRequestBody(InputStream clientIn, OutputStream upstreamOut,
                                    List<String> headers) throws IOException {
        if (isChunked(headers)) {
            relayChunked(clientIn, upstreamOut);
            return;
        }
        long length = contentLengthOf(headers);
        if (length > 0) {
            relayFixed(clientIn, upstreamOut, length);
        }
    }

    private void relayResponse(InputStream upstreamIn, OutputStream clientOut,
                               boolean headRequest) throws IOException {
        HeaderReader reader = new HeaderReader(upstreamIn);
        String statusLine = reader.readLine();
        if (statusLine == null) {
            throw new IOException("上游未返回响应");
        }

        List<String> headers = new ArrayList<String>();
        long contentLength = -1L;
        boolean chunked = false;
        while (true) {
            String line = reader.readLine();
            if (line == null) {
                throw new IOException("上游响应头不完整");
            }
            if (line.isEmpty()) {
                break;
            }
            headers.add(line);
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            if ("content-length".equals(name)) {
                try {
                    contentLength = Long.parseLong(value);
                } catch (NumberFormatException ignored) {
                }
            } else if ("transfer-encoding".equals(name)
                    && value.toLowerCase(Locale.ROOT).contains("chunked")) {
                chunked = true;
            }
        }

        StringBuilder sb = new StringBuilder(256);
        sb.append(statusLine).append("\r\n");
        for (String line : headers) {
            if (isResponseHopByHop(line)) {
                continue;
            }
            sb.append(line).append("\r\n");
        }
        sb.append("Connection: close\r\n\r\n");
        clientOut.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        clientOut.flush();

        if (headRequest || isBodyless(statusLine)) {
            return;
        }
        if (chunked) {
            relayChunked(upstreamIn, clientOut);
        } else if (contentLength >= 0) {
            relayFixed(upstreamIn, clientOut, contentLength);
        } else {
            relayUntilEof(upstreamIn, clientOut);
        }
    }

    /** transfer-encoding 必须保留，chunked 响应体是按原编码透传的。 */
    private static boolean isResponseHopByHop(String headerLine) {
        int colon = headerLine.indexOf(':');
        if (colon <= 0) {
            return false;
        }
        String name = headerLine.substring(0, colon).trim().toLowerCase(Locale.ROOT);
        return "connection".equals(name) || "proxy-connection".equals(name)
                || "keep-alive".equals(name);
    }

    private static boolean isBodyless(String statusLine) {
        String[] parts = statusLine.split(" ", 3);
        if (parts.length < 2) {
            return false;
        }
        int code;
        try {
            code = Integer.parseInt(parts[1].trim());
        } catch (NumberFormatException e) {
            return false;
        }
        return code == 204 || code == 304 || (code >= 100 && code < 200);
    }

    private void relayFixed(InputStream in, OutputStream out, long length) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        long remaining = length;
        while (remaining > 0) {
            int want = (int) Math.min(buffer.length, remaining);
            int read = in.read(buffer, 0, want);
            if (read < 0) {
                throw new IOException("数据在声明的长度之前结束");
            }
            out.write(buffer, 0, read);
            out.flush();
            remaining -= read;
        }
    }

    private void relayChunked(InputStream in, OutputStream out) throws IOException {
        HeaderReader reader = new HeaderReader(in);
        while (true) {
            reader.resetBudget();
            String sizeLine = reader.readLine();
            if (sizeLine == null) {
                throw new IOException("chunked 数据提前结束");
            }
            out.write((sizeLine + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            long size = parseChunkSize(sizeLine);
            if (size == 0L) {
                while (true) {
                    reader.resetBudget();
                    String trailer = reader.readLine();
                    if (trailer == null) {
                        throw new IOException("chunked 数据缺少结束标记");
                    }
                    out.write((trailer + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    if (trailer.isEmpty()) {
                        out.flush();
                        return;
                    }
                }
            }
            relayFixed(in, out, size);
            byte[] crlf = new byte[2];
            if (readFully(in, crlf, crlf.length) != crlf.length) {
                throw new IOException("chunked 数据缺少分块结尾");
            }
            out.write(crlf);
        }
    }

    private void relayUntilEof(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        int read;
        while ((read = in.read(buffer)) >= 0) {
            if (read == 0) {
                continue;
            }
            out.write(buffer, 0, read);
            out.flush();
        }
    }

    private static long parseChunkSize(String sizeLine) throws IOException {
        int semicolon = sizeLine.indexOf(';');
        String hex = (semicolon >= 0 ? sizeLine.substring(0, semicolon) : sizeLine).trim();
        if (hex.isEmpty()) {
            throw new IOException("chunked 分块长度为空");
        }
        try {
            return Long.parseLong(hex, 16);
        } catch (NumberFormatException e) {
            throw new IOException("chunked 分块长度非法: " + hex);
        }
    }

    private static boolean isChunked(List<String> headers) {
        for (String line : headers) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            if ("transfer-encoding".equals(
                    line.substring(0, colon).trim().toLowerCase(Locale.ROOT))
                    && line.substring(colon + 1).trim().toLowerCase(Locale.ROOT)
                    .contains("chunked")) {
                return true;
            }
        }
        return false;
    }

    private static long contentLengthOf(List<String> headers) {
        for (String line : headers) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            if ("content-length".equals(
                    line.substring(0, colon).trim().toLowerCase(Locale.ROOT))) {
                try {
                    return Long.parseLong(line.substring(colon + 1).trim());
                } catch (NumberFormatException ignored) {
                    return -1L;
                }
            }
        }
        return -1L;
    }

    private static int readFully(InputStream in, byte[] buffer, int length) throws IOException {
        int total = 0;
        while (total < length) {
            int read = in.read(buffer, total, length - total);
            if (read < 0) {
                break;
            }
            total += read;
        }
        return total;
    }

    private static void sendJson(OutputStream out, int code, String reason,
                                 String message) throws IOException {
        byte[] body = ("{\"error\":\"" + message + "\"}").getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(160);
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
                .append("Content-Type: application/json; charset=utf-8\r\n")
                .append("Content-Length: ").append(body.length).append("\r\n")
                .append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        closeQuietly(serverSocket);
        workers.shutdownNow();
        Thread thread = acceptThread;
        if (thread != null) {
            try {
                thread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            acceptThread = null;
        }
    }

    @Override
    public void close() {
        stop();
    }

    private static void closeQuietly(Closeable target) {
        if (target == null) {
            return;
        }
        try {
            target.close();
        } catch (Throwable ignored) {
        }
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) {
            return;
        }
        try {
            socket.close();
        } catch (Throwable ignored) {
        }
    }

    private static final class FailWindow {
        final long windowStart;
        int count = 1;

        FailWindow(long windowStart) {
            this.windowStart = windowStart;
        }
    }

    /** 逐行读取头部，累计字节数受上限约束，避免被超长头打爆内存。 */
    private static final class HeaderReader {
        private final InputStream in;
        private int consumed;

        HeaderReader(InputStream in) {
            this.in = in;
        }

        void resetBudget() {
            consumed = 0;
        }

        String readLine() throws IOException {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
            int b;
            while ((b = in.read()) != -1) {
                consumed++;
                if (consumed > MAX_HEADER_TOTAL_BYTES) {
                    throw new IOException("头部过大");
                }
                if (b == '\n') {
                    byte[] raw = buffer.toByteArray();
                    int length = raw.length;
                    if (length > 0 && raw[length - 1] == '\r') {
                        length--;
                    }
                    if (length > MAX_HEADER_LINE_BYTES) {
                        throw new IOException("头部单行过长");
                    }
                    return new String(raw, 0, length, StandardCharsets.ISO_8859_1);
                }
                buffer.write(b);
            }
            if (buffer.size() == 0) {
                return null;
            }
            return new String(buffer.toByteArray(), StandardCharsets.ISO_8859_1);
        }
    }
}
