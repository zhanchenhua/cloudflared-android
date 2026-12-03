package com.tunnel.cloudflared;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ProgressBar;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 隧道控制台：唯一父页面。
 * 状态机（精简为两个控件）：
 *   Root 开关  —— 只切换配置（锁定 5555/tcp，显示一行状态），不产生独立按钮；
 *   主按钮    —— 统一驱动「启动/停止隧道」。Root 开启时，启动流程内部先 su 开启
 *                ADB TCP 5555 再建隧道；停止流程内部联动关闭 ADB TCP。
 */
public class MainActivity extends Activity {

    public static final String PREF = "tunnel_config";

    private EditText etPort;
    private EditText etToken;
    private Spinner spinnerProtocol;
    private RadioGroup radioMode;
    private Switch cbRootMode;
    private TextView tvRootInfo;
    private Switch cbApiKey;
    private EditText etApiKey;
    private View apiKeyPanel;
    private TextView tvApiKeyInfo;
    private TextView btnGenApiKey;
    private View quickPanel;
    private View tokenPanel;
    private View btnStartWrap;
    private TextView tvBtnStartText;
    private ProgressBar procStart;
    private TextView tvStatus;
    private TextView tvLog;
    private TextView tvLogLabel;
    private TextView tvUrlBox;
    private TextView tvUrlHint;
    private ImageButton btnCopyUrl;
    private ImageButton btnHelp;
    private ScrollView svLog;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Runnable poller;
    private boolean userAtLogBottom = true;
    /** 按钮内部 Loading：菊花 + "正在处理…"，替代悬浮提示框。 */
    private volatile boolean buttonBusy = false;
    private Runnable busyReset;
    /** Root 状态文字：true 表示正处于过程态（检测/开启/关闭/错误），此时不被 refreshUi 覆盖。 */
    private volatile boolean rootTransient = false;
    /** 防重复：同一次 VPN 开启状态只提示一次，关闭后可再次提示。 */
    private boolean vpnDialogShown = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        TunnelManager.init(this);

        etPort = findViewById(R.id.etPort);
        etToken = findViewById(R.id.etToken);
        spinnerProtocol = findViewById(R.id.spinnerProtocol);
        radioMode = findViewById(R.id.radioMode);
        cbRootMode = findViewById(R.id.cbRootMode);
        tvRootInfo = findViewById(R.id.tvRootInfo);
        cbApiKey = findViewById(R.id.cbApiKey);
        etApiKey = findViewById(R.id.etApiKey);
        apiKeyPanel = findViewById(R.id.apiKeyPanel);
        tvApiKeyInfo = findViewById(R.id.tvApiKeyInfo);
        btnGenApiKey = findViewById(R.id.btnGenApiKey);
        quickPanel = findViewById(R.id.quickPanel);
        tokenPanel = findViewById(R.id.tokenPanel);
        btnStartWrap = findViewById(R.id.btnStartWrap);
        tvBtnStartText = findViewById(R.id.tvBtnStartText);
        procStart = findViewById(R.id.procStart);
        tvStatus = findViewById(R.id.tvStatus);
        tvLog = findViewById(R.id.tvLog);
        tvLogLabel = findViewById(R.id.tvLogLabel);
        tvUrlBox = findViewById(R.id.tvUrlBox);
        tvUrlHint = findViewById(R.id.tvUrlHint);
        btnCopyUrl = findViewById(R.id.btnCopyUrl);
        btnHelp = findViewById(R.id.btnHelp);
        svLog = findViewById(R.id.svLog);

        svLog.post(() -> svLog.setOnTouchListener((v, event) -> {
            ui.postDelayed(() -> {
                int max = svLog.getChildAt(0) == null ? 0
                        : svLog.getChildAt(0).getHeight() - svLog.getHeight();
                userAtLogBottom = max <= 0 || svLog.getScrollY() >= max - 40;
            }, 60);
            return false;
        }));

        radioMode.setOnCheckedChangeListener((group, checkedId) -> {
            boolean tokenMode = checkedId == R.id.rbToken;
            tokenPanel.setVisibility(tokenMode ? View.VISIBLE : View.GONE);
            quickPanel.setVisibility(tokenMode ? View.GONE : View.VISIBLE);
            // Token 隧道走 Cloudflare 侧的 Access，App 内代理不参与，直接隐藏入口。
            findViewById(R.id.ivApiKey).setVisibility(tokenMode ? View.GONE : View.VISIBLE);
            findViewById(R.id.tvApiKeyLabel).setVisibility(tokenMode ? View.GONE : View.VISIBLE);
            cbApiKey.setVisibility(tokenMode ? View.GONE : View.VISIBLE);
            if (tokenMode) {
                apiKeyPanel.setVisibility(View.GONE);
            } else {
                applyApiKeyUi(cbApiKey.isChecked());
            }
        });

        cbApiKey.setOnCheckedChangeListener((buttonView, isChecked) -> {
            applyApiKeyUi(isChecked);
            getSharedPreferences(PREF, MODE_PRIVATE).edit()
                    .putBoolean(TunnelManager.PREF_API_KEY_ENABLED, isChecked).apply();
            if (isChecked && etApiKey.getText().toString().trim().isEmpty()) {
                etApiKey.setText(generateApiKey());
            }
        });

        etApiKey.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {
                getSharedPreferences(PREF, MODE_PRIVATE).edit()
                        .putString(TunnelManager.PREF_API_KEY, s.toString().trim()).apply();
            }
        });

        btnGenApiKey.setOnClickListener(v -> etApiKey.setText(generateApiKey()));

        // Root 开关：仅切换配置与状态提示，不再生成任何独立按钮
        cbRootMode.setOnCheckedChangeListener((CompoundButton buttonView, boolean isChecked) -> {
            applyRootModeUi(isChecked);
            getSharedPreferences(PREF, MODE_PRIVATE).edit()
                    .putBoolean("rootMode", isChecked).apply();
            if (isChecked && !TunnelManager.isRunning()) {
                tvRootInfo.setVisibility(View.VISIBLE);
                checkRootStatus();
            } else if (!isChecked) {
                tvRootInfo.setVisibility(View.GONE);
            }
        });

        btnStartWrap.setOnClickListener(v -> onStartClicked());
        btnCopyUrl.setOnClickListener(v -> copyUrlIfReady());
        tvUrlBox.setOnClickListener(v -> copyUrlIfReady());
        tvLogLabel.setOnClickListener(v -> copyAllLog());
        btnHelp.setOnClickListener(v -> showHelpDialog());

        requestNotificationPermissionIfNeeded();
        loadConfig();

        poller = new Runnable() {
            @Override
            public void run() {
                try {
                    refreshUi();
                } catch (Throwable t) {
                    TunnelManager.log("界面刷新异常: " + t);
                }
                ui.postDelayed(this, 400);
            }
        };
        ui.post(poller);

        watchVpnState();
    }

    /**
     * 监听系统 VPN 状态：检测到有 VPN 处于活动状态时弹窗提醒。
     *
     * 判定依据是当前网络具备 TRANSPORT_VPN 能力——这正是系统「网络和互联网 › VPN」
     * 里那条常驻 VPN 网络的实际表现，能同时覆盖系统 VPN 与第三方 VPN 应用建立的隧道。
     */
    private void watchVpnState() {
        ConnectivityManager cm =
                (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        ui.post(() -> evaluateVpn(cm));
        cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                ui.post(() -> evaluateVpn(cm));
            }

            @Override
            public void onLost(Network network) {
                ui.post(() -> evaluateVpn(cm));
            }
        });
    }

    /** 读取当前网络是否走 VPN；状态变化时按需弹窗。 */
    private void evaluateVpn(ConnectivityManager cm) {
        boolean vpnOn = isVpnActive(cm);
        if (vpnOn && !vpnDialogShown) {
            vpnDialogShown = true;
            showVpnWarningDialog();
        } else if (!vpnOn) {
            vpnDialogShown = false;
        }
    }

    private boolean isVpnActive(ConnectivityManager cm) {
        Network active = cm.getActiveNetwork();
        if (active != null) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(active);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                return true;
            }
        }
        // 兜底：遍历所有网络，避免活动网络不是 VPN 时漏判（如 VPN 仅代理部分流量）
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(n);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                return true;
            }
        }
        return false;
    }

    /** VPN 开启提示：单个「确认」按钮，点击关闭。 */
    private void showVpnWarningDialog() {
        if (isFinishing()) return;
        new AlertDialog.Builder(this)
                .setTitle("提示")
                .setMessage("检测到VPN已开启，建议关闭VPN后再启用。")
                .setPositiveButton("确认", (dialog, which) -> dialog.dismiss())
                .setCancelable(true)
                .show();
    }

    /** 按钮内部显示"正在处理…"+菊花，delayMs 后恢复。 */
    private void showButtonBusy(long delayMs) {
        buttonBusy = true;
        procStart.setVisibility(View.VISIBLE);
        tvBtnStartText.setText("正在处理…");
        tvBtnStartText.setTextColor(0xFFFFFFFF);
        btnStartWrap.setBackgroundResource(R.drawable.bg_btn_primary);
        btnStartWrap.setEnabled(false);
        if (busyReset != null) ui.removeCallbacks(busyReset);
        busyReset = () -> {
            clearButtonBusy();
            refreshUi();
        };
        ui.postDelayed(busyReset, delayMs);
    }

    /** 普通启动/停止：1.2 秒处理态。 */
    private void showButtonBusy() {
        showButtonBusy(1200);
    }

    private void clearButtonBusy() {
        if (busyReset != null) ui.removeCallbacks(busyReset);
        buttonBusy = false;
        procStart.setVisibility(View.GONE);
    }

    private void copyUrlIfReady() {
        if (!TunnelManager.getUrl().isEmpty()) {
            TunnelManager.copyUrl(this);
            boolean rootMode = getSharedPreferences(PREF, MODE_PRIVATE)
                    .getBoolean("rootMode", false);
            Toast.makeText(this, rootMode ? "地址与 ADB 连接指令已复制，可直接发给 AI"
                    : "地址已复制", Toast.LENGTH_SHORT).show();
        }
    }

    private void showHelpDialog() {
        String info = "Cloudflare Tunnel\n\n"
                + "免费 · 匿名 · 高效\n\n"
                + "快速隧道：把本机端口通过 Cloudflare 暴露到公网，无需账号。\n\n"
                + "Token 隧道：使用 Zero Trust 控制台的具名隧道。\n\n"
                + "Root 模式：需设备已 root（Magisk/KernelSU）。开启后点「启动隧道」即自动 su 开启 adb over TCP 5555 并建立 TCP 隧道；点「停止隧道」会联动关闭 ADB TCP。\n\n"
                + "云端连接 ADB：从码云（Gitee）下载 Linux 工具后依次执行：\n"
                + "curl -fL -o /usr/local/bin/cloudflared \"https://gitee.com/ftop/cloudflared-android/releases/download/v2.6.4/cloudflared-linux-amd64\" && chmod +x /usr/local/bin/cloudflared\n"
                + "cloudflared access tcp --hostname 隧道地址 --url localhost:5555\n"
                + "adb connect localhost:5555（未装 adb：apt-get install -y adb）\n\n"
                + "作者抖音：ftop学长\n"
                + "基于 cloudflared 开源项目";
        new AlertDialog.Builder(this)
                .setTitle("帮助与关于")
                .setMessage(info)
                .setPositiveButton("知道了", null)
                .show();
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(
                            new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 2001);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void copyAllLog() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("tunnel_log", TunnelManager.getLog()));
                Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(poller);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        moveTaskToBack(true);
    }

    private void checkRootStatus() {
        rootTransient = true;
        tvRootInfo.setText("正在检测 root 权限…");
        new Thread(() -> {
            final boolean hasRoot = RootManager.isRootAvailable();
            ui.post(() -> {
                if (!hasRoot) {
                    // 错误态：保持 transient，不让轮询覆盖这条关键提示
                    tvRootInfo.setText("未检测到 root，su 不可用");
                } else {
                    // 检测通过：交回轮询，由运行状态统一渲染稳定文案
                    rootTransient = false;
                }
            });
        }, "root-detect").start();
    }

    /** 认证面板随开关显隐，并提示什么协议下会生效。 */
    private void applyApiKeyUi(boolean enabled) {
        apiKeyPanel.setVisibility(enabled ? View.VISIBLE : View.GONE);
        if (!enabled) {
            return;
        }
        String protocol = spinnerProtocol.getSelectedItem() == null
                ? "http" : spinnerProtocol.getSelectedItem().toString().toLowerCase();
        tvApiKeyInfo.setText("客户端需在请求头带上 X-API-Key 或 Authorization: Bearer。"
                + ("tcp".equals(protocol) ? "当前为 TCP 协议，认证不会生效。" : ""));
    }

    /** 生成 32 位十六进制密钥，避开易混淆字符的问题不涉及十六进制。 */
    private String generateApiKey() {
        byte[] raw = new byte[16];
        new java.security.SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : raw) {
            sb.append(String.format(java.util.Locale.ROOT, "%02x", b));
        }
        return sb.toString();
    }

    private void applyRootModeUi(boolean rootMode) {
        etPort.setEnabled(!rootMode);
        spinnerProtocol.setEnabled(!rootMode);
        if (rootMode) {
            etPort.setText("5555");
            tvRootInfo.setVisibility(View.VISIBLE);
            String[] arr = getResources().getStringArray(R.array.protocols);
            for (int i = 0; i < arr.length; i++) {
                if ("tcp".equalsIgnoreCase(arr[i])) {
                    spinnerProtocol.setSelection(i);
                    break;
                }
            }
        }
    }

    /**
     * 唯一主按钮：启动 / 停止。
     * Root 模式开启时，启动流程内部完成「su 开启 ADB TCP 5555 → 校验端口 → 建立 TCP 隧道」；
     * 停止流程内部联动关闭 ADB TCP，实现单一入口、无冗余按钮。
     */
    private void onStartClicked() {
        if (buttonBusy) return;
        boolean running = TunnelManager.isRunning();
        Intent svc = new Intent(this, TunnelService.class);

        if (running) {
            showButtonBusy();
            stopService(svc);
            svc.setAction(TunnelService.ACTION_STOP);
            startService(svc);
            TunnelManager.stop();
            // 联动关闭 ADB TCP（仅 Root 模式），后台执行不阻塞 UI
            if (cbRootMode.isChecked()) {
                tvRootInfo.setVisibility(View.VISIBLE);
                rootTransient = true;
                tvRootInfo.setText("正在关闭 ADB TCP …");
                new Thread(() -> {
                    RootManager.disableAdbTcp();
                    ui.post(() -> {
                        rootTransient = false; // 交回轮询渲染稳定文案，避免与开关状态冲突
                        checkRootStatus();
                    });
                }, "adb-tcp-disable").start();
            }
            return;
        }

        SharedPreferences.Editor ed = getSharedPreferences(PREF, MODE_PRIVATE).edit();

        if (radioMode.getCheckedRadioButtonId() == R.id.rbToken) {
            String token = etToken.getText().toString().trim();
            if (token.isEmpty()) {
                Toast.makeText(this, "请先填写 Tunnel Token", Toast.LENGTH_SHORT).show();
                return;
            }
            ed.putString("mode", "token").putString("token", token).apply();
            svc.setAction(TunnelService.ACTION_START_TOKEN);
            svc.putExtra(TunnelService.EXTRA_TOKEN, token);
            showButtonBusy();
            startTunnelService(svc);
            TunnelManager.log("===== 用户点击启动（Token 隧道）=====");
            return;
        }

        // Root 模式：把 ADB 开启逻辑合并进主按钮
        if (cbRootMode.isChecked()) {
            if (cbApiKey.isChecked()) {
                TunnelManager.log("Root 模式走 TCP 隧道，API Key 认证不参与");
            }
            startRootTunnel();
            return;
        }

        String portText = etPort.getText().toString().trim();
        int port;
        try {
            port = Integer.parseInt(portText);
        } catch (NumberFormatException e) {
            Toast.makeText(this, "请输入有效的端口号", Toast.LENGTH_SHORT).show();
            return;
        }
        if (port < 1 || port > 65535) {
            Toast.makeText(this, "端口范围应为 1-65535", Toast.LENGTH_SHORT).show();
            return;
        }
        if (cbApiKey.isChecked()) {
            String apiKey = etApiKey.getText().toString().trim();
            if (apiKey.isEmpty()) {
                Toast.makeText(this, "请填写或生成 API Key", Toast.LENGTH_SHORT).show();
                return;
            }
            if ("tcp".equals(spinnerProtocol.getSelectedItem().toString().toLowerCase())) {
                Toast.makeText(this, "TCP 模式不支持 API Key 认证，请改用 HTTP",
                        Toast.LENGTH_LONG).show();
                return;
            }
        }
        String protocol = spinnerProtocol.getSelectedItem().toString().toLowerCase();
        ed.putString("mode", "quick")
                .putString("port", portText)
                .putString("protocol", protocol)
                .putBoolean("rootMode", false)
                .apply();
        svc.setAction(TunnelService.ACTION_START_QUICK);
        svc.putExtra(TunnelService.EXTRA_PORT, port);
        svc.putExtra(TunnelService.EXTRA_PROTOCOL, protocol);
        showButtonBusy();
        startTunnelService(svc);
        TunnelManager.log("===== 用户点击启动（快速隧道）=====");
    }

    /** Root 一键流程：主按钮内部完成 su → ADB TCP 5555 → TCP 隧道。 */
    private void startRootTunnel() {
        showButtonBusy(6000); // su 授权 + adbd 重启较慢，给足处理态，结束由 clearButtonBusy 收敛
        tvRootInfo.setVisibility(View.VISIBLE);
        rootTransient = true;
        tvRootInfo.setText("正在开启 ADB TCP 5555…");

        getSharedPreferences(PREF, MODE_PRIVATE).edit()
                .putString("mode", "quick")
                .putString("port", "5555")
                .putString("protocol", "tcp")
                .putBoolean("rootMode", true)
                .apply();

        new Thread(() -> {
            final boolean hasRoot = RootManager.isRootAvailable();
            RootManager.SuResult enable = new RootManager.SuResult(false, "");
            boolean portOpen = false;
            if (hasRoot) {
                enable = RootManager.enableAdbTcp(5555);
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException ignored) {
                }
                portOpen = RootManager.isPortOpen(5555, 2000);
            }
            final boolean rootOk = hasRoot;
            final boolean portOk = portOpen;
            final RootManager.SuResult result = enable;

            ui.post(() -> {
                clearButtonBusy();
                if (!rootOk) {
                    tvRootInfo.setText("未检测到 root，su 不可用");
                    Toast.makeText(this, "未检测到 root 权限，请先 root 设备", Toast.LENGTH_LONG).show();
                    refreshUi();
                    return;
                }
                if (!result.ok) {
                    tvRootInfo.setText("ADB TCP 开启失败");
                    Toast.makeText(this, "ADB TCP 开启失败：" + result.output, Toast.LENGTH_LONG).show();
                    refreshUi();
                    return;
                }
                if (!portOk) {
                    tvRootInfo.setText("命令已执行，但 5555 端口未监听");
                    Toast.makeText(this, "5555 端口未监听，请检查 adbd", Toast.LENGTH_LONG).show();
                    refreshUi();
                    return;
                }
                rootTransient = false; // 成功：交回轮询渲染稳定文案
                tvRootInfo.setText("ADB TCP 5555 已开启 ✓");
                Intent svc = new Intent(this, TunnelService.class);
                svc.setAction(TunnelService.ACTION_START_QUICK);
                svc.putExtra(TunnelService.EXTRA_PORT, 5555);
                svc.putExtra(TunnelService.EXTRA_PROTOCOL, "tcp");
                startTunnelService(svc);
                TunnelManager.log("===== Root 一键连接：ADB TCP 5555 → Cloudflare TCP 隧道 =====");
                Toast.makeText(this, "ADB TCP 已开启，正在连接 Cloudflare", Toast.LENGTH_SHORT).show();
                refreshUi();
            });
        }, "root-tunnel-start").start();
    }

    private void startTunnelService(Intent svc) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
        } catch (Throwable t) {
            TunnelManager.log("启动服务失败: " + t);
            String action = svc.getAction();
            if (TunnelService.ACTION_START_TOKEN.equals(action)) {
                TunnelManager.startToken(svc.getStringExtra(TunnelService.EXTRA_TOKEN));
            } else {
                TunnelManager.startQuick(svc.getIntExtra(TunnelService.EXTRA_PORT, 8080),
                        svc.getStringExtra(TunnelService.EXTRA_PROTOCOL));
            }
        }
    }

    private void refreshUi() {
        boolean running = TunnelManager.isRunning();
        String url = TunnelManager.getUrl();
        boolean serviceOn = isServiceRunning();

        // 胶囊按钮：默认 / 加载（连接中禁用）/ 停止。busy 期间交由 showButtonBusy 接管。
        if (!buttonBusy) {
            procStart.setVisibility(View.GONE);
            if (running && url.isEmpty()) {
                tvBtnStartText.setText("连接中…");
                tvBtnStartText.setTextColor(0xFFFFFFFF);
                btnStartWrap.setBackgroundResource(R.drawable.bg_btn_primary);
                btnStartWrap.setEnabled(false);
            } else if (running) {
                tvBtnStartText.setText("停止隧道");
                tvBtnStartText.setTextColor(getResources().getColor(R.color.text_secondary));
                btnStartWrap.setBackgroundResource(R.drawable.bg_btn_stop);
                btnStartWrap.setEnabled(true);
            } else {
                tvBtnStartText.setText("启动隧道");
                tvBtnStartText.setTextColor(0xFFFFFFFF);
                btnStartWrap.setBackgroundResource(R.drawable.bg_btn_primary);
                btnStartWrap.setEnabled(true);
            }
        }

        // 地址区：空态 / 已生成（状态文字统一深灰，不用亮橙）
        if (!url.isEmpty()) {
            tvUrlBox.setText(url);
            tvUrlHint.setText("点击左侧地址或右侧图标可复制");
        } else {
            tvUrlBox.setText(running ? "正在获取地址…" : "等待生成");
            tvUrlHint.setText("地址生成后自动复制");
        }
        tvUrlBox.setTextColor(getResources().getColor(R.color.text_primary));

        // 状态：未运行 / 连接中 / 运行中，配状态图标
        String statusText;
        int statusIcon;
        if (!running) {
            statusText = "未运行";
            statusIcon = R.drawable.ic_idle;
        } else if (url.isEmpty()) {
            statusText = "连接中…" + (serviceOn ? " · 后台服务在线" : "");
            statusIcon = R.drawable.ic_hourglass;
        } else {
            statusText = "运行中" + (serviceOn ? " · 后台服务在线" : " · 后台服务未启动");
            statusIcon = R.drawable.ic_check_circle;
        }
        tvStatus.setText(statusText);
        tvStatus.setCompoundDrawablesWithIntrinsicBounds(statusIcon, 0, 0, 0);

        // Root 状态稳定文案：由开关 + 运行状态统一渲染，避免与开关状态冲突的残留文案。
        // 过程态（检测/开启/关闭/错误）由 rootTransient 保护，不被此处覆盖。
        boolean rootModeOn = cbRootMode.isChecked();
        if (!rootModeOn) {
            tvRootInfo.setVisibility(View.GONE);
        } else if (!rootTransient) {
            tvRootInfo.setVisibility(View.VISIBLE);
            if (running && !url.isEmpty()) {
                tvRootInfo.setText("ADB TCP 5555 已开启 · 隧道运行中");
            } else if (running) {
                tvRootInfo.setText("ADB TCP 5555 已开启 · 正在连接…");
            } else {
                tvRootInfo.setText("将自动开启 ADB TCP 5555 并建立隧道");
            }
        } else {
            tvRootInfo.setVisibility(View.VISIBLE);
        }

        String log = TunnelManager.getLog();
        if (log == null || log.trim().isEmpty()) {
            if (!"暂无日志".contentEquals(tvLog.getText())) {
                tvLog.setText("暂无日志");
            }
        } else if (!log.contentEquals(tvLog.getText())) {
            tvLog.setText(log);
            if (userAtLogBottom) {
                ui.post(() -> svLog.post(() -> svLog.fullScroll(ScrollView.FOCUS_DOWN)));
            }
        }
    }

    private boolean isServiceRunning() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            for (ActivityManager.RunningServiceInfo info : am.getRunningServices(Integer.MAX_VALUE)) {
                if (TunnelService.class.getName().equals(info.service.getClassName())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void loadConfig() {
        SharedPreferences p = getSharedPreferences(PREF, MODE_PRIVATE);
        boolean apiKeyEnabled = p.getBoolean(TunnelManager.PREF_API_KEY_ENABLED, false);
        cbApiKey.setChecked(apiKeyEnabled);
        etApiKey.setText(p.getString(TunnelManager.PREF_API_KEY, ""));
        applyApiKeyUi(apiKeyEnabled);
        String mode = p.getString("mode", "quick");
        if ("token".equals(mode)) {
            radioMode.check(R.id.rbToken);
            etToken.setText(p.getString("token", ""));
        } else {
            radioMode.check(R.id.rbQuick);
            boolean rootMode = p.getBoolean("rootMode", false);
            cbRootMode.setChecked(rootMode);
            applyRootModeUi(rootMode);
            if (rootMode) {
                tvRootInfo.setVisibility(View.VISIBLE);
                checkRootStatus();
            } else {
                etPort.setText(p.getString("port", "8080"));
                String proto = p.getString("protocol", "http");
                String[] arr = getResources().getStringArray(R.array.protocols);
                for (int i = 0; i < arr.length; i++) {
                    if (arr[i].equalsIgnoreCase(proto)) {
                        spinnerProtocol.setSelection(i);
                        break;
                    }
                }
            }
        }
    }
}
