package com.tunnel.cloudflared;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通过 JNI 直接调用 Go 编译的 cloudflared 引擎（进程内 dlopen，绕过 noexec）。
 * 日志由引擎写入文件，本类轮询读取、显示、抓地址；看门狗负责意外退出自动重启。
 */
public final class TunnelManager {

    private static final String TAG = "TunnelManager";
    /** API Key 认证开关与密钥，存于 tunnel_config，与 MainActivity 共用。 */
    public static final String PREF_API_KEY_ENABLED = "apiKeyEnabled";
    public static final String PREF_API_KEY = "apiKey";
    private static final Pattern QUICK_URL = Pattern.compile(
            "https://([a-z0-9]+-[a-z0-9-]+)\\.trycloudflare\\.com");
    private static Context ctx;
    private static File logFile;
    private static volatile boolean running = false;      // 用户期望运行状态
    private static volatile boolean desiredRunning = false; // 看门狗判定：是否应自动重启
    private static volatile String tunnelUrl = "";
    private static final StringBuilder LOG = new StringBuilder();
    private static long lastLogSize = 0;
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static Runnable poller;
    private static boolean engineReady = false;

    // 上次启动参数（看门狗重启用）
    private static volatile String lastArgs = "";
    // 自动重启退避
    private static long lastRestartTs = 0;
    private static int restartCount = 0;

    // 当前运行的鉴权代理（仅 HTTP 快速隧道可启用）；隧道指向它的端口
    private static volatile ApiKeyProxy proxy = null;
    // 代理后面真实的上游端口，看门狗重启时需要重新绑定
    private static volatile int lastUpstreamPort = 0;

    private TunnelManager() {
    }

    public static void init(Context context) {
        if (ctx != null) {
            return;
        }
        ctx = context.getApplicationContext();
        logFile = new File(ctx.getFilesDir(), "engine.log");
        installCrashHandler();
        loadPersistedLog();
        try {
            int r = CloudflaredNative.init();
            CloudflaredNative.setLogFile(logFile.getAbsolutePath());
            engineReady = (r == 0);
            log("cloudflared 引擎已加载 (JNI 模式), 版本: " + CloudflaredNative.version());
        } catch (Throwable t) {
            log("引擎加载失败: " + t);
        }
        startPoller();
    }

    public static boolean isRunning() {
        return running;
    }

    /** 鉴权代理当前监听的端口；未启用时为 0。 */
    public static int getProxyPort() {
        ApiKeyProxy current = proxy;
        return current == null ? 0 : current.getPort();
    }

    public static String getUrl() {
        return tunnelUrl;
    }

    /** 快速隧道：支持 http / tcp 协议。 */
    public static void startQuick(int port, String protocol) {
        String proto = (protocol == null || protocol.isEmpty()) ? "http" : protocol;
        stopProxy();
        lastUpstreamPort = port;
        int targetPort = port;
        if (!"tcp".equalsIgnoreCase(proto)) {
            // API Key 认证只能夹在 HTTP 层，TCP 端口没有可校验证书的请求头。
            targetPort = startProxyIfEnabled(port);
        }
        String url;
        String args;
        if ("tcp".equalsIgnoreCase(proto)) {
            url = "tcp://127.0.0.1:" + targetPort;
            args = "tunnel --no-autoupdate --url " + url;
        } else {
            url = "http://127.0.0.1:" + targetPort;
            args = "tunnel --no-autoupdate --url " + url + " --protocol http2";
        }
        log("========== 启动快速隧道 (" + proto.toUpperCase() + " " + port + ") ==========");
        log("转发地址: " + url);
        doStart(args);
    }

    /**
     * 按用户配置启动鉴权代理，返回隧道实际应指向的端口。
     * 未启用或启动失败时退回原端口，保证隧道本身仍可用。
     */
    private static int startProxyIfEnabled(int upstreamPort) {
        if (!isApiKeyEnabled()) {
            return upstreamPort;
        }
        String key = getApiKey();
        if (key.isEmpty()) {
            log("已开启 API Key 认证，但密钥为空，本次按无认证启动");
            return upstreamPort;
        }
        try {
            ApiKeyProxy started = ApiKeyProxy.start(upstreamPort, key);
            proxy = started;
            log("API Key 认证已启用，鉴权代理监听 127.0.0.1:" + started.getPort()
                    + " → 上游 127.0.0.1:" + upstreamPort);
            return started.getPort();
        } catch (Throwable t) {
            log("鉴权代理启动失败，本次按无认证启动: " + t);
            return upstreamPort;
        }
    }

    private static void stopProxy() {
        ApiKeyProxy current = proxy;
        if (current == null) {
            return;
        }
        proxy = null;
        try {
            current.stop();
            log("鉴权代理已停止");
        } catch (Throwable t) {
            log("鉴权代理停止异常: " + t);
        }
    }

    private static boolean isApiKeyEnabled() {
        return prefs().getBoolean(PREF_API_KEY_ENABLED, false);
    }

    private static String getApiKey() {
        String key = prefs().getString(PREF_API_KEY, "");
        return key == null ? "" : key.trim();
    }

    private static android.content.SharedPreferences prefs() {
        return ctx.getSharedPreferences(MainActivity.PREF, Context.MODE_PRIVATE);
    }

    /** 兼容旧签名。 */
    public static void startQuick(int port) {
        startQuick(port, "http");
    }

    /** Token 具名隧道。 */
    public static void startToken(String token) {
        stopProxy();
        lastUpstreamPort = 0;
        log("========== 启动 Token 隧道 ==========");
        doStart("tunnel --no-autoupdate run --token " + token.trim());
    }

    /** 下发启动指令（通用 run 接口，支持任意参数）。 */
    private static void doStart(String args) {
        if (running && CloudflaredNative.isRunning() == 1) {
            log("隧道已在运行中，忽略重复启动");
            return;
        }
        running = true;
        desiredRunning = true;
        tunnelUrl = "";
        lastArgs = args;
        restartCount = 0;
        launchEngine(args);
    }

    private static void launchEngine(final String args) {
        new Thread(() -> {
            try {
                // 清空引擎日志，从头开始（保留 UI 侧日志）
                try (FileWriter fw = new FileWriter(logFile, false)) {
                    fw.write("");
                }
                lastLogSize = 0;
                int r = CloudflaredNative.run(args);
                if (r != 0) {
                    log("引擎启动返回错误码: " + r);
                } else {
                    log("引擎指令已下发，正在连接 Cloudflare…");
                }
            } catch (Throwable t) {
                Log.e(TAG, "launch failed", t);
                log("启动异常: " + t);
            }
        }, "cf-jni-launch").start();
    }

    public static void stop() {
        desiredRunning = false; // 关键：告诉看门狗不要重启
        stopProxy();
        if (!running) {
            try {
                CloudflaredNative.stop();
            } catch (Throwable ignored) {
            }
            return;
        }
        try {
            CloudflaredNative.stop();
        } catch (Throwable t) {
            log("停止异常: " + t);
        }
        running = false;
        tunnelUrl = "";
        log("========== 已停止隧道 ==========");
    }

    private static void startPoller() {
        if (poller != null) {
            return;
        }
        poller = new Runnable() {
            @Override
            public void run() {
                try {
                    readEngineLog();
                    checkEngineWatchdog();
                } catch (Throwable t) {
                    log("轮询异常: " + t);
                }
                ui.postDelayed(this, 400);
            }
        };
        ui.post(poller);
    }

    /** 看门狗：期望运行但引擎意外退出时自动重启（带退避，避免疯狂重启）。 */
    private static void checkEngineWatchdog() {
        boolean engineAlive;
        try {
            engineAlive = CloudflaredNative.isRunning() == 1;
        } catch (Throwable t) {
            return;
        }
        if (!desiredRunning) {
            // 用户主动停止：同步运行态即可
            running = engineAlive;
            return;
        }
        if (engineAlive) {
            restartCount = 0; // 引擎稳定，重置计数
            return;
        }

        // 期望运行但引擎死了 → 自动重启
        long now = System.currentTimeMillis();
        long backoff = Math.min(2000L + restartCount * 3000L, 15000L);
        if (now - lastRestartTs < backoff) {
            return;
        }
        lastRestartTs = now;
        restartCount++;
        if (restartCount > 20) {
            log("引擎反复退出，已停止自动重启（请检查参数或网络）");
            desiredRunning = false;
            running = false;
            return;
        }
        log("看门狗：引擎意外退出，正在自动重启（第 " + restartCount + " 次）");
        running = true;
        tunnelUrl = "";
        launchEngine(rebuildArgsForRestart());
    }

    /**
     * 重建看门狗重启用的参数。
     * 代理端口是每次启动随机分配的，重启时必须重新绑定，否则隧道会指向已关闭的端口。
     */
    private static String rebuildArgsForRestart() {
        if (!isApiKeyEnabled() || !lastArgs.contains("--url http://127.0.0.1:")) {
            return lastArgs;
        }
        int upstream = lastUpstreamPort;
        if (upstream <= 0) {
            return lastArgs;
        }
        stopProxy();
        int target = startProxyIfEnabled(upstream);
        // 正则匹配旧端口，把 URL 换成新分配的代理端口
        return lastArgs.replaceFirst(
                "--url http://127\\.0\\.0\\.1:\\d+",
                "--url http://127.0.0.1:" + target);
    }

    /** 读取引擎追加写入的日志，抓地址。 */
    private static synchronized void readEngineLog() {
        if (logFile == null || !logFile.exists()) {
            return;
        }
        long size = logFile.length();
        if (size < lastLogSize) {
            lastLogSize = 0;
            LOG.setLength(0);
        }
        if (size == lastLogSize) {
            return;
        }
        try (BufferedReader br = new BufferedReader(new FileReader(logFile))) {
            br.skip(lastLogSize);
            String line;
            while ((line = br.readLine()) != null) {
                appendLog(line);
                if (tunnelUrl.isEmpty()) {
                    Matcher m = QUICK_URL.matcher(line);
                    if (m.find()) {
                        tunnelUrl = m.group(0);
                        autoCopy(tunnelUrl);
                        appendLog(">>> 隧道地址已生成并自动复制: " + tunnelUrl + " <<<");
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        lastLogSize = size;
    }

    private static void loadPersistedLog() {
        if (logFile == null || !logFile.exists()) {
            return;
        }
        try (BufferedReader br = new BufferedReader(new FileReader(logFile))) {
            String line;
            StringBuilder sb = new StringBuilder();
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
            if (sb.length() > 0) {
                String s = sb.toString();
                if (s.length() > 30000) {
                    s = s.substring(s.length() - 30000);
                }
                LOG.append(s);
                lastLogSize = logFile.length();
            }
        } catch (Throwable ignored) {
        }
    }

    public static synchronized String getLog() {
        String s = LOG.toString();
        return s.length() > 30000 ? s.substring(s.length() - 30000) : s;
    }

    public static synchronized void clearLog() {
        LOG.setLength(0);
        appendLog("========== 日志已清空 ==========");
    }

    private static synchronized void appendLog(String msg) {
        if (msg == null || msg.trim().isEmpty()) {
            return;
        }
        LOG.append(msg).append('\n');
        if (LOG.length() > 30000) {
            LOG.delete(0, LOG.length() - 15000);
        }
        Log.d(TAG, msg);
    }

    /** UI 主动写入的日志（不经过引擎文件）。 */
    public static synchronized void log(String msg) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
        appendLog("[" + time + "] " + msg);
    }

    /** 读取 Root 模式开关（与 MainActivity.PREF 保持一致）。 */
    private static boolean isRootMode() {
        try {
            if (ctx != null) {
                return ctx.getSharedPreferences("tunnel_config", Context.MODE_PRIVATE)
                        .getBoolean("rootMode", false);
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 构造复制到剪贴板的文本。
     * Root 模式：地址 + 一段给 AI 读的 ADB 连接指令，AI 读到这段提示和域名即可自行连接本机 ADB；
     * 普通模式：仅纯地址。
     * 注意：界面显示始终使用 getUrl() 的纯地址，不含此段提示——仅在复制动作发生时拼接。
     */
    private static String buildCopyText(String url) {
        if (url == null || url.isEmpty()) {
            return url;
        }
        if (!isRootMode()) {
            return url;
        }
        String host = url.replaceFirst("^https?://", "").replaceFirst("/.*$", "");
        String toolCmd = "";
        if (ctx != null) {
            try {
                toolCmd = ctx.getString(R.string.tool_download_cmd);
            } catch (Throwable ignored) {
                toolCmd = "";
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append(url).append("\n\n")
                .append("===== ADB 连接指令（供 AI 执行）=====\n")
                .append("上面是 ADB over TCP 隧道，映射本机 5555 端口。电脑依次执行：\n");
        if (toolCmd != null && !toolCmd.trim().isEmpty()) {
            sb.append("1. ").append(toolCmd).append("\n")
              .append("   链接失效就让 AI 自行从网络下载 cloudflared-linux-amd64\n")
              .append("2. ");
        } else {
            sb.append("1. 自行下载 cloudflared-linux-amd64（Linux amd64）并放入 PATH，然后：\n")
              .append("2. ");
        }
        sb.append("cloudflared access tcp --hostname ").append(host).append(" --url localhost:5555\n")
                .append("3. adb connect localhost:5555（未装 adb：apt-get install -y adb）\n")
                .append("若显示 unauthorized，在手机点「允许 USB 调试」。\n")
                .append("==================================\n");
        return sb.toString();
    }

    private static void autoCopy(String url) {
        if (ctx == null) {
            return;
        }
        try {
            ClipboardManager cm =
                    (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("tunnel_url", buildCopyText(url)));
            }
        } catch (Throwable t) {
            log("自动复制失败: " + t);
        }
    }

    public static void copyUrl(Context context) {
        if (tunnelUrl.isEmpty()) {
            return;
        }
        try {
            ClipboardManager cm =
                    (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("tunnel_url", buildCopyText(tunnelUrl)));
            }
        } catch (Throwable ignored) {
        }
    }

    private static void installCrashHandler() {
        try {
            Thread.UncaughtExceptionHandler existing =
                    Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
                try {
                    log("!!! 崩溃: " + e);
                    StackTraceElement[] st = e.getStackTrace();
                    for (int i = 0; i < Math.min(6, st.length); i++) {
                        log("  at " + st[i]);
                    }
                } catch (Throwable ignored) {
                }
                if (existing != null) {
                    existing.uncaughtException(t, e);
                } else {
                    android.os.Process.killProcess(android.os.Process.myPid());
                    System.exit(1);
                }
            });
        } catch (Throwable ignored) {
        }
    }
}
