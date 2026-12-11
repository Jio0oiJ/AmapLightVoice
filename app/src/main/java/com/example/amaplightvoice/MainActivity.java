package com.example.amaplightvoice;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public final class MainActivity extends Activity {

    private static final int BG = 0xFFF4F7FB;
    private static final int CARD = 0xFFFFFFFF;
    private static final int PRIMARY = 0xFF2563EB;
    private static final int ACCENT = 0xFF0EA5E9;
    private static final int DANGER = 0xFFEF4444;
    private static final int GREEN = 0xFF16A34A;
    private static final int AMBER = 0xFFD97706;
    private static final int TEXT = 0xFF1F2937;
    private static final int MUTED = 0xFF6B7280;
    private static final int LINE = 0xFFE5E7EB;
    private static final int STATUS_BAR = 0xFF111827;

    private TextView vModule, vRefresh, vMode, vOffset, vVoice, vSpeak, vMedia, vGps;
    private TextView countdownView;
    private TextView flowNameView;
    private TextView flowSourceView, flowUpdateView;
    private TextView modeView;
    private final Handler handler = new Handler();
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            renderStatus();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(STATUS_BAR);

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setBackgroundColor(BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        // 系统状态栏（时间/信号/电量）占据顶部，必须留出高度，否则标题卡被状态栏覆盖
        int statusBarH = 0;
        int resId = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (resId > 0) statusBarH = getResources().getDimensionPixelSize(resId);
        root.setPadding(dp(16), dp(16) + statusBarH, dp(16), dp(16));
        sv.addView(root, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(sv);

        // 顶部渐变头图
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackground(gradient(PRIMARY, ACCENT, 18));
        header.setPadding(dp(18), dp(18), dp(18), dp(18));
        root.addView(header, lp());
        TextView appName = text("高德红绿灯语音提醒", 20, Color.WHITE, true);
        header.addView(appName, lp());
        TextView appSub = text(appVersion() + " · 红灯剩 5 秒播报 · 数据超时 5 秒显示 -", 12,
                0xFFE0F2FE, false);
        appSub.setPadding(0, dp(4), 0, 0);
        header.addView(appSub, lp());

        root.addView(spacer(12));

        // 状态卡片：真两列，避免空格拼接在非等宽字体下错位
        LinearLayout statusCard = card();
        root.addView(statusCard, lp());
        statusCard.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout colLeft = new LinearLayout(this);
        colLeft.setOrientation(LinearLayout.VERTICAL);
        LinearLayout colRight = new LinearLayout(this);
        colRight.setOrientation(LinearLayout.VERTICAL);
        statusCard.addView(colLeft, col(0.55f));
        statusCard.addView(colRight, col(0.45f));

        vModule = statusLine(); colLeft.addView(vModule, lp());
        vMode = statusLine(); colLeft.addView(vMode, lp());
        vVoice = statusLine(); colLeft.addView(vVoice, lp());
        vMedia = statusLine(); colLeft.addView(vMedia, lp());
        vGps = statusLine(); colLeft.addView(vGps, lp());

        vRefresh = statusLine(); colRight.addView(vRefresh, lp());
        vOffset = statusLine(); colRight.addView(vOffset, lp());
        vSpeak = statusLine(); colRight.addView(vSpeak, lp());

        root.addView(spacer(12));

        // 操作按钮
        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(buttons, lp());
        buttons.addView(actionButton("数据流管理", PRIMARY, v ->
                startActivity(new android.content.Intent(this, StreamsActivity.class))));
        buttons.addView(actionButton("测试播报", ACCENT, v -> playTest()));
        buttons.addView(actionButton("清除统计", 0xFF64748B, v -> {
            getContentResolver().delete(StatusProvider.STATUS_URI, null, null);
            renderStatus();
        }));

        root.addView(spacer(16));

        // 当前播报流卡片
        LinearLayout dataCard = card();
        dataCard.setPadding(dp(18), dp(18), dp(18), dp(18));
        root.addView(dataCard, lp());

        TextView section = text("当前播报数据流  ·  每秒刷新", 12, MUTED, true);
        dataCard.addView(section, lp());

        countdownView = text("-- 秒", 40, PRIMARY, true);
        countdownView.setPadding(0, dp(8), 0, dp(2));
        dataCard.addView(countdownView, lp());

        flowNameView = text("等待红绿灯数据", 15, TEXT, true);
        dataCard.addView(flowNameView, lp());

        LinearLayout flowMeta = new LinearLayout(this);
        flowMeta.setOrientation(LinearLayout.HORIZONTAL);
        flowMeta.setPadding(0, dp(4), 0, 0);
        flowSourceView = text("开始导航后显示播报所用流", 13, MUTED, false);
        flowUpdateView = text("", 13, MUTED, false);
        flowMeta.addView(flowSourceView, col(0.62f));
        flowMeta.addView(flowUpdateView, col(0.38f));
        dataCard.addView(flowMeta, lp());

        View divider = new View(this);
        divider.setBackgroundColor(LINE);
        dataCard.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1));
        ((LinearLayout.LayoutParams) divider.getLayoutParams()).topMargin = dp(14);
        ((LinearLayout.LayoutParams) divider.getLayoutParams()).bottomMargin = dp(12);

        modeView = text("● 自动检测中", 13, 0xFF059669, true);
        dataCard.addView(modeView, lp());

        TextView hint = text("红灯剩余 5 秒播放一次语音；读数校正请到「数据流管理」页调整。",
                12, MUTED, false);
        hint.setPadding(0, dp(12), 0, 0);
        root.addView(hint, lp());

        renderStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(ticker);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(ticker);
    }

    private void renderStatus() {
        String install = "?", speak = "0", tick = "";
        try (Cursor c = getContentResolver().query(StatusProvider.STATUS_URI,
                null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                install = val(c, "install", "?");
                speak = val(c, "speak", "0");
                tick = val(c, "tick", "");
            }
        } catch (Throwable ignored) {
        }

        String catalog = "";
        try (Cursor c = getContentResolver().query(StatusProvider.STREAMS_URI,
                null, null, null, null)) {
            if (c != null && c.moveToFirst()) catalog = val(c, "catalog", "");
        } catch (Throwable ignored) {
        }

        String voiceMode = "ding";
        boolean cfgGpsGate = false;
        int cfgGpsLimit = 3;
        try (Cursor c = getContentResolver().query(StatusProvider.CONFIG_URI,
                null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                voiceMode = val(c, "voiceMode", "ding");
                if (voiceMode.length() == 0) voiceMode = "ding";
                cfgGpsGate = "1".equals(val(c, "gpsSpeedGate", "0"));
                try { cfgGpsLimit = Integer.parseInt(val(c, "gpsSpeedLimitKmh", "3")); }
                catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) {
        }

        JSONObject sys = null;
        JSONObject chosen = null;
        int activeType = -1;
        try {
            JSONArray arr = new JSONArray(catalog);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                if (o.optInt("type", -1) == -1) {
                    sys = o;
                    continue;
                }
                if (!o.optBoolean("light") || !o.optBoolean("monitored", true)) continue;
                if (o.optInt("remain", -1) < 0) continue;
                // 选数据最新鲜的流，避免 activeType 尚未设置时选到过期的旧结构流
                if (chosen == null || o.optLong("ageSec", Long.MAX_VALUE)
                        < chosen.optLong("ageSec", Long.MAX_VALUE)) chosen = o;
            }
        } catch (Throwable ignored) {
        }
        if (sys != null) {
            activeType = sys.optInt("activeType", -1);
            voiceMode = sys.optString("voiceMode", voiceMode);
        }
        if (activeType > 0) {
            try {
                JSONArray arr = new JSONArray(catalog);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null && o.optInt("type", -1) == activeType
                            && o.optBoolean("light") && o.optBoolean("monitored", true)) {
                        chosen = o;
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        String mode = sys == null ? "自动检测中" : sys.optString("mode", "自动检测中");
        int clockOffset = sys == null ? -2 : sys.optInt("clockOffsetSec", -2);
        String offsetMode = sys == null ? "auto" : sys.optString("offsetMode", "auto");
        String lightState = sys == null ? "" : sys.optString("lightState", "");
        String voiceLabel = ("ding".equals(voiceMode)) ? "叮叮提示音（现成音效）"
                : ("晓晓女声 · " + ("greensoon".equals(voiceMode)
                ? "红灯即将变绿" : "倒计时（剩 5 秒播一次）"));
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        int media = am == null ? -1 : am.getStreamVolume(AudioManager.STREAM_MUSIC);
        int mediaMax = am == null ? -1 : am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);

        // hook 上报的版本落后于当前 APK 时，提示需强制停止高德重启（新代码才会被加载）
        String appVer = appVersion();
        String moduleText = install;
        if (install != null && !install.contains(appVer)) {
            moduleText = install + " ⚠需重启高德";
        }
        vModule.setText("模块：" + moduleText);
        vRefresh.setText("刷新：" + tick);
        vMode.setText("模式：" + mode);
        vOffset.setText("读数校正：" + clockOffset + " 秒（"
                + ("manual".equals(offsetMode) ? "手动" : "自动") + "）");
        vVoice.setText("语音：" + voiceLabel);
        vSpeak.setText("已播报：" + speak + " 次");
        vMedia.setText("媒体音量：" + media + "/" + mediaMax + "（媒体通道）");
        // 限速开关/阈值读本地配置，实时反映 UI 修改，不依赖 hook 进程是否已重启加载新代码
        if (cfgGpsGate) {
            int lim = cfgGpsLimit;
            double kmh = sys == null ? -1d : sys.optDouble("gpsSpeedKmh", -1d);
            boolean hasSpeed = sys != null && sys.optBoolean("gpsHasSpeed", false);
            vGps.setVisibility(View.VISIBLE);
            vGps.setText("GPS 限速：<" + lim + " km/h（当前 "
                    + (!hasSpeed || kmh < 0 ? "无有效速度定位"
                    : String.format(Locale.getDefault(), "%.1f", kmh) + " km/h") + "）");
        } else {
            vGps.setVisibility(View.GONE);
        }

        if (chosen == null) {
            countdownView.setText("-");
            countdownView.setTextColor(MUTED);
            flowNameView.setText("等待红绿灯数据");
            flowSourceView.setText("开始导航后显示播报所用流");
            flowUpdateView.setText("");
            modeView.setText("● " + mode);
            return;
        }
        int remain = chosen.optInt("remain", -1);
        long age = chosen.optLong("ageSec", -1);
        // 数据获取超过 5 秒未刷新即视为超时，显示“-”；与倒计时数值大小无关
        if (age < 0 || age > 5) lightState = "";
        boolean showNumber = remain >= 0 && age >= 0 && age <= 5;
        countdownView.setText(showNumber ? remain + " 秒" : "-");
        int numColor = "red".equals(lightState) ? DANGER
                : "green".equals(lightState) ? GREEN
                : "yellow".equals(lightState) ? AMBER : PRIMARY;
        countdownView.setTextColor(showNumber ? numColor : MUTED);
        String statePrefix = "red".equals(lightState) ? "红灯 · "
                : "green".equals(lightState) ? "绿灯 · "
                : "yellow".equals(lightState) ? "黄灯 · " : "";
        flowNameView.setText(statePrefix + chosen.optString("name", "红绿灯流")
                + "（type=" + chosen.optInt("type") + "）");
        flowSourceView.setText("来源：" + chosen.optString("source", "?"));
        flowUpdateView.setText("更新：" + (age >= 0 ? age + " 秒前" : "刚刚"));
        modeView.setText("● " + mode + "  ·  监控中");
    }

    private void playTest() {
        String voiceMode = "ding";
        try (Cursor c = getContentResolver().query(StatusProvider.CONFIG_URI,
                null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                voiceMode = val(c, "voiceMode", "ding");
                if (voiceMode.length() == 0) voiceMode = "ding";
            }
        } catch (Throwable ignored) {
        }
        final String asset = "ding".equals(voiceMode) ? "voice_ding.mp3"
                : "greensoon".equals(voiceMode) ? "voice_greensoon.mp3"
                : "voice_countdown.mp3";
        android.content.res.AssetFileDescriptor afd = null;
        MediaPlayer mp = null;
        try {
            afd = getAssets().openFd(asset);
            mp = new MediaPlayer();
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            mp.setAudioAttributes(attrs);
            mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            final android.content.res.AssetFileDescriptor toClose = afd;
            mp.setOnCompletionListener(player -> {
                try { player.release(); } catch (Throwable ignored) { }
                try { toClose.close(); } catch (Throwable ignored) { }
            });
            mp.setOnErrorListener((player, what, extra) -> {
                try { player.release(); } catch (Throwable ignored) { }
                try { toClose.close(); } catch (Throwable ignored) { }
                return true;
            });
            mp.prepare();
            mp.start();
            afd = null; // 交给 completion/error 回调释放
            mp = null;
            ContentValues v = new ContentValues();
            v.put("detail", "UI 手动测试播报 " + now());
            getContentResolver().insert(StatusProvider.STATUS_URI, v);
            renderStatus();
        } catch (Throwable t) {
            if (mp != null) { try { mp.release(); } catch (Throwable ignored) { } }
            if (afd != null) { try { afd.close(); } catch (Throwable ignored) { } }
            vVoice.setText("测试播放失败：" + t);
        }
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(cardDrawable());
        c.setPadding(dp(16), dp(16), dp(16), dp(16));
        return c;
    }

    private GradientDrawable gradient(int from, int to, int radiusDp) {
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR, new int[]{from, to});
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private GradientDrawable cardDrawable() {
        GradientDrawable d = new GradientDrawable();
        d.setColor(CARD);
        d.setCornerRadius(dp(16));
        d.setStroke(1, LINE);
        return d;
    }

    private Button actionButton(String label, int color, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(12));
        b.setBackground(d);
        b.setOnClickListener(listener);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        p.setMargins(dp(3), 0, dp(3), 0);
        b.setLayoutParams(p);
        return b;
    }

    /** 状态卡单行：不换行、超长省略，避免窄屏撑破两列。 */
    private TextView statusLine() {
        TextView tv = text("", 12, TEXT, false);
        tv.setSingleLine(true);
        tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tv.setPadding(0, dp(2), dp(4), dp(2));
        return tv;
    }

    /** 水平权重列参数。 */
    private LinearLayout.LayoutParams col(float weight) {
        return new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, weight);
    }

    private TextView text(String value, int sizeSp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(value);
        tv.setTextSize(sizeSp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private View spacer(int heightDp) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp)));
        return v;
    }

    private static String val(Cursor c, String name, String def) {
        int i = c.getColumnIndex(name);
        if (i < 0) return def;
        String v = c.getString(i);
        return v == null ? def : v;
    }

    private LinearLayout.LayoutParams lp() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private static String now() {
        return new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
    }

    /** 从 PackageManager 读当前 APK 版本，避免 UI 硬编码版本号。 */
    private String appVersion() {
        try {
            return "v" + getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
            return "v?";
        }
    }
}
