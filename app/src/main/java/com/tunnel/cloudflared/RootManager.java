package com.tunnel.cloudflared;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.InputStreamReader;

/**
 * Root 能力封装：检测 su 权限，并通过 su 执行 setprop / stop adbd / start adbd，
 * 让本机 adbd 监听 TCP 端口（默认 5555），供 cloudflared TCP 隧道转发。
 *
 * 所有命令都在调用方提供的后台线程执行，避免阻塞主线程；结果写入 TunnelManager 日志。
 */
public final class RootManager {

    private static final int DEFAULT_ADB_PORT = 5555;

    private RootManager() {
    }

    /**
     * 检测 su 是否可用。执行 {@code su -c 'id'}，若输出包含 uid=0 则认为已 root。
     */
    public static boolean isRootAvailable() {
        SuResult r = exec("id");
        return r.ok && r.output.contains("uid=0");
    }

    /**
     * 开启 adb over TCP。等价于：
     * <pre>
     * su
     * setprop service.adb.tcp.port 5555
     * stop adbd
     * start adbd
     * </pre>
     *
     * @param port TCP 端口，非法时回退到 5555
     */
    public static SuResult enableAdbTcp(int port) {
        int p = (port >= 1 && port <= 65535) ? port : DEFAULT_ADB_PORT;
        TunnelManager.log("Root: 正在开启 ADB TCP 端口 " + p + " …");
        SuResult r = exec(
                "setprop service.adb.tcp.port " + p,
                "stop adbd",
                "start adbd"
        );
        if (r.ok) {
            TunnelManager.log("Root: ADB TCP 开启命令执行成功");
        } else {
            TunnelManager.log("Root: ADB TCP 开启失败: " + r.output);
        }
        return r;
    }

    /**
     * 关闭 adb over TCP（恢复默认 USB 模式）。等价于：
     * <pre>
     * su
     * setprop service.adb.tcp.port ""
     * stop adbd
     * start adbd
     * </pre>
     */
    public static SuResult disableAdbTcp() {
        TunnelManager.log("Root: 正在关闭 ADB TCP …");
        SuResult r = exec(
                "setprop service.adb.tcp.port \"\"",
                "stop adbd",
                "start adbd"
        );
        if (r.ok) {
            TunnelManager.log("Root: ADB TCP 已关闭");
        } else {
            TunnelManager.log("Root: ADB TCP 关闭失败: " + r.output);
        }
        return r;
    }

    /** 读取当前 service.adb.tcp.port 属性值。 */
    public static String getAdbTcpPort() {
        SuResult r = exec("getprop service.adb.tcp.port");
        return r.ok ? r.output.trim() : "";
    }

    /** 探测本机 TCP 端口是否处于监听状态。 */
    public static boolean isPortOpen(int port, int timeoutMs) {
        java.net.Socket s = new java.net.Socket();
        try {
            s.connect(new java.net.InetSocketAddress("127.0.0.1", port), timeoutMs);
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 在 root shell 中顺序执行多条命令，合并 stdout/stderr。
     * 使用 {@code su} 交互式 shell 写命令，兼容性优于 {@code su -c}（部分 su 对 -c 支持不一）。
     */
    public static SuResult exec(String... commands) {
        if (commands == null || commands.length == 0) {
            return new SuResult(false, "无命令");
        }
        Process process = null;
        try {
            process = Runtime.getRuntime().exec(new String[]{"su"});
            DataOutputStream os = new DataOutputStream(process.getOutputStream());
            for (String cmd : commands) {
                os.writeBytes(cmd + "\n");
            }
            os.writeBytes("exit\n");
            os.flush();
            os.close();

            StringBuilder out = new StringBuilder();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()));
            String line;
            while ((line = reader.readLine()) != null) {
                out.append(line).append('\n');
            }
            int code = process.waitFor();
            // su 拒绝授权时进程通常快速退出且无输出，此处给出更明确的提示
            String text = out.toString().trim();
            boolean ok = (code == 0);
            if (!ok && text.isEmpty()) {
                text = "su 执行失败（可能未授权 root 或设备未 root，退出码 " + code + "）";
            }
            return new SuResult(ok, text);
        } catch (Throwable t) {
            return new SuResult(false, "执行异常: " + t);
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    public static final class SuResult {
        public final boolean ok;
        public final String output;

        SuResult(boolean ok, String output) {
            this.ok = ok;
            this.output = output == null ? "" : output;
        }
    }
}
