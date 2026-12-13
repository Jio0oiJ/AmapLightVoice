package com.example.amaplightvoice;

import android.app.Application;
import android.content.ContentValues;
import android.content.Context;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class HookMain implements IXposedHookLoadPackage {

    private static final String TAG = "AmapLightVoice";
    private static final String TARGET = "com.autonavi.minimap";
    private static final String NAVI_MANAGER = "com.autonavi.jni.eyrie.amap.tbt.NaviManager";
    // 统一版本标识：install 上报与 UI 显示共用，避免多处硬编码不一致
    private static final String VERSION = "v4.2.3";

    private static final Set<String> hooked = new HashSet<>();
    private static final Set<String> registered = new HashSet<>();
    private static final ArrayDeque<String> eventLog = new ArrayDeque<>();
    private static volatile Context ctx;

    // 播报状态：红灯剩余 5 秒时只播放一次选定语音（预留“倒计时”三字与播放延时）
    private static final int TRIGGER_REMAIN = 5;
    // 播报权威流：26034(地图权威读数) 优先，10 秒无数据才允许其它流接管。
    // 多流共用同一去重 key 会因秒数偏差互相 reset 导致同一路口重复播报。
    // handleCountdown(事件线程,HookMain.class锁) 写，readConfig(调度线程,selectedStreams锁) 读，
    // 两把锁不同，必须 volatile 保证跨线程可见性
    private static volatile int speakType = -1;
    private static volatile long speakTypeMs = 0;
    private static int lastAnnouncedRemain = -1;
    private static int lastGpsBlockRemain = -1;
    // 最小播报间隔：权威流切换（26034 停发→26403 接管）时同一路口会再次到达 5 秒，
    // 没有静默期就会重复播报。10 秒内不重复，覆盖红灯相位切换的正常间隔。
    private static long lastSpeakMs = 0;
    private static final long MIN_SPEAK_INTERVAL_MS = 10000L;
    private static final String VOICE_COUNTDOWN = "countdown";
    private static final String VOICE_GREENSOON = "greensoon";
    private static final String VOICE_DING = "ding";
    // 缓存版本：asset 内容变更时必须递增，否则高德 cache 里旧的男声音频会被命中
    private static final String VOICE_CACHE_VER = "v4";
    // 默认叮叮：冷启动配置未就绪时用提示音兜底，既不静默也不播默认321倒计时
    private static volatile String voiceMode = VOICE_DING;
    private static volatile int activeStreamType = -1;   // 当前用于播报判断的红绿灯流
    // 高德 26034.countDownStatus 是地图显示用的权威秒数；26403 的 stime/etime
    // 用本机时间相减实测比地图大 2~3 秒。默认先减 2 秒与地图对齐；若 26034
    // 同时出现，再用两者差值微调（仍限制在 ±10 秒内）。
    private static final int DEFAULT_CLOCK_OFFSET_SEC = -2;
    private static int authorityRemain = -1;
    private static long authorityMs = 0;
    private static volatile int clockOffsetSec = DEFAULT_CLOCK_OFFSET_SEC;
    // 手动校正：manual 模式下 26034 不再自学习，直接用 UI 设置的秒数
    private static boolean manualOffsetMode = false;
    private static int manualOffsetSec = DEFAULT_CLOCK_OFFSET_SEC;
    // 当前灯态：red / green / yellow / ""，供首页数字着色
    private static volatile String currentLightState = "";
    private static java.util.concurrent.atomic.AtomicInteger eventCount =
            new java.util.concurrent.atomic.AtomicInteger();
    private static java.util.concurrent.atomic.AtomicInteger speakCount =
            new java.util.concurrent.atomic.AtomicInteger();
    private static boolean injected;
    private static boolean forced;
    private static ScheduledExecutorService flushScheduler;

    // 数据流目录：eventType -> 统计
    private static final Map<Integer, StreamStat> streams = new LinkedHashMap<>();
    private static final class StreamStat {
        int type;
        String source = "";
        boolean light;
        int count;
        int currentRemain = -1;   // 当前读到的倒计时秒数，-1 表示无
        String sample = "";
        long lastMs;
    }

    // 用户配置（从 /config 读取）；默认只监控红绿灯流
    private static final Set<String> selectedStreams = new HashSet<>();
    static {
        selectedStreams.add("26034");
        selectedStreams.add("26403");
        selectedStreams.add("26035");
    }
    private static volatile boolean speakEnabled = true;   // 配置为空即默认启用
    // 写死：行驶门控强制开启，阈值固定 3 km/h，不再依赖配置读取。
    // 冷启动配置读不到时旧值会退回 false 导致行驶中照播，这里从根上堵死。
    private static volatile boolean gpsSpeedGate = true;   // 强制仅低速播报
    private static volatile int gpsSpeedLimitKmh = 3;      // 固定 3 km/h
    private static MediaPlayer mediaPlayer;   // 单例，避免重叠播放
    private static LocationManager locationManager;
    // 分 provider 记录速度：NETWORK 定位时间戳常更新但速度是估算值(多为0)，
    // 若让其覆盖 GPS 真速，会导致行驶中误判低速而播报。判断时取新鲜槽的最大速度。
    private static final SpeedSlot gpsSlot = new SpeedSlot();
    private static final SpeedSlot netSlot = new SpeedSlot();
    private static volatile boolean scanAllStreams = false; // 仅二级配置页打开时为 true
    private static volatile boolean configLoaded = false;

    private static final class SpeedSlot {
        volatile float mps = -1f;       // 最新带速度的定位速度(m/s)，-1=无
        volatile long fixMs = 0L;       // 定位自身时间戳(location.getTime)
        volatile long recvMs = 0L;      // 收到该定位的墙上时间
    }

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        if (!TARGET.equals(lp.packageName)) return;
        if (!TARGET.equals(lp.processName)) return; // 只在主进程，避免重复播报

        XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                if (ctx == null && p.thisObject instanceof Context) {
                    ctx = (Context) p.thisObject;
                    log("Application onCreate, context ready");
                    report(StatusProvider.STATUS_URI, "install", VERSION + " " + now());
                    clearStaleVoiceCache();
                    startFlushScheduler();
                    readConfig();
                    startLocationUpdates();
                    // 自动兼容手机导航(ke4)与车机互联(vd1)：
                    // 两个接收器都预挂钩；只有都未注册时才按顺序激活状态机（ke4 优先，
                    // vd1 在车机环境由高德自行注册/或被我们激活）。任一注册即停止强制，
                    // 之后随高德环境自然切换，用户无需手动设置。
                    if (!"1".equals(prop("debug.amap.noforce"))) {
                        final Handler fh = new Handler(Looper.getMainLooper());
                        Runnable forceTask = new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    readConfig();
                                    boolean ke4, vd1, any;
                                    synchronized (registered) {
                                        ke4 = registered.contains("ke4$a");
                                        vd1 = registered.contains("vd1$a");
                                    }
                                    any = ke4 || vd1;
                                    if (!any) {
                                        // 只主动激活 ke4（真机验证可用）。vd1 由高德在
                                        // CarWith 环境自行注册，主动 force what=6 会引发高德报错。
                                        forceKe4();
                                        fh.postDelayed(this, 4000);
                                    } else {
                                        appendLog("receiver registered (ke4=" + ke4 + " vd1=" + vd1
                                                + "), auto mode stop forcing");
                                    }
                                } catch (Throwable t) {
                                    // 递归任务抛异常会永久停止 force，必须兜住并续跑
                                    appendLog("FORCE TASK ERROR " + t);
                                    fh.postDelayed(this, 4000);
                                }
                            }
                        };
                        fh.postDelayed(forceTask, 6000);
                    }
                    if ("1".equals(prop("debug.amap.inject"))) {
                        synchronized (HookMain.class) {
                            if (!injected) {
                                injected = true;
                                appendLog("inject synthetic red-light payload at startup");
                                injectSequence("selfTest");
                            }
                        }
                    }
                }
            }
        });

        // 捕获所有 registerEventReceiver 调用：ke4$a(普通) / vd1$a(车机互联) / carprojection 等
        try {
            Class<?> nm = XposedHelpers.findClassIfExists(NAVI_MANAGER, lp.classLoader);
            if (nm != null) {
                XposedBridge.hookAllMethods(nm, "registerEventReceiver", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        Object a0 = p.args != null && p.args.length > 0 ? p.args[0] : null;
                        if (a0 == null) return;
                        Class<?> rc = a0.getClass();
                        String rn = rc.getName();
                        // registerEventReceiver 可能有重载，首参不是接收器（Integer/String）。
                        // 这类对象不能算“已注册”，否则 forceKe4 提前停止，冷启动收不到事件。
                        // 反过来，已知接收器类即便 hook 失败（签名差异）也要记 registered，
                        // 否则车机环境会误强启 ke4 状态机，引发高德报错。
                        boolean plausible = rn.contains("ke4") || rn.contains("vd1")
                                || rn.contains("carprojection") || rn.contains("CarProjection")
                                || rn.contains("NaviCross") || rn.contains("MiniApp")
                                || rn.contains("Navi");
                        boolean hookedOk = hookReceiver(rc);
                        if (!plausible && !hookedOk) return;
                        synchronized (registered) { registered.add(rn); }
                        appendLog("REGISTER " + shortFrom(rn)
                                + (hookedOk ? "" : " (hook failed, counted only)"));
                    }
                });
                log("hooked NaviManager.registerEventReceiver");
            }
        } catch (Throwable t) {
            log("registerEventReceiver hook failed: " + t);
        }

        // 预置已知接收器：ke4(普通导航)、vd1(车机互联)、carprojection(车机投影)、miniapp
        String[] known = new String[]{
                "ke4$a", "vd1$a",
                "com.amap.bundle.drive.carprojection.navipage.NaviCrossManager$a",
                "com.autonavi.miniapp.plugin.map.route.MiniAppShowRouteManager$1"
        };
        for (String name : known) {
            try {
                Class<?> c = XposedHelpers.findClassIfExists(name, lp.classLoader);
                if (c != null) hookReceiver(c);
            } catch (Throwable ignored) {
            }
        }

        // z96.a(3, JSONObject)：高德自身解析红绿灯的数据出口
        try {
            Class<?> sm = XposedHelpers.findClassIfExists("z96", lp.classLoader);
            if (sm != null) {
                XposedHelpers.findAndHookMethod(sm, "a", int.class, Object.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam p) {
                                if (p.args == null || p.args.length < 2) return;
                                if (!Integer.valueOf(3).equals(p.args[0])) return;
                                Object payload = p.args[1];
                                if (payload instanceof JSONObject) {
                                    JSONObject jo = (JSONObject) payload;
                                    appendLog("STATE what=3 " + sample(jo.toString(), 800));
                                    // z96 的 what=3 本身就是红绿灯出口，默认勾选的 26034
                                    // 代表此类权威读数；用 3 去匹配永远命中不了默认配置，
                                    // 等于把这个备用数据源完全废掉。
                                    if (isSelected(26034, "z96")) parseLightJson(jo, "z96");
                                }
                            }
                        });
                log("hooked z96.a(3, Object)");
            }
        } catch (Throwable t) {
            log("z96 hook failed: " + t);
        }

        log("hooks installed");
    }

    /** @return 是否具备（或已成功挂上）onNaviEvent(String) 钩子。 */
    private static boolean hookReceiver(final Class<?> clazz) {
        if (clazz == null) return false;
        final String name = clazz.getName();
        synchronized (hooked) {
            if (hooked.contains(name)) return true;
        }
        try {
            XposedHelpers.findAndHookMethod(clazz, "onNaviEvent", String.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.args != null && p.args.length > 0
                            && p.args[0] instanceof String) {
                        // 不做 instanceof 判断的话，非 String 参数会在 onEvent 的
                        // try 之外抛 ClassCastException，直接打断高德回调。
                        onEvent((String) p.args[0], name);
                    }
                }
            });
            synchronized (hooked) { hooked.add(name); }
            log("hooked receiver " + name);
            return true;
        } catch (Throwable t) {
            log("hook receiver " + name + " failed: " + t);
            return false;
        }
    }

    /** 正常运行只处理勾选流；只有二级配置页打开时才采集全部流用于展示。 */
    private static void onEvent(String json, String from) {
        if (json == null || json.length() == 0) return;
        try {
            JSONObject root = new JSONObject(json);
            int type = root.optInt("eventType", -1);
            boolean selected = isSelected(type, from);
            if (!selected && !scanAllStreams) return; // 非勾选流直接丢弃，降低处理时间

            eventCount.incrementAndGet(); // 每帧写 SharedPreferences 太频繁，统一由定时刷新上报

            boolean light = isLightEvent(type, json);
            recordStream(type, from, light, json);
            appendLog("type=" + type + " len=" + json.length()
                    + (light ? " <<LIGHT" : "")
                    + (selected ? "" : " [仅配置页采集]")
                    + " from=" + shortFrom(from));
            if (light && selected) {
                report(StatusProvider.STATUS_URI, "lightRaw",
                        "type=" + type + " " + sample(json, 3000));
                parseLightJson(root, from);
            }
        } catch (Throwable t) {
            appendLog("PARSE ERROR " + t);
        }
    }

    private static boolean isLightEvent(int type, String json) {
        return type == 26034 || type == 26403 || type == 26035
                || json.contains("statusInfos") || json.contains("lightStates")
                || json.contains("\"lightStatus\"");
    }

    private static void recordStream(int type, String from, boolean light, String json) {
        synchronized (streams) {
            StreamStat st = streams.get(type);
            if (st == null) {
                st = new StreamStat();
                st.type = type;
                st.light = light;
                streams.put(type, st);
            }
            st.count++;
            st.light = st.light || light; // 同一 type 后续出现红绿灯 payload 时补标记
            st.lastMs = System.currentTimeMillis();
            st.source = shortFrom(from);
            // 红绿灯流保留更长原文，其它流保留摘要
            st.sample = sample(json, light ? 1200 : 400);
        }
    }

    /** 数据流是否被勾选。selectedStreams 为空 = 全部勾选（默认不破坏播报）。 */
    private static boolean isSelected(int type, String from) {
        synchronized (selectedStreams) {
            if (selectedStreams.isEmpty()) return true;
            if (selectedStreams.contains(String.valueOf(type))) return true;
            if (selectedStreams.contains("all")) return true;
            // "car"：勾选车机互联来源的全部流
            if (selectedStreams.contains("car")
                    && (from.contains("vd1") || from.contains("carprojection")
                    || from.contains("CarProjection") || from.contains("NaviCross"))) return true;
        }
        return false;
    }

    /** 统一解析各种红绿灯数据形态。 */
    private static void parseLightJson(JSONObject root, String from) {
        if (root == null) return;
        int type = root.optInt("eventType", -1);

        // 形态一：26034 {"lightStatus":x,"countDownStatus":n}
        // 宽松匹配：真机上 type 字段可能不准，只要带权威字段就按该形态解析
        if (type == 26034 || root.has("countDownStatus")) {
            int lightStatus = root.optInt("lightStatus", -1);
            int cd = root.optInt("countDownStatus", -1);
            appendLog("LIGHT26034 lightStatus=" + lightStatus + " countDownStatus=" + cd);
            // 手动模式下所有红绿灯流的显示与播报统一用校正后的秒数
            int shown = applyManualOffset(cd);
            setRemain(26034, shown); // 当前读到的倒计时秒数
            boolean red = (lightStatus == 2 || lightStatus == 3 || lightStatus == 8);
            // 真机验证：2/3/8=红；1=绿。其它值不改灯态，避免误着色。
            if (red) setLightState("red");
            else if (lightStatus == 1) setLightState("green");
            if (red && shown > 0) {
                synchronized (HookMain.class) {
                    authorityRemain = cd; // 自动学习仍用原始权威值
                    authorityMs = System.currentTimeMillis();
                }
                // 26034/26403 同时到达时只播一次，统一用固定 key 去重
                handleCountdown(26034, shown, from);
            } else {
                synchronized (HookMain.class) {
                    authorityRemain = -1;
                }
                resetCountdown(26034);
            }
            return;
        }

        // 形态二：26403 {"commonPoints":[{"lightStates":[...]}]}
        if (type == 26403 || root.has("lightStates")) {
            parseLightStates(root, from);
            return;
        }

        // 形态三：26035 / 老结构 commonInfos[0].statusInfos[]
        JSONObject info = null;
        JSONArray infos = root.optJSONArray("commonInfos");
        if (infos != null && infos.length() > 0) {
            Object o = infos.opt(0);
            if (o instanceof JSONObject) info = (JSONObject) o;
            else if (o instanceof String) {
                try { info = new JSONObject((String) o); } catch (Throwable ignored) { }
            }
        }
        if (info == null && root.has("statusInfos")) info = root;
        if (info != null) parseStatusInfos(info, from);
    }

    /** 26403：用相位时间戳计算当前红灯剩余秒数。 */
    private static void parseLightStates(JSONObject root, String from) {
        JSONArray points = root.optJSONArray("commonPoints");
        if (points == null || points.length() == 0) return;
        JSONObject p0 = points.optJSONObject(0);
        if (p0 == null) return;
        JSONArray states = p0.optJSONArray("lightStates");
        if (states == null || states.length() == 0) return;
        String linkId = p0.optString("linkID", "");
        long nowMs = System.currentTimeMillis();
        long nowSec = nowMs / 1000L;
        appendLog("LIGHT26403 link=" + linkId + " states=" + states.length());
        for (int i = 0; i < states.length(); i++) {
            JSONObject s = states.optJSONObject(i);
            if (s == null) continue;
            long st = s.optLong("stime", 0);
            long et = s.optLong("etime", 0);
            int lt = s.optInt("type", -1);
            if (st <= 0 || et <= st) continue;
            if (nowSec >= st && nowSec < et) {
                int rawRemain = (int) (et - nowSec);
                int remain = rawRemain;
                synchronized (HookMain.class) {
                    // 26034 的 countDownStatus 与地图显示一致，用它学习本机时间偏差。
                    // 手动模式不再自学习，避免覆盖用户设置。
                    long authAge = nowMs - authorityMs;
                    // 权威值超过 5 秒未刷新就停止学习，避免 26034 停发后用陈旧读数
                    // 算出错误偏差，把 26403 倒计时带偏。
                    if (!manualOffsetMode && authorityRemain >= 0
                            && authAge >= 0 && authAge <= 5000L) {
                        long elapsed = authAge / 1000L;
                        int adjustedAuthority = authorityRemain - (int) elapsed;
                        int delta = adjustedAuthority - rawRemain;
                        if (delta >= -10 && delta <= 10) clockOffsetSec = delta;
                    }
                    remain = rawRemain + clockOffsetSec;
                    if (remain < 0) remain = 0;
                }
                appendLog("LIGHT26403 active phase type=" + lt
                        + " raw=" + rawRemain + " offset=" + clockOffsetSec
                        + (manualOffsetMode ? "(manual)" : "(auto)")
                        + " remain=" + remain);
                setRemain(26403, remain); // 校正后、与地图对齐的倒计时秒数
                // type=1 红灯相位（真机验证），type=11 绿，type=30 黄。
                if (lt == 1) setLightState("red");
                else if (lt == 11) setLightState("green");
                else if (lt == 30) setLightState("yellow");
                if (lt == 1) {
                    report(StatusProvider.STATUS_URI, "detail",
                            "红灯相位剩 " + remain + " 秒（原始 " + rawRemain
                                    + "，校正 " + clockOffsetSec + "）" + now());
                    handleCountdown(26403, remain, from);
                } else {
                    resetCountdown(26403);
                }
                break;
            }
        }
    }

    /** 老结构 commonInfos[0].statusInfos[] */
    private static void parseStatusInfos(JSONObject info, String from) {
        JSONArray statuses = info.optJSONArray("statusInfos");
        if (statuses == null || statuses.length() == 0) return;
        String linkId = info.optString("linkId", "");
        for (int i = 0; i < statuses.length(); i++) {
            JSONObject s = statuses.optJSONObject(i);
            if (s == null) continue;
            int showType = s.optInt("showType", -1);
            if (showType != -1 && showType != 2) continue;
            int status = s.optInt("status", 0);
            if (status != 2 && status != 3 && status != 8) {
                if (status == 1) setLightState("green");
                resetCountdown(26035);
                continue;
            }
            setLightState("red");
            int remain = s.optInt("remainTime", -1);
            if (remain < 0) continue;
            remain = applyManualOffset(remain);
            setRemain(26035, remain); // 当前读到的倒计时秒数
            handleCountdown(26035, remain, from);
            break;
        }
    }

    /** 红灯剩余 5 秒时触发一次语音；权威流去重，避免多流交替重复播报。 */
    private static void handleCountdown(int type, int remain, String from) {
        if (remain <= 0) return;
        // 播报关闭时不得更新播报状态：否则关闭期间经过红灯会把 lastAnnouncedRemain 置 5，
        // 用户重新开启后同一路口（已降到 4/3/2）永远不会补播。
        if (!speakEnabled) return;
        // 先做去重，只有“本轮确实要播报”时才检查 GPS，避免每帧刷日志
        synchronized (HookMain.class) {
            long now = System.currentTimeMillis();
            // 26034 是权威读数，一出现立即接管；权威流 10 秒无数据则任何流可接管
            boolean stale = now - speakTypeMs > 10000L;
            boolean takeOver = speakType == -1
                    || (type == 26034 && speakType != 26034)
                    || (type != speakType && stale);
            if (takeOver) {
                speakType = type;
                lastAnnouncedRemain = -1;
                lastGpsBlockRemain = -1;
            }
            if (type != speakType) return;  // 非权威流不参与播报，也不 reset 标记
            speakTypeMs = now;
            if (remain > TRIGGER_REMAIN) {
                lastAnnouncedRemain = -1;
                lastGpsBlockRemain = -1;
                return;
            }
            // 本轮红灯已播过就不再播。不能只认 remain==5：事件丢帧时读数会从
            // 6 直接跳到 4，死等 5 会导致整个路口静默。
            if (lastAnnouncedRemain >= 0) return;
            // 权威流切换后同一路口可能再次到达 5 秒，最小间隔内不重复播报
            if (now - lastSpeakMs < MIN_SPEAK_INTERVAL_MS) return;
            if (!gpsAllowsSpeak()) {
                if (lastGpsBlockRemain != remain) {
                    lastGpsBlockRemain = remain;
                    appendLog("GPS gate blocked, speedKmh=" + String.format(Locale.getDefault(),
                            "%.1f", freshMaxSpeedKmh())
                            + " limit=" + gpsSpeedLimitKmh + "km/h");
                }
                return;
            }
            lastAnnouncedRemain = remain;
            lastSpeakMs = now;
            lastGpsBlockRemain = -1;
            activeStreamType = type; // 首页只显示实际触发播报的那条流
        }
        String d = "红灯剩余 " + remain + " 秒，播放一次提醒，来源 "
                + shortFrom(from) + "，type=" + type + "，" + now();
        log(d);
        report(StatusProvider.STATUS_URI, "detail", d);
        speak();
    }

    /** 灯态离开红灯时清除播报标记（仅权威流生效）。 */
    private static void resetCountdown(int type) {
        synchronized (HookMain.class) {
            if (speakType == -1 || speakType == type) lastAnnouncedRemain = -1;
        }
    }

    /** 普通手机导航状态机 what=1 -> ke4$a 注册。 */
    private static void forceKe4() {
        forceState(1, false, "ke4");
    }

    /** 主动激活状态机 what=1 -> ke4$a 注册（普通手机导航）。 */
    private static void forceState(int what, boolean newService, String label) {
        try {
            ClassLoader cl = ctx.getClassLoader();
            Class<?> holder = XposedHelpers.findClass("tr6$a", cl);
            Object tr6 = XposedHelpers.getStaticObjectField(holder, "a");
            Bundle b = new Bundle();
            b.putInt("activityId", 0);
            b.putInt("sceneCode", 0);
            b.putBoolean("isNewService", newService);
            XposedHelpers.callMethod(tr6, "a", what, b);
            if (!forced) {
                forced = true;
                appendLog("force " + label + " what=" + what);
                log("forced " + label + " state machine what=" + what);
            }
        } catch (Throwable t) {
            appendLog("force " + label + " failed: " + t);
        }
    }

    /** 取当前所有新鲜定位槽的最大速度(km/h)；无任何新鲜带速度定位返回 -1。 */
    private static float freshMaxSpeedKmh() {
        long now = System.currentTimeMillis();
        float max = -1f;
        SpeedSlot[] slots = {gpsSlot, netSlot};
        for (SpeedSlot s : slots) {
            if (s.mps < 0f || s.recvMs <= 0L) continue;
            long fixAge = now - s.fixMs;
            long recvAge = now - s.recvMs;
            if (fixAge < -5000L || fixAge > 5000L || recvAge < 0 || recvAge > 5000L) continue;
            float kmh = Math.max(0f, s.mps) * 3.6f;
            if (kmh > max) max = kmh;
        }
        return max;
    }

    /** GPS 低速门槛：勾选后须有新鲜带速度定位，且所有新鲜定位的最大速度都 < 阈值才播报。 */
    private static boolean gpsAllowsSpeak() {
        if (!gpsSpeedGate) return true;
        float kmh = freshMaxSpeedKmh();
        if (kmh < 0f) return false; // 无有效定位：宁可漏报不误报
        return kmh < gpsSpeedLimitKmh;
    }

    /** 接收定位：按 provider 分别记录，避免 NETWORK 的 0 速覆盖 GPS 真速。 */
    private static void acceptLocation(Location location, boolean gpsProvider) {
        if (location == null) return;
        long now = System.currentTimeMillis();
        long fixMs = location.getTime();
        long fixAge = now - fixMs;
        if (fixAge < -5000L || fixAge > 5000L) return; // 陈旧定位直接丢弃
        if (!location.hasSpeed()) return;               // 无速度字段：视为未知
        SpeedSlot slot = gpsProvider ? gpsSlot : netSlot;
        synchronized (HookMain.class) {
            // 同 provider 内只接受更新的定位，避免乱序回退
            if (fixMs >= slot.fixMs) {
                slot.mps = Math.max(0f, location.getSpeed());
                slot.fixMs = fixMs;
                slot.recvMs = now;
            }
        }
    }

    /** 用高德进程已有的定位权限读取 GPS 速度；无权限或定位关闭时保持未知。 */
    private static void startLocationUpdates() {
        if (locationManager != null || ctx == null) return;
        try {
            locationManager = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (locationManager == null) return;
            LocationListener listener = new LocationListener() {
                @Override public void onLocationChanged(Location location) {
                    acceptLocation(location, LocationManager.GPS_PROVIDER.equals(
                            location == null ? null : location.getProvider()));
                }
                @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
                @Override public void onProviderEnabled(String provider) { }
                @Override public void onProviderDisabled(String provider) { }
            };
            boolean any = false;
            // GPS 与 NETWORK 都注册，取最新有效速度；室内/车机 NETWORK 常比 GPS 先有速度
            for (String provider : new String[]{LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER}) {
                try {
                    if (!locationManager.isProviderEnabled(provider)) continue;
                    Location last = locationManager.getLastKnownLocation(provider);
                    acceptLocation(last, LocationManager.GPS_PROVIDER.equals(provider));
                    locationManager.requestLocationUpdates(provider, 1000L, 0f, listener);
                    any = true;
                } catch (Throwable ignored) { }
            }
            appendLog("GPS speed listener started=" + any);
        } catch (Throwable t) {
            appendLog("GPS speed listener failed: " + t);
        }
    }

    /** 删除旧版本遗留的无版本缓存（如早期男声 countdown/voice_*.mp3）。 */
    private static void clearStaleVoiceCache() {
        if (ctx == null) return;
        try {
            File[] files = ctx.getCacheDir().listFiles();
            if (files == null) return;
            String keep = "amaplightvoice_" + VOICE_CACHE_VER + "_";
            int n = 0;
            for (File f : files) {
                String name = f.getName();
                boolean isVoiceCache = name.startsWith("amaplightvoice_")
                        && (name.endsWith(".mp3") || name.endsWith(".tmp"));
                if (!isVoiceCache) continue;
                // 旧版本缓存全删；当前版本只删写入中途被杀残留的 .tmp，保留 .mp3
                if (!name.startsWith(keep) || name.endsWith(".tmp")) {
                    if (f.delete()) n++;
                }
            }
            appendLog("cleared " + n + " stale voice cache(s)");
        } catch (Throwable t) {
            appendLog("clear voice cache failed: " + t);
        }
    }

    /** 纯 MEDIA 通道播放一次选定语音，跟随外放/耳机/蓝牙/CarWith，不强制外放。 */
    private static synchronized void speak() {
        if (!speakEnabled || ctx == null) return;
        String asset;
        if (VOICE_DING.equals(voiceMode)) asset = "voice_ding.mp3";
        else if (VOICE_GREENSOON.equals(voiceMode)) asset = "voice_greensoon.mp3";
        else asset = "voice_countdown.mp3";
        try {
            File f = new File(ctx.getCacheDir(), "amaplightvoice_" + VOICE_CACHE_VER + "_" + asset);
            if (!f.exists() || f.length() == 0) {
                InputStream in = openAsset(asset);
                if (in == null) {
                    log("asset not found: " + asset);
                    return;
                }
                // 先写临时文件再改名：写入中途被杀不会留下半截音频被下次命中
                File tmp = new File(ctx.getCacheDir(), f.getName() + ".tmp");
                try (OutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[8192];
                    int r;
                    while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                } finally {
                    try { in.close(); } catch (Throwable ignored) { }
                }
                if (!tmp.renameTo(f)) {
                    log("rename voice cache failed: " + asset);
                    return;
                }
            }
            // 先释放上一次播放，避免多个事件重叠播报
            if (mediaPlayer != null) {
                try { mediaPlayer.reset(); mediaPlayer.release(); } catch (Throwable ignored) { }
                mediaPlayer = null;
            }
            MediaPlayer mp = new MediaPlayer();
            mediaPlayer = mp;
            try {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build();
                mp.setAudioAttributes(attrs);
                mp.setDataSource(f.getAbsolutePath());
                mp.setOnCompletionListener(player -> {
                    try { player.release(); } catch (Throwable ignored) { }
                    synchronized (HookMain.class) {
                        if (mediaPlayer == player) mediaPlayer = null;
                    }
                });
                mp.setOnErrorListener((player, what, extra) -> {
                    try { player.release(); } catch (Throwable ignored) { }
                    synchronized (HookMain.class) {
                        if (mediaPlayer == player) mediaPlayer = null;
                    }
                    return true;
                });
                // 必须先设 listener 再 prepareAsync，否则本地文件准备过快会错过回调
                mp.setOnPreparedListener(MediaPlayer::start);
                mp.prepareAsync(); // 异步准备，不阻塞事件回调线程（可能是主线程）
                int sc = speakCount.incrementAndGet();
                report(StatusProvider.STATUS_URI, "speak", String.valueOf(sc));
                log("played " + asset + " (voiceMode=" + voiceMode + ") on MEDIA only");
            } catch (Throwable setup) {
                // 初始化失败必须把 mediaPlayer 置空并释放，避免下次 reset 一个脏对象
                try { mp.release(); } catch (Throwable ignored) { }
                synchronized (HookMain.class) {
                    if (mediaPlayer == mp) mediaPlayer = null;
                }
                throw setup;
            }
        } catch (Throwable t) {
            log("play " + asset + " failed: " + t);
        }
    }

    private static InputStream openAsset(String asset) {
        InputStream in = HookMain.class.getClassLoader().getResourceAsStream("assets/" + asset);
        if (in != null) return in;
        try {
            Context mod = ctx.createPackageContext("com.example.amaplightvoice",
                    Context.CONTEXT_IGNORE_SECURITY);
            return mod.getAssets().open(asset);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void startFlushScheduler() {
        if (flushScheduler != null) return;
        flushScheduler = Executors.newSingleThreadScheduledExecutor();
        flushScheduler.scheduleAtFixedRate(() -> {
            // 必须整体捕获：scheduleAtFixedRate 的任务一旦抛出未捕获异常，
            // 后续所有周期都会被取消，全局刷新永久停摆。
            try {
                // 1) 读配置（UI 侧修改）
                readConfig();
                // 2) 事件流文本
                String text;
                synchronized (eventLog) {
                    StringBuilder sb = new StringBuilder();
                    for (String s : eventLog) sb.append(s).append('\n');
                    text = sb.toString();
                }
                if (text.length() > 24000) text = text.substring(text.length() - 24000);
                // install 只在 Application.onCreate 上报一次；若当时模块处于 stopped，
                // insert 会失败且再无机会重试，首页永久显示"未收到模块上报/需重启高德"。
                // 每秒检查一次：缺失或版本不符才补报，避免无谓写入。
                ensureInstallReported();
                report(StatusProvider.STATUS_URI, "events", text);
                report(StatusProvider.STATUS_URI, "event", String.valueOf(eventCount.get()));
                report(StatusProvider.STATUS_URI, "tick", now());
                // 3) 数据流目录（所有捕获到的 eventType）
                report(StatusProvider.STREAMS_URI, "catalog", buildCatalog());
                report(StatusProvider.STREAMS_URI, "tick", now());
            } catch (Throwable t) {
                appendLog("FLUSH ERROR " + t);
            }
        }, 0, 1, TimeUnit.SECONDS);
    }

    /** 序列化所有数据流为 JSON 数组，供 UI 数据流管理页展示。 */
    private static String buildCatalog() {
        JSONArray arr = new JSONArray();
        // 先在 streams 锁内做快照，再在锁外序列化，避免持锁时嵌套调用 isSelected 造成锁顺序死锁
        java.util.List<StreamStat> snapshot = new java.util.ArrayList<>();
        synchronized (streams) {
            for (StreamStat st : streams.values()) {
                StreamStat copy = new StreamStat();
                copy.type = st.type;
                copy.source = st.source;
                copy.light = st.light;
                copy.count = st.count;
                copy.currentRemain = st.currentRemain;
                copy.sample = st.sample;
                copy.lastMs = st.lastMs;
                snapshot.add(copy);
            }
        }
        long nowMs = System.currentTimeMillis();
        for (StreamStat st : snapshot) {
            try {
                JSONObject o = new JSONObject();
                o.put("type", st.type);
                o.put("name", streamName(st.type));
                o.put("source", st.source);
                o.put("light", st.light);
                o.put("remain", st.currentRemain); // 当前读到的倒计时秒数，-1=无
                o.put("monitored", isSelected(st.type, st.source));
                o.put("sample", st.sample);
                o.put("ageSec", st.lastMs > 0 ? (nowMs - st.lastMs) / 1000L : -1);
                arr.put(o);
            } catch (Throwable ignored) {
            }
        }
        // 附加状态行：车机互联状态 / 接收器注册状态 / 配置
        JSONObject sys = new JSONObject();
        try {
            sys.put("type", -1);
            sys.put("name", "系统状态");
            synchronized (registered) {
                sys.put("receivers", String.join(",", registered));
            }
            synchronized (registered) {
                sys.put("carMode", registered.contains("vd1$a")); // 实际检测到车机互联
            }
            sys.put("mode", detectedMode());
            sys.put("activeType", activeStreamType);
            sys.put("clockOffsetSec", clockOffsetSec);
            sys.put("offsetMode", manualOffsetMode ? "manual" : "auto");
            sys.put("lightState", currentLightState);
            sys.put("gpsSpeedGate", gpsSpeedGate);
            sys.put("gpsSpeedLimitKmh", gpsSpeedLimitKmh);
            // 显示与播报判定用同一新鲜度标准：过期定位按“无有效速度”显示，
            // 避免首页显示低速却不播报的困惑。
            float speedKmh = freshMaxSpeedKmh();
            sys.put("gpsHasSpeed", speedKmh >= 0f);
            sys.put("gpsSpeedKmh", speedKmh);
            sys.put("scanAllStreams", scanAllStreams);
            sys.put("speakEnabled", speakEnabled);
            sys.put("voiceMode", voiceMode);
            synchronized (selectedStreams) {
                sys.put("selected", String.join(",", selectedStreams));
            }
        } catch (Throwable ignored) {
        }
        arr.put(sys);
        return arr.toString();
    }

    /** 手动校正模式：所有红绿灯流的显示与播报共用同一偏移。 */
    private static int applyManualOffset(int raw) {
        synchronized (HookMain.class) {
            if (manualOffsetMode && raw >= 0) return Math.max(0, raw + clockOffsetSec);
        }
        return raw;
    }

    /** 记录当前灯态，首页数字按灯态着色；相同状态不重复写。 */
    private static void setLightState(String state) {
        synchronized (HookMain.class) {
            if (!currentLightState.equals(state)) currentLightState = state;
        }
    }

    /** 记录某个红绿灯流当前读到的倒计时秒数。 */
    private static void setRemain(int type, int remain) {
        synchronized (streams) {
            StreamStat st = streams.get(type);
            if (st == null) {
                st = new StreamStat();
                st.type = type;
                st.light = true;
                st.source = "auto";
                streams.put(type, st);
            }
            st.currentRemain = remain;
            st.lastMs = System.currentTimeMillis();
        }
    }

    /** 当前实际工作模式（自动识别）。 */
    private static String detectedMode() {
        synchronized (registered) {
            if (registered.contains("vd1$a")) return "车机互联 (CarWith/vd1)";
            if (registered.contains("ke4$a")) return "手机导航 (ke4)";
        }
        return "自动检测中";
    }

    private static String streamName(int type) {
        switch (type) {
            case 26034: return "红绿灯状态/倒计时";
            case 26403: return "红绿灯相位表";
            case 26035: return "红绿灯(旧结构)";
            case 9020:  return "导航事件 9020";
            default:    return "事件 " + type;
        }
    }

    /**
     * 直接读取模块 SharedPreferences 文件（不再走 ContentProvider）。
     *
     * ContentProvider 依赖模块进程存活：模块若处于 stopped 状态（被强行停止或
     * 从未打开），系统不会拉起它，高德侧 query 失败，配置读不到。XSharedPreferences
     * 由 LSPosed 框架以高权限直接从磁盘读文件，跟模块进程是否存活、是否 stopped
     * 完全无关——无需 Activity 跳转，也不会被后台启动限制拦截。
     */
    private static XSharedPreferences cfgPrefs;      // LSPosed 管理路径（声明 xposedsharedprefs 后）
    private static XSharedPreferences cfgPrefsLegacy; // 老路径 /data/data/<pkg>/shared_prefs

    // 配置字段顺序，各读取路径共用
    private static final String[] CFG_KEYS = new String[]{
            "selected", "speakEnabled", "voiceMode", "clockOffsetMode",
            "clockOffsetSec", "gpsSpeedGate", "gpsSpeedLimitKmh", "allStreams"
    };

    /**
     * 读配置：三条路径逐字段合并，任意一条读到即用。
     *
     * 背景：真机上 hook 侧曾长期读不到配置，必须手动开一次模块 App 才生效——
     * 原因是不同 LSPosed 版本对模块 prefs 的存放路径处理不一致：
     *  - 有的把写入重定向到 LSPosed 管理目录（serviceClient.getPrefsPath）
     *  - 有的仍写在 /data/data/<pkg>/shared_prefs 老路径
     * XSharedPreferences 在文件不可读时不抛异常，只静默返回 null，单靠一条路径
     * 无法判断是真没配置还是读错了地方。这里同时读三处，逐字段取第一个非空值：
     *  1) XSP(pkg,name)  —— 声明 xposedsharedprefs 后走 LSPosed 管理路径
     *  2) XSP(File) 老路径 —— 覆盖未重定向写入的 LSPosed
     *  3) ContentProvider —— 模块进程存活时的最后兜底
     * 三条路径指向的通常是同一份配置，逐字段合并不会混用不同版本的值。
     */
    private static String[] loadConfigValues() {
        String[] out = new String[CFG_KEYS.length];

        // 路径 1：XSharedPreferences(pkg, name) —— 有 xposedsharedprefs meta 时走管理目录
        try {
            if (cfgPrefs == null) {
                cfgPrefs = new XSharedPreferences("com.example.amaplightvoice", "module_config");
            }
            cfgPrefs.reload();
            mergeXsp(out, cfgPrefs);
        } catch (Throwable t) {
            appendLog("XSP(managed) read failed: " + t);
        }

        // 路径 2：显式老路径文件，兼容把 prefs 写在 /data/data 下的 LSPosed/ROM
        if (!allFilled(out)) {
            try {
                if (cfgPrefsLegacy == null) {
                    File legacy = new File("/data/data/com.example.amaplightvoice/shared_prefs/module_config.xml");
                    if (!legacy.exists()) {
                        legacy = new File("/data/user/0/com.example.amaplightvoice/shared_prefs/module_config.xml");
                    }
                    cfgPrefsLegacy = new XSharedPreferences(legacy);
                }
                cfgPrefsLegacy.reload();
                mergeXsp(out, cfgPrefsLegacy);
            } catch (Throwable t) {
                appendLog("XSP(legacy) read failed: " + t);
            }
        }

        // 路径 3：ContentProvider —— 模块进程存活时可用，补齐前两条路径没读到的字段
        if (!allFilled(out) && ctx != null) {
            try (android.database.Cursor c = ctx.getContentResolver().query(
                    StatusProvider.CONFIG_URI, null, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    for (int i = 0; i < CFG_KEYS.length; i++) {
                        if (out[i] != null) continue;
                        int idx = c.getColumnIndex(CFG_KEYS[i]);
                        if (idx >= 0) {
                            String v = c.getString(idx);
                            if (v != null && v.length() > 0) out[i] = v;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** 把 XSP 中尚未取到的字段合并进 out（不覆盖已有值）。 */
    private static void mergeXsp(String[] out, XSharedPreferences prefs) {
        for (int i = 0; i < CFG_KEYS.length; i++) {
            if (out[i] != null) continue;
            String v = prefs.getString(CFG_KEYS[i], null);
            if (v != null && v.length() > 0) out[i] = v;
        }
    }

    private static boolean allFilled(String[] arr) {
        for (String s : arr) if (s == null) return false;
        return true;
    }

    /** 从配置读取用户勾选、播报开关、语音类型。 */
    private static void readConfig() {
        try {
            String[] vals = loadConfigValues();
            String sel = vals[0];
            String sp = vals[1];
            String vm = vals[2];
            String om = vals[3];
            String ov = vals[4];
            String ag = vals[5];
            String al = vals[6];
            String as = vals[7];

            // 读数校正：manual=用 UI 秒数（播报与监控共用），auto=原有自学习
            boolean manual = "manual".equals(om);
            int manualVal = DEFAULT_CLOCK_OFFSET_SEC;
            try {
                if (ov != null && ov.trim().length() > 0) {
                    manualVal = Integer.parseInt(ov.trim());
                }
            } catch (Throwable ignored) {
            }
            if (manualVal < -30 || manualVal > 30) manualVal = 0;
            synchronized (HookMain.class) {
                if (manual) {
                    manualOffsetSec = manualVal;
                    clockOffsetSec = manualVal;
                } else if (manualOffsetMode) {
                    // 切回自动：恢复默认基准，让 26034 重新学习
                    clockOffsetSec = DEFAULT_CLOCK_OFFSET_SEC;
                    authorityRemain = -1;
                }
                manualOffsetMode = manual;
            }
            synchronized (selectedStreams) {
                selectedStreams.clear();
                if (sel == null || sel.length() == 0) {
                    // 默认只监控红绿灯流，不在主页列出全部事件
                    selectedStreams.add("26034");
                    selectedStreams.add("26403");
                    selectedStreams.add("26035");
                } else if ("all".equals(sel)) {
                    selectedStreams.add("all");
                } else {
                    for (String p : sel.split(",")) {
                        String t = p.trim();
                        if (t.length() > 0) selectedStreams.add(t);
                    }
                }
            }
            // 仅识别到有效值时更新语音，空值/读取异常时保留上次选择，避免偶发回退到默认倒计时
            if (VOICE_DING.equals(vm)) voiceMode = VOICE_DING;
            else if (VOICE_GREENSOON.equals(vm)) voiceMode = VOICE_GREENSOON;
            else if (VOICE_COUNTDOWN.equals(vm)) voiceMode = VOICE_COUNTDOWN;
            speakEnabled = !"0".equals(sp); // 空/1 = 启用
            // GPS 门控与阈值写死在程序里，不读配置：避免冷启动配置读不到时退回
            // false 导致行驶中照播。ag/al 保留兼容读取但不覆盖固定值。
            // gpsSpeedGate 与 gpsSpeedLimitKmh 见字段定义处（true / 3km/h）。

            // 权威流被取消勾选时立即 relinquish，避免等 10 秒超时才换流。
            // 在锁内取判断结果，避免遍历与 UI/调度线程并发修改 selectedStreams。
            boolean relinquish;
            synchronized (selectedStreams) {
                relinquish = speakType > 0 && !selectedStreams.isEmpty()
                        && !selectedStreams.contains("all")
                        && !selectedStreams.contains("car") // car = 车机来源全部流，不按 type 排除
                        && !selectedStreams.contains(String.valueOf(speakType));
            }
            if (relinquish) {
                synchronized (HookMain.class) {
                    speakType = -1;
                    lastAnnouncedRemain = -1;
                }
            }

            boolean newScanAll = "1".equals(as);
            if (scanAllStreams && !newScanAll) {
                // 退出配置页：清掉配置页才采集的流，正常模式不再保留/处理它们。
                synchronized (streams) {
                    Iterator<Map.Entry<Integer, StreamStat>> it = streams.entrySet().iterator();
                    while (it.hasNext()) {
                        Map.Entry<Integer, StreamStat> e = it.next();
                        if (!isSelected(e.getKey(), e.getValue().source)) it.remove();
                    }
                }
            }
            scanAllStreams = newScanAll;

            if (!configLoaded) {
                configLoaded = true;
                appendLog("config loaded: speak=" + speakEnabled
                        + " voice=" + voiceMode + " selected=" + sel
                        + " gpsGate=" + gpsSpeedGate + " gpsLimit=" + gpsSpeedLimitKmh
                        + " offset=" + (manual ? "manual " : "auto ") + clockOffsetSec);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void appendLog(String line) {
        synchronized (eventLog) {
            eventLog.addLast(nowMs() + " " + line);
            while (eventLog.size() > 120) eventLog.removeFirst();
        }
    }

    private static void injectSequence(final String from) {
        try {
            final Handler h = new Handler(Looper.getMainLooper());
            h.postDelayed(() -> {
                try {
                    JSONObject fake = new JSONObject(
                            "{\"eventType\":26034,\"lightStatus\":3,\"countDownStatus\":5}");
                    eventCount.incrementAndGet();
                    parseLightJson(fake, from);
                } catch (Throwable ignored) {
                }
            }, 800L);
        } catch (Throwable ignored) {
        }
    }

    private static String prop(String name) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            return (String) XposedHelpers.callStaticMethod(sp, "get", name, "0");
        } catch (Throwable ignored) {
            return "0";
        }
    }

    private static String sample(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static String shortFrom(String f) {
        if (f == null) return "?";
        int i = f.lastIndexOf('.');
        return i >= 0 ? f.substring(i + 1) : f;
    }

    private static void report(android.net.Uri uri, String key, String value) {
        if (ctx == null) return;
        try {
            ContentValues values = new ContentValues();
            values.put(key, value);
            ctx.getContentResolver().insert(uri, values);
        } catch (Throwable ignored) {
        }
    }

    /** 定时补报 install：模块脱离 stopped 后自愈，避免首页永久"未收到上报"。 */
    private static void ensureInstallReported() {
        if (ctx == null) return;
        try (android.database.Cursor c = ctx.getContentResolver().query(
                StatusProvider.STATUS_URI, null, null, null, null)) {
            String cur = "";
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex("install");
                if (i >= 0) {
                    String v = c.getString(i);
                    cur = v == null ? "" : v;
                }
            }
            if (!cur.contains(VERSION)) {
                report(StatusProvider.STATUS_URI, "install", VERSION + " " + now());
            }
        } catch (Throwable ignored) {
            // stopped 状态下 query 会失败；模块恢复后下一秒自动重试
        }
    }

    private static String now() {
        return new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
    }

    private static String nowMs() {
        return new SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(new Date());
    }

    private static void log(String msg) {
        String line = TAG + ": " + msg;
        Log.d(TAG, msg);
        try {
            XposedBridge.log(line);
        } catch (Throwable ignored) {
        }
    }
}
