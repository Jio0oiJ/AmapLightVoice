package com.example.amaplightvoice;

import android.app.Activity;
import android.os.Bundle;

/**
 * 无界面启动器。
 *
 * Android 3.1+ 规定：处于 stopped 状态（被强行停止或安装后从未打开）的应用，
 * 其 ContentProvider / Service / Receiver 都不会被系统拉起，只有“显式启动 Activity”
 * 才能把它带出 stopped 状态。
 *
 * 本模块的 StatusProvider 依赖模块进程存活；高德冷启动时若模块仍是 stopped，
 * readConfig() 的 query 会失败，配置读不到。让高德 hook 显式启动本 Activity，
 * 进程即被唤醒、provider 恢复可用，随后立即 finish()，用户看不到任何界面。
 */
public final class BootstrapActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        finish();
    }
}
