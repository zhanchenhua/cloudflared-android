package com.tunnel.cloudflared;

/**
 * JNI 桥接：直接调用由 Go 源码 (c-shared) 编译出的 cloudflared 引擎。
 * 隧道运行在 App 进程内，通过 dlopen 加载 .so（不经过 execve），
 * 因此彻底绕开了 Android filesDir 的 noexec 执行限制。
 */
public final class CloudflaredNative {

    static {
        System.loadLibrary("cloudflared");
    }

    /** 返回引擎版本字符串。 */
    public static native String version();

    /** 初始化引擎（幂等）。返回 0 成功。 */
    public static native int init();

    /**
     * 指定日志输出文件。cloudflared 所有日志会写入该文件，
     * Java 层轮询读取即可实时显示并抓取隧道地址。
     * 返回 0 成功。
     */
    public static native int setLogFile(String path);

    /** 以自定义参数启动隧道（异步）。返回 0 表示已提交启动。 */
    public static native int run(String args);

    /** 启动快速隧道，绑定本机指定端口。返回 0 成功。 */
    public static native int startQuick(int port);

    /** 使用 Token 启动具名隧道。返回 0 成功。 */
    public static native int startToken(String token);

    /** 停止隧道。返回 0 成功。 */
    public static native int stop();

    /** 引擎是否正在运行：1 是 / 0 否。 */
    public static native int isRunning();

    private CloudflaredNative() {
    }
}
