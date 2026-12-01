package com.tunnel.cloudflared;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.view.animation.AlphaAnimation;
import android.view.animation.Animation;
import android.widget.ImageView;
import android.widget.TextView;

/** 启动页：淡入动画 + 作者信息，约 1.5 秒后进入主界面。 */
public class SplashActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_splash);

        // 版本号取自安装包实际版本，避免与 build.gradle 里的 versionName 脱节
        TextView tvVersion = findViewById(R.id.tvSplashVersion);
        if (tvVersion != null) {
            tvVersion.setText("v" + appVersionName());
        }

        // 图标淡入动画
        ImageView logo = findViewById(R.id.ivSplashLogo);
        Animation fadeIn = new AlphaAnimation(0.2f, 1.0f);
        fadeIn.setDuration(1200);
        fadeIn.setFillAfter(true);
        logo.startAnimation(fadeIn);

        // 1.5 秒后跳转主界面
        new Handler().postDelayed(() -> {
            Intent intent = new Intent(SplashActivity.this, MainActivity.class);
            startActivity(intent);
            finish();
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
        }, 1500);
    }

    /** 读取安装包的真实版本名（由 build.gradle 的 versionName 决定）。 */
    private String appVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }
}
