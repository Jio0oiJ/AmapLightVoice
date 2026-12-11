package com.example.amaplightvoice;

import android.app.Activity;
import android.content.ContentValues;
import android.database.Cursor;
import android.os.Bundle;
import android.os.Handler;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.SeekBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** 数据流管理：显示所有捕获到的数据流，用户勾选需要使用的流。 */
public final class StreamsActivity extends Activity {

    private final Handler handler = new Handler();
    private LinearLayout list;
    private TextView sysView;
    private CheckBox cbSpeak;
    private CheckBox cbGpsGate;
    private RadioGroup rgVoice;
    private RadioGroup rgOffset;
    private TextView offsetValue;
    private SeekBar sbGpsLimit;
    private TextView gpsLimitValue;
    private int gpsSpeedLimit = 3;
    private int manualOffset = -2;
    private final Set<String> selected = new HashSet<>();
    private final Map<String, CheckBox> boxes = new LinkedHashMap<>();
    private boolean loading;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refresh();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(0xFF111827);

        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(14);
        int statusBarH = 0;
        int resId = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (resId > 0) statusBarH = getResources().getDimensionPixelSize(resId);
        root.setPadding(pad, pad + statusBarH, pad, pad);
        sv.addView(root, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(sv);

        String ver = "v?";
        try {
            ver = "v" + getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) { }
        root.addView(title("播报设置 / 数据流 " + ver));
        TextView hint = new TextView(this);
        hint.setTextSize(12);
        hint.setText("本页打开时才采集全部数据流；退出后只处理勾选流，降低处理时间。\n"
                + "勾选需要的数据流：只有被勾选的流才会解析红绿灯并参与播报。\n"
                + "手机导航 / CarWith 自动切换，无需手动设置。");
        hint.setPadding(0, 0, 0, dp(8));
        root.addView(hint);

        // 开关区
        cbSpeak = new CheckBox(this);
        cbSpeak.setText("启用倒计时播报（红灯剩 5 秒播放一次，MEDIA 通道）");
        cbSpeak.setChecked(true);
        cbSpeak.setOnCheckedChangeListener((b, v) -> saveConfig());
        root.addView(cbSpeak);

        cbGpsGate = new CheckBox(this);
        cbGpsGate.setText("启用 GPS 限速（无有效定位 / 定位不带速度则不播报）");
        cbGpsGate.setChecked(false);
        cbGpsGate.setOnCheckedChangeListener((b, v) -> saveConfig());
        root.addView(cbGpsGate);

        LinearLayout gpsRow = new LinearLayout(this);
        gpsRow.setOrientation(LinearLayout.HORIZONTAL);
        gpsRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView gpsLabel = new TextView(this);
        gpsLabel.setTextSize(13);
        gpsLabel.setText("限速阈值");
        gpsLimitValue = new TextView(this);
        gpsLimitValue.setTextSize(14);
        gpsLimitValue.setText(gpsSpeedLimit + " km/h");
        sbGpsLimit = new SeekBar(this);
        sbGpsLimit.setMax(29); // 1~30 km/h
        sbGpsLimit.setProgress(gpsSpeedLimit - 1);
        sbGpsLimit.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (!fromUser) return;
                gpsSpeedLimit = progress + 1;
                gpsLimitValue.setText(gpsSpeedLimit + " km/h");
                saveConfig();
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        gpsLabel.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        gpsLimitValue.setLayoutParams(new LinearLayout.LayoutParams(dp(58),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        sbGpsLimit.setLayoutParams(glp);
        gpsRow.addView(gpsLabel);
        gpsRow.addView(sbGpsLimit);
        gpsRow.addView(gpsLimitValue);
        gpsRow.setPadding(0, 0, 0, dp(4));
        root.addView(gpsRow);

        TextView voiceHint = new TextView(this);
        voiceHint.setTextSize(13);
        voiceHint.setText("选择播报语音：");
        voiceHint.setPadding(0, dp(6), 0, dp(2));
        root.addView(voiceHint);
        rgVoice = new RadioGroup(this);
        rgVoice.setOrientation(RadioGroup.VERTICAL);
        RadioButton rbCountdown = new RadioButton(this);
        rbCountdown.setId(1);
        rbCountdown.setText("倒计时（剩 5 秒播一次）");
        RadioButton rbGreenSoon = new RadioButton(this);
        rbGreenSoon.setId(2);
        rbGreenSoon.setText("红灯即将变绿");
        RadioButton rbDing = new RadioButton(this);
        rbDing.setId(3);
        rbDing.setText("叮叮（清脆双声提示音）");
        rgVoice.addView(rbCountdown);
        rgVoice.addView(rbGreenSoon);
        rgVoice.addView(rbDing);
        rgVoice.check(3); // 与 hook 默认值一致：配置缺失时是叮叮，不是老男声倒计时
        rgVoice.setOnCheckedChangeListener((group, checkedId) -> saveConfig());
        root.addView(rgVoice);

        // 读数校正卡片：播报触发与首页监控共用同一个偏移量
        LinearLayout offsetBox = new LinearLayout(this);
        offsetBox.setOrientation(LinearLayout.VERTICAL);
        offsetBox.setPadding(dp(10), dp(10), dp(10), dp(6));
        android.graphics.drawable.GradientDrawable offsetBg =
                new android.graphics.drawable.GradientDrawable();
        offsetBg.setColor(0xFFFFFFFF);
        offsetBg.setCornerRadius(dp(12));
        offsetBg.setStroke(1, 0xFFE5E7EB);
        offsetBox.setBackground(offsetBg);
        LinearLayout.LayoutParams obp = lp();
        obp.topMargin = dp(10);
        obp.bottomMargin = dp(4);
        offsetBox.setLayoutParams(obp);
        root.addView(offsetBox);

        TextView offsetHint = new TextView(this);
        offsetHint.setTextSize(13);
        offsetHint.setText("读数校正（播报与首页监控共用）：");
        offsetHint.setPadding(0, 0, 0, dp(2));
        offsetBox.addView(offsetHint);
        rgOffset = new RadioGroup(this);
        rgOffset.setOrientation(RadioGroup.HORIZONTAL);
        RadioButton rbAuto = new RadioButton(this);
        rbAuto.setId(1);
        rbAuto.setText("自动");
        RadioButton rbManual = new RadioButton(this);
        rbManual.setId(2);
        rbManual.setText("手动");
        rgOffset.addView(rbAuto);
        rgOffset.addView(rbManual);
        rgOffset.check(1); // 默认自动，避免配置读取失败时两个单选项都不亮
        rgOffset.setOnCheckedChangeListener((group, checkedId) -> saveConfig());
        offsetBox.addView(rgOffset);

        LinearLayout offsetRow = new LinearLayout(this);
        offsetRow.setOrientation(LinearLayout.HORIZONTAL);
        offsetRow.setGravity(Gravity.CENTER_VERTICAL);
        Button minus = new Button(this);
        minus.setText("− 1 秒");
        minus.setOnClickListener(v -> adjustOffset(-1));
        Button plus = new Button(this);
        plus.setText("＋ 1 秒");
        plus.setOnClickListener(v -> adjustOffset(1));
        offsetValue = new TextView(this);
        offsetValue.setTextSize(15);
        offsetValue.setGravity(Gravity.CENTER);
        offsetValue.setText(manualOffset + " 秒");
        LinearLayout.LayoutParams bpl = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        minus.setLayoutParams(bpl);
        plus.setLayoutParams(bpl);
        offsetValue.setLayoutParams(bpl);
        offsetRow.addView(minus);
        offsetRow.addView(offsetValue);
        offsetRow.addView(plus);
        offsetBox.addView(offsetRow);

        TextView modeInfo = new TextView(this);
        modeInfo.setTextSize(13);
        modeInfo.setText("● 手机导航 / CarWith 车机互联：自动切换（无需手动改）");
        modeInfo.setPadding(0, 0, 0, dp(6));
        root.addView(modeInfo);

        Button btnAll = new Button(this);
        btnAll.setText("全选（包含所有流）");
        btnAll.setOnClickListener(v -> {
            selected.clear();
            selected.add("all");
            saveConfig();
            refresh();
        });
        root.addView(btnAll, lp());

        Button btnLight = new Button(this);
        btnLight.setText("仅红绿灯流（推荐）");
        btnLight.setOnClickListener(v -> {
            selected.clear();
            selected.add("26034");
            selected.add("26403");
            selected.add("26035");
            saveConfig();
            refresh();
        });
        root.addView(btnLight, lp());

        root.addView(title("捕获到的数据流（每秒刷新）"));
        sysView = new TextView(this);
        sysView.setTextSize(12);
        sysView.setTextIsSelectable(true);
        root.addView(sysView, lp());

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        root.addView(list, lp());

        Button save = new Button(this);
        save.setText("保存配置并应用");
        save.setOnClickListener(v -> {
            saveConfig();
            Toast.makeText(this, "已保存，立即生效", Toast.LENGTH_SHORT).show();
        });
        root.addView(save, lp());

        Button back = new Button(this);
        back.setText("返回");
        back.setOnClickListener(v -> finish());
        root.addView(back, lp());

        loadConfig();
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        setScanAll(true);
        handler.post(ticker);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(ticker);
        setScanAll(false);
    }

    /** 只有配置页打开时才让模块采集所有流；退出立即恢复按需采集。 */
    private void setScanAll(boolean on) {
        try {
            ContentValues v = new ContentValues();
            v.put("allStreams", on ? "1" : "0");
            getContentResolver().insert(StatusProvider.CONFIG_URI, v);
        } catch (Throwable ignored) {
        }
    }

    private void adjustOffset(int delta) {
        manualOffset += delta;
        if (manualOffset < -30) manualOffset = -30;
        if (manualOffset > 30) manualOffset = 30;
        if (rgOffset.getCheckedRadioButtonId() != 2) {
            rgOffset.setOnCheckedChangeListener(null);
            rgOffset.check(2);
            rgOffset.setOnCheckedChangeListener((group, checkedId) -> saveConfig());
        }
        offsetValue.setText(manualOffset + " 秒");
        saveConfig();
    }

    private void loadConfig() {
        try (Cursor c = getContentResolver().query(StatusProvider.CONFIG_URI,
                null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String sel = val(c, "selected");
                selected.clear();
                if (TextUtils.isEmpty(sel)) {
                    selected.add("26034");
                    selected.add("26403");
                    selected.add("26035");
                } else if ("all".equals(sel)) {
                    selected.add("all");
                } else {
                    for (String p : sel.split(",")) {
                        if (!TextUtils.isEmpty(p.trim())) selected.add(p.trim());
                    }
                }
                cbSpeak.setOnCheckedChangeListener(null);
                cbSpeak.setChecked(!"0".equals(val(c, "speakEnabled")));
                cbSpeak.setOnCheckedChangeListener((b, v) -> saveConfig());
                cbGpsGate.setOnCheckedChangeListener(null);
                cbGpsGate.setChecked("1".equals(val(c, "gpsSpeedGate")));
                cbGpsGate.setOnCheckedChangeListener((b, v) -> saveConfig());
                try {
                    String lim = val(c, "gpsSpeedLimitKmh");
                    int lv = Integer.parseInt(lim == null ? "" : lim.trim());
                    if (lv >= 1 && lv <= 30) gpsSpeedLimit = lv;
                } catch (Throwable ignored) { }
                sbGpsLimit.setProgress(gpsSpeedLimit - 1);
                gpsLimitValue.setText(gpsSpeedLimit + " km/h");
                rgVoice.setOnCheckedChangeListener(null);
                String vm = val(c, "voiceMode");
                rgVoice.check("greensoon".equals(vm) ? 2
                        : "countdown".equals(vm) ? 1 : 3);
                rgVoice.setOnCheckedChangeListener((group, checkedId) -> saveConfig());
                try {
                    String ov = val(c, "clockOffsetSec");
                    if (!TextUtils.isEmpty(ov)) manualOffset = Integer.parseInt(ov.trim());
                } catch (Throwable ignored) {
                }
                rgOffset.setOnCheckedChangeListener(null);
                rgOffset.check("manual".equals(val(c, "clockOffsetMode")) ? 2 : 1);
                rgOffset.setOnCheckedChangeListener((group, checkedId) -> saveConfig());
                offsetValue.setText(manualOffset + " 秒");
            }
        } catch (Throwable ignored) {
        }
    }

    /** 把 "all" 占位符展开为当前已显示的具体流，供单条取消使用。 */
    private void expandAllIfNeeded() {
        if (!selected.contains("all")) return;
        selected.remove("all");
        for (String k : boxes.keySet()) selected.add(k);
    }

    private void saveConfig() {
        ContentValues v = new ContentValues();
        v.put("selected", selected.isEmpty() ? "all" : String.join(",", selected));
        v.put("speakEnabled", cbSpeak.isChecked() ? "1" : "0");
        v.put("gpsSpeedGate", cbGpsGate.isChecked() ? "1" : "0");
        v.put("gpsSpeedLimitKmh", String.valueOf(gpsSpeedLimit));
        int voiceId = rgVoice.getCheckedRadioButtonId();
        v.put("voiceMode", voiceId == 3 ? "ding"
                : voiceId == 2 ? "greensoon" : "countdown");
        v.put("clockOffsetMode", rgOffset.getCheckedRadioButtonId() == 2
                ? "manual" : "auto");
        v.put("clockOffsetSec", String.valueOf(manualOffset));
        getContentResolver().insert(StatusProvider.CONFIG_URI, v);
    }

    private void refresh() {
        String catalog = "";
        try (Cursor c = getContentResolver().query(StatusProvider.STREAMS_URI,
                null, null, null, null)) {
            if (c != null && c.moveToFirst()) catalog = val(c, "catalog");
        } catch (Throwable ignored) {
        }
        if (TextUtils.isEmpty(catalog)) {
            sysView.setText("（暂无数据流；开始导航后这里会显示所有捕获到的事件流）");
            return;
        }

        try {
            JSONArray arr = new JSONArray(catalog);
            sysView.setText("共 " + arr.length() + " 项（含 1 项系统状态）");
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                int type = o.optInt("type", Integer.MIN_VALUE);
                if (type == -1) {
                    sysView.append("\n当前模式：" + o.optString("mode", "自动"));
                    sysView.append("\n接收器：" + o.optString("receivers"));
                    sysView.append("\n播报：" + o.optBoolean("speakEnabled"));
                    String vm = o.optString("voiceMode", "countdown");
                    sysView.append("\n语音：" + ("ding".equals(vm)
                            ? "叮叮提示音" : "greensoon".equals(vm)
                            ? "红灯即将变绿" : "倒计时（剩 5 秒播一次）"));
                    if (o.optBoolean("gpsSpeedGate", false)) {
                        int lim = o.optInt("gpsSpeedLimitKmh", gpsSpeedLimit);
                        float kmh = (float) o.optDouble("gpsSpeedKmh", -1d);
                        boolean hasSpeed = o.optBoolean("gpsHasSpeed", false);
                        sysView.append("\nGPS 限速：<" + lim + " km/h（当前 "
                                + (!hasSpeed || kmh < 0 ? "无有效速度定位"
                                : String.format("%.1f", kmh) + " km/h") + "）");
                    }
                    String om = o.optString("offsetMode", "auto");
                    int sysOffset = o.optInt("clockOffsetSec", -2);
                    sysView.append("\n读数校正：" + sysOffset
                            + " 秒（" + ("manual".equals(om) ? "手动" : "自动") + "）");
                    // 手动模式以本地值为准：每秒刷新不得冲掉用户刚点的 ±1 秒
                    if (!"manual".equals(om)) offsetValue.setText(sysOffset + " 秒");
                    continue;
                }
                String id = String.valueOf(type);
                seen.add(id);
                CheckBox box = boxes.get(id);
                if (box == null) {
                    box = new CheckBox(this);
                    box.setTextSize(13);
                    box.setTag(id);
                    box.setOnCheckedChangeListener((b, v) -> {
                        if (loading) return;
                        String k = (String) b.getTag();
                        // "all" 是占位符。用户第一次取消某条流时必须展开成
                        // 具体流列表，否则 selected 仍为空，saveConfig 会写回 all，
                        // 表现为“取消勾选无效”。
                        expandAllIfNeeded();
                        if (v) selected.add(k); else selected.remove(k);
                        saveConfig();
                    });
                    boxes.put(id, box);
                    list.addView(box);
                }
                loading = true;
                boolean checked = selected.contains("all") || selected.contains(id)
                        || selected.isEmpty();
                box.setChecked(checked);
                loading = false;
                String name = o.optString("name");
                String src = o.optString("source");
                int remain = o.optInt("remain", -1);
                long age = o.optLong("ageSec", -1);
                String light = o.optBoolean("light") ? " [红绿灯]" : "";
                String remainText = remain >= 0
                        ? "当前倒计时：" + remain + " 秒"
                        : (o.optBoolean("light") ? "当前倒计时：--" : "");
                box.setText(name + "（type=" + id + "）" + light
                        + "\n  来源:" + src
                        + (remainText.length() > 0 ? "  " + remainText : "")
                        + "  " + (age >= 0 ? "(" + age + "秒前)" : ""));
            }
            // 移除已消失的
            for (Map.Entry<String, CheckBox> e : new LinkedHashMap<>(boxes).entrySet()) {
                if (!seen.contains(e.getKey())) {
                    list.removeView(e.getValue());
                    boxes.remove(e.getKey());
                }
            }
        } catch (Throwable t) {
            sysView.setText("解析失败：" + t);
        }
    }

    private TextView title(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(17);
        tv.setGravity(Gravity.CENTER_VERTICAL);
        tv.setPadding(0, dp(8), 0, dp(8));
        return tv;
    }

    private LinearLayout.LayoutParams lp() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private static String val(Cursor c, String name) {
        int i = c.getColumnIndex(name);
        if (i < 0) return "";
        String v = c.getString(i);
        return v == null ? "" : v;
    }
}
