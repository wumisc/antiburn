package io.github.wumisc.antiburn;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.SparseArray;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import io.github.wumisc.antiburn.compat.XC_MethodHook;
import io.github.wumisc.antiburn.compat.XposedHelpers;
import io.github.wumisc.antiburn.compat.callbacks.XC_LoadPackage;

/**
 * 核心控制器：
 *  - hook SystemUI 状态栏窗口/导航栏视图，拿到视图引用
 *  - 周期切换 隐藏/显示（时长走配置）
 *  - 灭屏或前台 App 在白名单时暂停切换（白名单语义：名单内应用前台时不隐藏系统栏）
 */
public final class Controller {

    private static final String TAG = XposedInit.TAG;

    // v3.0.10 P1：相位边界仍由 remain 精确调度；此值仅决定离边界较远时最迟多久重读一次配置。
    private static final long MIN_TICK_MS = 3000L;

    // 目标视图
    private static volatile View statusView;   // 状态栏内容容器（status_bar_container 等）
    private static volatile View navView;      // 导航栏视图（NavigationBarView）
    private static volatile View notifyArea;   // 状态栏通知图标区（隐藏期间保留显示）
    /**
     * v3.7.3：锁屏 / AOD（息屏显示）时钟容器。由 View attach 与窗口重扫抓取，
     * 跟随状态栏同一藏显相位变透明，防止强开 AOD 的机型锁屏时钟长期固定烧屏。
     */
    private static volatile View keyguardClockView;
    private static long lastClockScanAt = 0L;
    private static final SparseArray<String> idNameCache = new SparseArray<>();

    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static boolean hidden = false;

    /**
     * v3.6.5：相位原点偏移（elapsedRealtime 基准）。0 = 未重锚，退回纯取模。
     * 用户一碰屏就前移，让「现在」落在显示段起点；见 {@link #onTouchWake()}。
     */
    private static volatile long phaseAnchor = 0L;
    /**
     * v3.6.20：触摸唤醒保持到何时（elapsedRealtime）。触摸后 touchGrace 秒内强制显示，
     * 与视频 App 里 TouchWake.holding() 的宽限口径一致。0 = 不在宽限中。
     */
    private static volatile long touchHoldUntil = 0L;
    /** v3.6.20：是否已挂上视频 App → SystemUI 的触摸信号广播接收器。 */
    private static BroadcastReceiver touchReceiver = null;
    private static Context touchReceiverCtx = null;
    /** 最近一次「点球隐」重置的 elapsedRealtime，压掉同一批触摸晚到的 WAKE 广播。 */
    private static volatile long lastTouchHideResetAt = 0L;
    private static int lastBallState = BallShow.MODE_OFF;
    private static boolean started = false;
    /** 热重载退役标记：一旦置位，本轮 tick 与重排全部退出，绝不再抢新一代的活。 */
    private static volatile boolean retired = false;
    private static long lastWlDiag = 0; // 白名单诊断日志节流
    /** v2.7.5：上一轮诊断签名。只有状态真的变了才立刻写一条，其余走 30 秒心跳。 */
    private static volatile String lastDiagSig = "";

    /**
     * v2.7.4：本模块亲手改成透明的子视图。
     *
     * <p>旧版恢复时把父容器的所有子视图一律 setAlpha(1)，会把 ROM 自己设成透明的
     * 装饰（如 Flyme 的挖孔黑边、HyperOS 的瞬时隐藏层）也一并点亮，看起来像
     * 「状态栏闪一下」。改成只还原我们改过的那批，别人的 alpha 不碰。</p>
     */
    private static final List<View> dimmed = new ArrayList<>();

    /** v3.4.38：连续读到「屏幕不交互」的轮数，用于灭屏判定去抖。 */
    private static int screenOffTicks = 0;

    /** 窗口视图被 SystemUI 重建后，重新抓取的节流时间戳 */
    private static long lastRescanAt = 0;
    /**
     * v3.4.36：抓不到窗口时的退避间隔。
     *
     * <p>真机里「整套开关都没反应」的用户，十有八九是容器 id 在这家 ROM 上根本不存在 ——
     * 旧版 `now - lastRescanAt &lt; 3000` 是固定 3 秒，于是 statusView 永远为 null，
     * 一整天 28800 次 rescanWindows()（反射遍历 WindowManagerGlobal 的全部 root）。
     * 现在找不到就 3→6→12→…→60 秒指数退避，抓到的瞬间立即复位到 3 秒。
     * 代价只是「ROM 更新后窗口重建」最多晚 1 分钟被重新发现。</p>
     */
    private static long rescanBackoffMs = 3000L;
    /** v3.4.36：状态栏已抓到、只缺导航栏时的慢速重试（手势导航本来就可能没有 navView）。 */
    private static long lastNavProbeAt = 0;
    /** v2.7.9：全局扫描「没找到容器」日志的节流，避免全 View attach 热回调刷屏 */
    private static long lastScanSkipAt = 0;

    /** 魅族 Flyme：状态栏布局与 AOSP 差异最大的一家，容器 id 优先级单独一套 */
    private static final boolean FLYME_ROM = detectFlyme();

    private Controller() {
    }

    static void init(XC_LoadPackage.LoadPackageParam lpparam) {
        retired = false;
        ClassLoader cl = lpparam.classLoader;
        // v2.7.6：识别 ColorOS / 其它可能移除 StatusBarWindowView 的 ROM，
        // 便于日志里直接确认「是不是走了全局扫描兜底」。
        String romKey = ((android.os.Build.MANUFACTURER + " " + android.os.Build.BRAND + " "
                + android.os.Build.DISPLAY).toLowerCase(java.util.Locale.ROOT));
        boolean colorOs = romKey.contains("oppo") || romKey.contains("coloros")
                || romKey.contains("realme") || romKey.contains("oneplus");
        XposedInit.diag("SYSINIT sdk=" + android.os.Build.VERSION.SDK_INT
                + " release=" + android.os.Build.VERSION.RELEASE
                + " brand=" + android.os.Build.BRAND + " device=" + android.os.Build.DEVICE
                + " flyme=" + FLYME_ROM + " coloros=" + colorOs
                + " base.os=" + (android.os.Build.VERSION.BASE_OS == null ? "?" : android.os.Build.VERSION.BASE_OS));

        // ---- v3.6.5：交互感知（状态栏 / 导航栏） ----
        // 用户摸屏就该立刻把状态栏导航栏放回来。SystemUI 有自己的一批 ViewRootImpl，
        // 触摸链路和宿主 App 完全一样，所以直接复用同一个 TouchWake。
        // 挂不上只是少了唤醒，周期隐藏照旧，不影响主功能。
        TouchWake.onTap = new Runnable() {
            @Override
            public void run() {
                onTouchWake();
            }
        };
        TouchWake.install(cl);

        // ---- 状态栏窗口 ----
        // v2.7.6：StatusBarWindowView 在 Android 14+ / 部分 OEM（ColorOS 等）上被移除或改名，
        // 即便类还能被 findClassIfExists 找到，onAttachedToWindow 也可能没有可精确匹配的签名。
        // 旧版这行 findAndHookMethod 直接抛出 NoSuchMethodError，异常发生在 hook「注册」阶段，
        // 一路冒泡冲出 init()，导致后面的导航栏 hook 与全局 View 兜底扫描全部没装上去——
        // 表现就是「模块注入了但完全不工作」。这里把「注册」也包住，
        // 单个目标失败绝不能影响其余 hook 安装；真正的兜底永远靠下面的全局 View 扫描。
        Class<?> winCls = XposedHelpers.findClassIfExists(
                "com.android.systemui.statusbar.window.StatusBarWindowView", cl);
        if (winCls != null) {
            try {
                XposedHelpers.findAndHookMethod(winCls, "onAttachedToWindow",
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                // Hook 回调里的异常会一路冒到宿主主线程：SystemUI 因此崩溃重启，
                                // LSPosed 连崩几次就把模块丢进安全模式（用户看到的是「莫名其妙
                                // 进了安全模式，所有模块都失效」）。宿主是别人的进程，
                                // 我们没有任何理由让它替我们崩。
                                try {
                                    View win = (View) param.thisObject;
                                    View bar = findStatusBarView(win);
                                    if (bar != null) {
                                        statusView = bar;
                                        findNotifyArea(bar);
                                        Log.i(TAG, "status bar view found: " + desc(bar));
                                    } else {
                                        // 兜底：找不到内容容器就用窗口本身（会连下拉面板一起隐藏，慎用）
                                        statusView = win;
                                        Log.w(TAG, "status_bar_container not found, fallback to window");
                                    }
                                    startCycle();
                                } catch (Throwable t) {
                                    hookFail("StatusBarWindowView.attach", t);
                                }
                            }
                        });
            } catch (Throwable t) {
                // 注册阶段失败（类在但方法找不到 / 不可 hook）：吞掉并继续，
                // 不能让它杀掉后续的导航栏 hook 和全局 View 兜底扫描。
                Log.w(TAG, "hook StatusBarWindowView failed, skip: " + t);
                XposedInit.diag("HOOK-SKIP StatusBarWindowView "
                        + t.getClass().getSimpleName()
                        + (t.getMessage() == null ? "" : ": " + t.getMessage()));
            }
        } else {
            Log.w(TAG, "StatusBarWindowView not found (use global scan fallback)");
        }

        // ---- 状态栏本体（Flyme 专用补充）----
        // Flyme 10/11 的状态栏布局仍源自 AOSP，但窗口类不一定叫 StatusBarWindowView；
        // PhoneStatusBarView 才是它真正的状态栏容器（魅族在它内部画时钟 mz_clock、
        // 环形电池与挖孔黑边）。抓到它以后整条栏的子视图才能逐个透明，
        // 而不是退化成「整窗透明、连下拉面板一起没了」。
        if (FLYME_ROM) {
            Class<?> psbCls = XposedHelpers.findClassIfExists(
                    "com.android.systemui.statusbar.phone.PhoneStatusBarView", cl);
            if (psbCls != null) {
                try {
                    XposedHelpers.findAndHookMethod(psbCls, "onAttachedToWindow",
                            new XC_MethodHook() {
                                @Override
                                protected void afterHookedMethod(MethodHookParam param) {
                                    try {
                                        View v = (View) param.thisObject;
                                        // 用「整条栏」替换掉更外层的窗口根；若当前抓到的
                                        // 已经是栏内更精确的容器（contents），则保留它。
                                        if (statusView == null || isDescendant(v, statusView)) {
                                            statusView = v;
                                            findNotifyArea(v);
                                            Log.i(TAG, "flyme status bar: " + desc(v));
                                            startCycle();
                                        }
                                    } catch (Throwable t) {
                                        hookFail("PhoneStatusBarView.attach", t);
                                    }
                                }
                            });
                } catch (Throwable t) {
                    Log.w(TAG, "hook PhoneStatusBarView failed", t);
                }
            } else {
                Log.w(TAG, "PhoneStatusBarView not found (flyme)");
            }
        }

        // ---- 导航栏（多候选，澎湃 4.0 类名可能不同）----
        Class<?> navCls = XposedHelpers.findClassIfExists(
                "com.android.systemui.navigationbar.NavigationBarView", cl);
        if (navCls != null) {
            try {
                XposedHelpers.findAndHookMethod(navCls, "onAttachedToWindow",
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                try {
                                    navView = (View) param.thisObject;
                                    Log.i(TAG, "nav view found (NavigationBarView): " + desc(navView));
                                    startCycle();
                                } catch (Throwable t) {
                                    hookFail("NavigationBarView.attach", t);
                                }
                            }
                        });
            } catch (Throwable t) {
                Log.w(TAG, "hook NavigationBarView failed", t);
            }
        } else {
            Log.w(TAG, "NavigationBarView not found");
        }

        // 候选2：NavigationBarFrame 容器，attach 后按 id 找 navigation_bar
        Class<?> frameCls = XposedHelpers.findClassIfExists(
                "com.android.systemui.navigationbar.NavigationBarFrame", cl);
        if (frameCls != null) {
            try {
                XposedHelpers.findAndHookMethod(frameCls, "onAttachedToWindow",
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                try {
                                    if (navView != null) {
                                        return;
                                    }
                                    View frame = (View) param.thisObject;
                                    View nb = findNavById(frame);
                                    navView = nb != null ? nb : frame;
                                    Log.i(TAG, "nav view found (NavigationBarFrame): " + desc(navView));
                                    startCycle();
                                } catch (Throwable t) {
                                    hookFail("NavigationBarFrame.attach", t);
                                }
                            }
                        });
            } catch (Throwable t) {
                Log.w(TAG, "hook NavigationBarFrame failed", t);
            }
        } else {
            Log.w(TAG, "NavigationBarFrame not found");
        }

        // 兜底3：全量扫描——任何 View attach 时按类名/id 识别导航栏与状态栏。
        // 无论澎湃把类改成什么名字（HyperOS3/4 差异）都能抓到。
        try {
            XposedHelpers.findAndHookMethod(View.class, "onAttachedToWindow",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            // 这是全 View 扫描：宿主里每一次 attach 都会进这里，
                            // 是全模块最热的回调，也是最该包住的那个。
                            try {
                                View v = (View) param.thisObject;
                                if (v == null) {
                                    return;
                                }
                                // v3.7.3：锁屏 / AOD 时钟（独立于状态栏/导航栏识别）
                                if (keyguardClockView == null && Config.keyguardClockOn) {
                                    if (isKeyguardClockNode(v)) {
                                        setKeyguardClockView(v);
                                    } else if (isKeyguardClockHost(v)) {
                                        View kc = findKeyguardClock(v, 0, new int[]{4000});
                                        if (kc != null) {
                                            setKeyguardClockView(kc);
                                        }
                                    }
                                }
                                // 导航栏
                                if (navView == null && isNavView(v)) {
                                    navView = v;
                                    Log.i(TAG, "nav view caught (View scan): " + desc(v));
                                    startCycle();
                                    return;
                                }
                                // 状态栏兜底：类名含 StatusBar（或资源 id 命中）且非导航。
                                // v2.7.6：ColorOS / 新 HyperOS 的状态栏根类名可能不含 "StatusBar"，
                                // 改为「类名 OR 资源 id」双识别；且 findStatusBarView 解析不到
                                // 内容容器时，直接用抓到的根视图作为状态栏（退化成整条栏透明，
                                // 仍可防烧屏），避免「找到了根却因 id 不在已知列表而放跑」。
                                if (statusView == null && isStatusBarWindow(v)) {
                                    // v2.7.9：绝不退化用 v 本身（可能只是单个图标 View）。
                                    // 从整棵窗口树按 id / 几何找真正的状态栏容器。
                                    View bar = findStatusBarContainer(v);
                                    if (bar != null && isPlausibleStatusBar(bar)) {
                                        statusView = bar;
                                        findNotifyArea(statusView);
                                        Log.i(TAG, "status bar view caught (View scan): " + desc(bar));
                                        XposedInit.diagForce("SYS status container " + desc(bar));
                                        startCycle();
                                    } else {
                                        // 保持 statusView=null，让后续 attach / 5 秒 RESCAN
                                        // / rescanWindows 继续找；节流，避免热回调刷屏。
                                        long nowSkip = SystemClock.elapsedRealtime();
                                        if (nowSkip - lastScanSkipAt > 3000L) {
                                            lastScanSkipAt = nowSkip;
                                            XposedInit.diag("SYS scan skip "
                                                    + v.getClass().getSimpleName()
                                                    + " (no status bar container in tree)");
                                        }
                                    }
                                }
                            } catch (Throwable t) {
                                hookFail("View.attach scan", t);
                            }
                        }
                    });
        } catch (Throwable t) {
            Log.w(TAG, "hook View.onAttachedToWindow failed", t);
        }

        // 保险：5 秒后若状态栏 / 导航栏还没抓全，主动枚举窗口根再试一次
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (statusView == null || navView == null) {
                    Log.w(TAG, "views missing after 5s, rescan: status=" + (statusView != null)
                            + " nav=" + (navView != null));
                    XposedInit.diagForce("SYS RESCAN 5s status=" + (statusView != null)
                            + " nav=" + (navView != null));
                    lastRescanAt = 0;
                    checkViewsAlive();
                }
            }
        }, 5000);

        // v3.2.7：焦点通知 / 超级岛联动入口。装不上只影响联动，不影响主周期。
        try {
            IslandWatch.init(cl);
        } catch (Throwable t) {
            hookFail("IslandWatch.init", t);
        }
    }

    /**
     * 在状态栏窗口内找"图标内容"视图（时钟/信号/电池等）。
     * 只隐藏这一层，左右两侧的下拉把手保留，下拉通知栏/控制中心不受影响。
     * 候选 id 链：status_bar_contents → status_bar_icons → notification_icon_area
     * 找不到再退到 status_bar 内容层；最后才退到整窗。
     */
    private static View findStatusBarView(View root) {
        try {
            // v2.7.4：Flyme 优先整条 PhoneStatusBarView（id=status_bar）。
            // 魅族把时钟（mz_clock）、环形电池放在 status_bar_contents 之外，
            // 只抓 contents 会剩下半条栏继续烧屏；抓整条再按「通知区路径」保留通知，
            // 既不误伤通知，又能把时钟 / 电量 / 信号一起透明掉。
            // 不再把 notification_icon_area 当状态栏候选：它是通知图标区本身，
            // 选中它等于「只隐藏通知、留下时钟」，与设计意图正好相反。
            // v2.7.9：补 ColorOS 15 / Oplus / 一加可能改名的状态栏容器 id。
            // AOSP 14+ 把状态栏窗口拆成多段后，status_bar_contents 未必还在，
            // 多列几个候选比「找不到就退化用叶子」稳妥得多。
            String[] iconIds = FLYME_ROM
                    ? new String[]{"status_bar", "mz_status_bar", "status_bar_contents",
                    "status_bar_icons", "status_bar_container", "phone_status_bar"}
                    // 只列「整条栏」级容器；不收 system_icons / status_bar_start_side
                    // 这类局部区域，否则会抓成半条栏（右侧图标区）继续烧左侧时钟。
                    : new String[]{"status_bar_contents", "status_bar_icons", "status_bar",
                    "status_bar_container", "phone_status_bar", "oplus_status_bar",
                    "mz_status_bar"};
            for (String id : iconIds) {
                int rid = idOf(root, id);
                Log.i(TAG, "probe id " + id + " -> " + rid);
                if (rid != 0) {
                    View v = root.findViewById(rid);
                    if (v != null) {
                        Log.i(TAG, "status container " + id + ": " + desc(v)
                                + " children=" + vChildNames(v));
                        return v;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "find by id error", t);
        }
        return null;
    }

    /**
     * v2.7.9 真机修复（OPPO Find X8s+ / ColorOS 15 / Android 15）。
     *
     * <p>日志实锤：{@code sv=SingleBindableStatusBarIconView@0.0 dim=0} ——
     * 周期在跑、{@code setAlpha(0)} 也真的生效（alpha 从 1.0 变 0.0），
     * 屏幕却毫无变化。原因是全局 View 扫描把 ColorOS 承载「单个状态栏图标」
     * 的 {@code SingleBindableStatusBarIconView} 当成了整条状态栏：
     * 它类名含 "StatusBar"、又比真正的窗口根更早 attach，旧版
     * {@code isStatusBarWindow()} 直接放行，再被「退化用根视图」把它设成
     * statusView。结果只透明了几十像素宽的一个图标。</p>
     *
     * <p>所以：既不是临时 root / LSPosed 权限不够，也不是 ROM 隐藏不了，
     * 是抓错了对象。这里改成从<b>整棵窗口树</b>找真正的容器：先按 id，
     * 再按几何（横贯全屏、贴顶、矮条、ViewGroup、非图标类）兜底。
     * 找不到就返回 null，绝不退化用叶子 View。</p>
     */
    private static View findStatusBarContainer(View v) {
        if (v == null) {
            return null;
        }
        View root = v.getRootView();
        View byId = findStatusBarView(root != null ? root : v);
        if (byId == null && root != null && root != v) {
            byId = findStatusBarView(v);
        }
        // 只接受「整条栏」级容器。某些 ROM 只剩 status_bar_icons 这类局部区域 id，
        // 宽度不足屏宽 40%：直接返回会被 checkViewsAlive 每轮判不合格丢弃，
        // 形成「重扫→命中→丢弃」空转。不合格就继续走几何兜底找横贯全屏的那条。
        if (byId != null && isPlausibleStatusBar(byId)) {
            return byId;
        }
        // id 一个都不认 / 命中的是局部区域：按几何找状态栏那条横贯全屏的窄条
        return findBarByGeometry(root != null ? root : v);
    }

    /** 明确的「图标 / 单项 / 通知 / 锁屏条」类名，绝不可能是整条状态栏容器。
     *  用简单类名，避免包名里恰好带这些词造成误伤。 */
    private static boolean isIconLike(View v) {
        String n = v.getClass().getSimpleName();
        String[] bad = {"Icon", "Bindable", "Single", "Item", "Dot", "Wifi", "Battery",
                "Clock", "Network", "Signal", "Mobile", "Slice", "Chip", "Logo",
                "Operator", "Carrier", "Keyguard", "HeadsUp", "Notification"};
        for (String b : bad) {
            if (n.contains(b)) {
                return true;
            }
        }
        return false;
    }

    // ---------- P-1：heads-up 横幅可达性守卫（纯加性，仅"少藏"） ----------
    /** heads-up 子树扫描深度上限：真机 dump sv 子树后如更深再上调（H5 前置证据）。 */
    private static final int HEADS_UP_SCAN_MAX_DEPTH = 6;
    /** 降级路径里静态图标的递归深度上限。 */
    private static final int ICON_SCAN_MAX_DEPTH = 4;

    /**
     * P-1 heads-up 容器自身判定（只读）。覆盖 AOSP/OEM 常见类名 + 资源 id 兜底。
     * 交叉引用（N2）：isIconLike 把 "Notification" 当"否决整栏"词；这里是"识别横幅以豁免"，
     * 二者判据用途不同，勿"统一"掉任一处。
     */
    static boolean isHeadsUpContainer(View v) {
        if (v == null) {
            return false;
        }
        String n = v.getClass().getSimpleName();
        if (n.contains("HeadsUp") || n.contains("Headsup")
                || n.contains("HeadsUpNotificationView")
                || n.contains("HeadsUpNotificationContainer")
                || n.contains("HeadsUpStatusBarView")
                || n.contains("NotificationShade")) {
            return true;
        }
        try {
            int id = v.getId();
            if (id != android.view.View.NO_ID) {
                String idName = v.getResources().getResourceEntryName(id);
                if (idName != null && (idName.contains("heads_up") || idName.contains("headsup"))) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * P-1 修复（v3.0.14）：heads-up 容器是否「此刻真的在显示横幅」（纯显示判据，不含类型识别）。
     *
     * <p>旧实现只按类名 / 资源 id 判存在，不看是否真的在显示。状态栏图标条里常驻一个
     * 空的 heads-up 占位节点（HeadsUpStatusBarView / HeadsUpNotificationContainer 的空壳），
     * 于是整条状态栏被永久误判为「有横幅」，偏移与隐藏被无条件跳过 ——
     * 等于用牺牲全部防烧屏功能换来微信通知正常。</p>
     *
     * <p>真显示判据（须全部满足，任一不满足即视为空占位）：</p>
     * ① 自身 VISIBLE 且 isShown()（祖先链可见、已 attach）；② 宽高均 &gt; 0；
     * ③ 自身 alpha &gt; 0；④ 是 ViewGroup 时至少有一个可见且有尺寸的子节点。
     * 类型命中由调用方 {@link #isHeadsUpContainer} 先行判定。
     * 只读不写；任何异常一律按「未显示」处理，绝不让守卫本身把 UI 线程写崩。
     */
    static boolean isHeadsUpVisible(View v) {
        if (v == null) {
            return false;
        }
        try {
            if (v.getVisibility() != View.VISIBLE || !v.isShown()) {
                return false;
            }
            if (v.getWidth() <= 0 || v.getHeight() <= 0) {
                return false;
            }
            if (v.getAlpha() <= 0.01f) {
                return false;
            }
            if (v instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) v;
                boolean hasContent = false;
                for (int i = 0; i < g.getChildCount(); i++) {
                    View c = g.getChildAt(i);
                    if (c != null && c.getVisibility() == View.VISIBLE
                            && c.getWidth() > 0 && c.getHeight() > 0
                            && c.getAlpha() > 0.01f) {
                        hasContent = true;
                        break;
                    }
                }
                if (!hasContent) {
                    return false;      // 空容器：只有壳没有内容 → 不是正在显示的横幅
                }
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * P-1 祖先链守卫：v 自身或其子树（深度 ≤ HEADS_UP_SCAN_MAX_DEPTH）有
     * 「正在显示」的 heads-up 则返回 true。只读不写。
     *
     * <p>v3.0.14 起不再以「节点存在」为判据，改用「类型识别 + 真显示」双重判定
     * （{@link #isHeadsUpContainer} &amp;&amp; {@link #isHeadsUpVisible}）——
     * 空的常驻占位节点不再把整条状态栏钉成「有横幅」，横幅真正弹出时仍完整保护
     * 其整条祖先链（INV-1）。</p>
     */
    static boolean containsHeadsUp(View v, int depth) {
        if (v == null) {
            return false;
        }
        // 类型识别仍由 isHeadsUpContainer 负责；此处额外要求「真的在显示」，
        // 否则状态栏图标条里的空占位节点会把整条栏误判成「有横幅」。
        if (isHeadsUpContainer(v) && isHeadsUpVisible(v)) {
            return true;
        }
        if (depth >= HEADS_UP_SCAN_MAX_DEPTH || !(v instanceof android.view.ViewGroup)) {
            return false;
        }
        android.view.ViewGroup g = (android.view.ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            if (containsHeadsUp(g.getChildAt(i), depth + 1)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 抓到的 statusView 是否合格（自愈用）。
     *
     * <p>刻意<b>不用</b>类名黑名单：按 id 找到的合法容器（如 StatusBarIconContainer、
     * NotificationIconArea）类名同样含 "Icon"/"Notification"，用类名否决会把它们
     * 误杀成「每轮丢弃、永远抓不到」。这里只用两个与命名无关的硬判据：</p>
     * ① 必须是 ViewGroup（单个图标 View 是叶子）；
     * ② 已 layout 时宽度必须接近屏宽——状态栏横贯全屏，单个图标只有几十 px。
     * width=0（attach 早期还没量过）时先信任，等 layout 后下一轮再判。
     */
    private static boolean isPlausibleStatusBar(View v) {
        if (v == null || !(v instanceof android.view.ViewGroup)) {
            return false;
        }
        try {
            int w = v.getWidth();
            if (w > 0) {
                int sw = v.getResources().getDisplayMetrics().widthPixels;
                if (sw > 0 && w < sw * 0.4f) {
                    return false; // 太窄 = 某个图标 / 侧边小容器，不是整条栏
                }
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    /** 几何兜底：在窗口树里找「横贯全屏 + 贴顶 + 矮条」的 ViewGroup。
     *  状态栏就是这样一条，单个图标不是。attach 早期 width 可能为 0，
     *  那时返回 null，交给 5 秒后的 rescanWindows（此时已 layout）再找。 */
    private static View findBarByGeometry(View root) {
        if (!(root instanceof android.view.ViewGroup)) {
            return null;
        }
        try {
            int sw = root.getResources().getDisplayMetrics().widthPixels;
            if (sw <= 0) {
                return null;
            }
            View best = null;
            int bestTop = Integer.MAX_VALUE;
            java.util.ArrayDeque<View> q = new java.util.ArrayDeque<>();
            q.add(root);
            int visited = 0;
            while (!q.isEmpty() && visited < 500) {
                View v = q.poll();
                if (v == null) {
                    continue;
                }
                visited++;
                if (v instanceof android.view.ViewGroup) {
                    int w = v.getWidth();
                    int h = v.getHeight();
                    int[] loc = new int[2];
                    try {
                        v.getLocationOnScreen(loc);
                    } catch (Throwable ignored) {
                    }
                    // 贴顶(loc[1]<=4)、横贯全屏、高度不超过 220px（状态栏量级）
                    if (w >= (int) (sw * 0.8f) && h > 0 && h <= 220
                            && loc[1] <= 4 && loc[1] < bestTop && !isIconLike(v)) {
                        best = v;
                        bestTop = loc[1];
                    }
                    android.view.ViewGroup g = (android.view.ViewGroup) v;
                    for (int i = 0; i < g.getChildCount(); i++) {
                        q.add(g.getChildAt(i));
                    }
                }
            }
            return best;
        } catch (Throwable t) {
            Log.w(TAG, "geometry scan failed", t);
            return null;
        }
    }

    /**
     * 按 id 名解析资源，兼容自定义 ROM 换包名。
     *
     * <p>旧版只查 {@code com.android.systemui}。多数 ROM 没问题，但主题 / 换肤后的
     * SystemUI 可能把资源代理到自己的包，Flyme 的部分组件（com.flyme.systemuitools）
     * 也是独立包。多试几个包名比「找不到就退化成整窗透明」稳妥。</p>
     */
    private static int idOf(View root, String name) {
        Resources r = root.getResources();
        String own = null;
        try {
            Context c = root.getContext();
            own = c == null ? null : c.getPackageName();
        } catch (Throwable ignored) {
        }
        String[] pkgs = {"com.android.systemui", own, "com.meizu.flyme.systemui"};
        for (String p : pkgs) {
            if (p == null || p.isEmpty()) {
                continue;
            }
            try {
                int rid = r.getIdentifier(name, "id", p);
                if (rid != 0) {
                    return rid;
                }
            } catch (Throwable ignored) {
            }
        }
        return 0;
    }

    /** 打印子视图 id/类名，便于定位灵动岛等特殊视图 */
    private static String vChildNames(View v) {
        if (!(v instanceof android.view.ViewGroup)) {
            return "not-a-group";
        }
        android.view.ViewGroup g = (android.view.ViewGroup) v;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            sb.append('[').append(c.getClass().getSimpleName()).append(' ')
                    .append(c.getId()).append("] ");
        }
        return sb.toString();
    }

    /** 按 id 在导航栏容器里找 navigation_bar 视图 */
    private static View findNavById(View root) {
        try {
            int rid = idOf(root, "navigation_bar");
            if (rid != 0) {
                View v = root.findViewById(rid);
                if (v != null) {
                    return v;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "findNavById error", t);
        }
        return null;
    }

    /** 按类名/id 判断是否为导航栏视图（排除状态栏相关类）。
     *  v3.2.1：Pixel 真机 nv=none —— AOSP 16 的导航栏可能挂在别的类名下，
     *  只认 "NavigationBar" 会全落空。补 NavBar 类名与资源名（navigation_bar /
     *  nav_bar / navigation_bar_container）两条识别，仍是精确词、不做模糊匹配。 */
    private static boolean isNavView(View v) {
        String n = v.getClass().getName();
        if ((n.contains("NavigationBar") || n.contains("NavBarView"))
                && !n.contains("StatusBar")) {
            return true;
        }
        try {
            int id = v.getId();
            if (id != View.NO_ID) {
                String e = v.getResources().getResourceEntryName(id);
                if (e != null && (e.equals("navigation_bar") || e.equals("nav_bar")
                        || e.equals("navigation_bar_container"))) {
                    return true;
                }
            }
            int rid = idOf(v, "navigation_bar");
            if (rid != 0 && v.getId() == rid) {
                return true;
            }
        } catch (Throwable t) {
            // ignore
        }
        return false;
    }

    /** 判断是否状态栏窗口根，用于 View 扫描兜底。
     *  v2.7.6：识别条件从「纯类名」扩展为「类名 OR 资源 id」——
     *  ColorOS / 新 HyperOS 的状态栏根可能叫别的名字（如 SuperStatusBarView、
     *  KeyguardStatusBarView 之外的自定义根），但资源 id 仍沿用 AOSP 的
     *  status_bar / phone_status_bar / status_bar_container 等，按 id 命中更稳。 */
    private static boolean isStatusBarWindow(View v) {
        // v2.7.9：先排除图标 / 单项 / 通知 / 锁屏条。ColorOS 15 的
        // SingleBindableStatusBarIconView 类名含 "StatusBar"，旧版会把它
        // 误判成窗口根（真机日志 sv=...IconView@0.0 实锤）。
        if (v == null || isIconLike(v) || !(v instanceof android.view.ViewGroup)) {
            return false;
        }
        String n = v.getClass().getName();
        if (n.contains("StatusBar") && !n.contains("NavigationBar")) {
            return true;
        }
        // 次选：按资源 id 识别（排除通知图标区本身，避免把通知节点当状态栏根）
        try {
            int id = v.getId();
            if (id != android.view.View.NO_ID) {
                String name = v.getResources().getResourceEntryName(id);
                if (name != null && (name.equals("status_bar")
                        || name.equals("phone_status_bar")
                        || name.equals("status_bar_container")
                        || name.equals("mz_status_bar"))) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 查找状态栏内"通知图标区"（隐藏状态栏静态元素时保留它，让通知照常可见） */
    private static void findNotifyArea(View root) {
        notifyArea = null;
        if (root == null) {
            return;
        }
        // 优先按 id 找：AOSP 的 notification_icon_area 常常嵌在 left_side 里，
        // 只扫直接子节点永远扫不到，于是「保留通知」实际变成了「整条栏全隐藏」。
        for (String id : new String[]{"notification_icon_area", "notificationIcons",
                "status_bar_notification_icons"}) {
            int rid = idOf(root, id);
            if (rid != 0) {
                View v = root.findViewById(rid);
                if (v != null) {
                    notifyArea = v;
                    Log.i(TAG, "notify area by id " + id + ": " + desc(v));
                    return;
                }
            }
        }
        // 次选：按类名递归找（限制深度，避免把下拉面板里的通知行当成图标区）
        notifyArea = findNotificationNode(root, 0);
        if (notifyArea != null) {
            Log.i(TAG, "notify area by class: " + desc(notifyArea));
        }
    }

    private static View findNotificationNode(View v, int depth) {
        if (depth > 3 || !(v instanceof android.view.ViewGroup)) {
            return null;
        }
        // 交叉引用（N2）：isIconLike 把 "Notification" 当"否决整栏"词；此处是
        // "识别通知图标区"的正向判据，两者用途不同，勿统一。
        android.view.ViewGroup g = (android.view.ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (containsHeadsUp(c, 0)) {          // P-1：横幅及其祖先一律跳过（R3）
                continue;
            }
            String n = c.getClass().getName();
            boolean iconArea = n.contains("NotificationIcon") || n.contains("NotificationIcons")
                    || n.contains("NotificationIconArea");
            if (iconArea) {
                return c;
            }
            View deep = findNotificationNode(c, depth + 1);
            if (deep != null) {
                return deep;
            }
        }
        return null;
    }

    private static String desc(View v) {
        if (v == null) {
            return "null";
        }
        return v.getClass().getSimpleName() + " id=" + v.getId()
                + " pkg=" + (v.getContext() != null ? v.getContext().getPackageName() : "?");
    }

    /**
     * Hook 回调里的异常兜底：记一条 logcat + 一条 diag，然后咽掉。
     *
     * <p>必须是 Throwable 而不是 Exception —— 宿主 View 里出现的
     * LinkageError / StackOverflowError / OOM 同样会把 SystemUI 打崩，
     * 而这三种在「模块被安全模式禁用」的现场里最常见。</p>
     */
    private static void hookFail(String where, Throwable t) {
        Log.w(TAG, "hook callback failed: " + where, t);
        try {
            XposedInit.diag("HOOK FAIL " + where + " "
                    + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage()));
        } catch (Throwable ignored) {
        }
    }

    private static void startCycle() {
        if (started) {
            return;
        }
        started = true;
        Log.i(TAG, "cycle started");
        handler.removeCallbacks(cycleRunnable);
        scheduleCycle(1000);
    }

    /** v2.7.3：本轮是否已排下一次，供 finally 判断要不要兜底重排。 */
    private static volatile boolean cycleScheduled = false;

    /**
     * v3.6.5：可重锚相位，口径与 DouyinHook 同名方法一致。
     *
     * <p>3.2.34 起状态栏也用「单调时钟对周期取模」，好处是四端逐秒对齐，
     * 代价是用户伸手的那一刻无法让开。重锚后「碰屏 = 显示段起点」，
     * 用户不动手时锚点不动，隐藏段依然严格等长。</p>
     */
    private static long phasePos(long now, long hideMs, long showMs) {
        long period = hideMs + showMs;
        if (period <= 0L) {
            return 0L;
        }
        long a = phaseAnchor;
        long t = a == 0L ? now : now - a;
        if (t < 0L) {
            t = 0L;
        }
        return t % period;
    }

    /**
     * v3.6.5：用户触摸了屏幕 —— 把相位钉到显示段起点，并立刻让 tick 重算一次。
     *
     * <p>不在这里直接 {@code applyShow()}：那条路径依赖 statusView / navView 的
     * 当前持有状态，交给 tick 统一处理才不会出现「拿的是上一窗口的引用」。
     * 重排 0 延时即可，本回调本身就在主线程，不会与 tick 并发。</p>
     */
    private static void onTouchWake() {
        int grace = Config.touchGrace;
        if (grace <= 0) {
            return;
        }
        try {
            long hid = Math.max(1, Config.hideSec) * 1000L;
            phaseAnchor = SystemClock.elapsedRealtime() - hid;
            // v3.6.20：宽限期和视频 App 的 TouchWake.holding() 对齐。
            // 旧版只重锚相位，实际只看显示段 showSec；用户把宽限设成 15 秒时
            // 状态栏会在显示段（默认 10 秒）结束后提前藏回去，和文案对不上。
            long until = SystemClock.elapsedRealtime() + grace * 1000L;
            if (until > touchHoldUntil) {
                touchHoldUntil = until;
            }
            handler.removeCallbacks(cycleRunnable);
            scheduleCycle(0);
        } catch (Throwable t) {
            Log.e(TAG, "touch wake failed", t);
        }
    }

    /**
     * v3.6.20：挂上视频 App 发来的触摸唤醒广播。
     *
     * <p>SystemUI 自己的 TouchWake 只覆盖状态栏 / 导航栏窗口本身的触摸；视频画面里的
     * 触摸事件属于视频 App 的 ViewRootImpl，SystemUI 收不到，必须靠显式广播跨进程通知。
     * 只接受本模块签名（常量 action + 四家包名白名单），收到后按当前配置门控再唤醒。</p>
     */
    private static void ensureTouchReceiver(View v) {
        if (touchReceiver != null || v == null) {
            return;
        }
        try {
            Context c = v.getContext().getApplicationContext();
            if (c == null) {
                c = v.getContext();
            }
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    try {
                        if (intent == null || !TouchSignal.ACTION.equals(intent.getAction())) {
                            return;
                        }
                        String pkg = intent.getStringExtra(TouchSignal.EXTRA_PKG);
                        if (!VideoApps.isTarget(pkg)) {
                            return;
                        }
                        int kind = intent.getIntExtra(TouchSignal.EXTRA_KIND,
                                TouchSignal.KIND_WAKE);
                        long ts = intent.getLongExtra(TouchSignal.EXTRA_TS, 0L);
                        if (kind == TouchSignal.KIND_HIDE_RESET) {
                            // 悬浮球点「隐」：立即清触摸宽限、相位钉到隐藏段起点，
                            // 与 BallShow HIDE_RESET 双保险（广播先到，文件信号兜底）。
                            long now = SystemClock.elapsedRealtime();
                            lastTouchHideResetAt = Math.max(lastTouchHideResetAt, now);
                            BallShow.invalidateCacheForHideReset();
                            phaseAnchor = now;
                            touchHoldUntil = 0L;
                            handler.removeCallbacks(cycleRunnable);
                            scheduleCycle(0);
                            return;
                        }
                        if (Config.touchGrace <= 0 || !Config.touchBars) {
                            return;
                        }
                        if (ts > 0L && ts <= lastTouchHideResetAt) {
                            return;
                        }
                        onTouchWake();
                    } catch (Throwable ignored) {
                    }
                }
            };
            IntentFilter f = new IntentFilter(TouchSignal.ACTION);
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                c.registerReceiver(r, f, Context.RECEIVER_EXPORTED);
            } else {
                c.registerReceiver(r, f);
            }
            touchReceiver = r;
            touchReceiverCtx = c;
            XposedInit.diagForce("SYS TOUCH-RX ok action=" + TouchSignal.ACTION);
        } catch (Throwable t) {
            XposedInit.diag("SYS TOUCH-RX fail " + t);
        }
    }

    /** 热重载/退役时注销广播接收器，避免旧一代继续响应触摸。 */
    private static void releaseTouchReceiver() {
        BroadcastReceiver r = touchReceiver;
        Context c = touchReceiverCtx;
        touchReceiver = null;
        touchReceiverCtx = null;
        touchHoldUntil = 0L;
        lastTouchHideResetAt = 0L;
        if (r != null && c != null) {
            try {
                c.unregisterReceiver(r);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 唯一周期调度入口，避免多路径重复排队。 */
    private static void scheduleCycle(long delayMs) {
        if (retired) {
            return;
        }
        cycleScheduled = true;
        handler.postDelayed(cycleRunnable, delayMs);
    }

    /** v3.4.36：连续失败次数与退避，防止「每轮都炸」时 2 秒一次无限空转。 */
    private static int tickFailStreak = 0;
    /** 连续 3 次异常后的重排间隔（30 秒）。 */
    private static final long TICK_BACKOFF_MS = 30000L;
    /** 退避状态只播报一次，避免异常本身把日志刷满。 */
    private static boolean tickBackoffLogged = false;

    private static final Runnable cycleRunnable = new Runnable() {
        @Override
        public void run() {
            cycleScheduled = false;
            try {
                tick();
                tickFailStreak = 0;
                tickBackoffLogged = false;
            } catch (Throwable t) {
                Log.e(TAG, "tick error", t);
                tickFailStreak++;
                // v3.4.36：原来这里无论失败几次都固定 2 秒重排 —— 只要有一处 View 被回收、
                // 某家 ROM 的方法签名对不上，就会变成「2 秒一次抛异常 + 写一条诊断」的
                // 永久空转（一天 43200 次），既费电又把真正的日志挤掉。
                // 现在连续 3 次失败降到 30 秒一轮，且只在进入退避时记一条。
                if (tickFailStreak >= 3) {
                    if (!tickBackoffLogged) {
                        tickBackoffLogged = true;
                        XposedInit.diagForce("SYS TICK BACKOFF streak=" + tickFailStreak
                                + " last=" + t.getClass().getSimpleName());
                    }
                } else {
                    XposedInit.diag("SYS TICK ERROR " + t);
                }
            } finally {
                // v2.7.3 核心修复：SystemUI 侧同样不能让一次异常停掉整个周期，
                // 否则状态栏 / 导航栏的隐藏与像素微移会永久静止。
                if (retired) {
                    return;
                }
                if (!cycleScheduled && handler != null) {
                    if (tickFailStreak >= 3) {
                        scheduleCycle(TICK_BACKOFF_MS);
                    } else {
                        scheduleCycle(2000);
                    }
                }
            }
        }
    };

    // ---------- v3.7.3：锁屏 / AOD 时钟防烧屏 ----------

    private static String idNameCached(View v, int id) {
        if (id == View.NO_ID) {
            return "";
        }
        String n = idNameCache.get(id);
        if (n != null) {
            return n;
        }
        try {
            n = v.getResources().getResourceName(id);
        } catch (Throwable ignored) {
            n = "";
        }
        if (n == null) {
            n = "";
        }
        idNameCache.put(id, n);
        return n;
    }

    /** 精确命中时钟节点：类名/资源 id 含 keyguard_clock、aod_clock、lockscreen_clock 等。 */
    private static boolean isKeyguardClockNode(View v) {
        if (v == null) {
            return false;
        }
        try {
            String cls = v.getClass().getName().toLowerCase(Locale.ROOT);
            String idn = idNameCached(v, v.getId()).toLowerCase(Locale.ROOT);
            if (cls.contains("keyguardclock") || cls.contains("aodclock")
                    || cls.contains("lockscreenclock") || cls.contains("dozeclock")) {
                return true;
            }
            if (idn.contains("keyguard_clock") || idn.contains("aod_clock")
                    || idn.contains("lockscreen_clock") || idn.equals("lock_clock")
                    || idn.contains("lock_screen_clock")) {
                return true;
            }
            // 泛类名兜底：类名带 clock，且所在窗口/容器明显属于锁屏/AOD。
            if (cls.contains("clock")) {
                String low = cls + " " + idn + " " + windowHint(v);
                if (low.contains("keyguard") || low.contains("aod") || low.contains("doze")
                        || low.contains("lockscreen")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static String windowHint(View v) {
        StringBuilder sb = new StringBuilder();
        View cur = v;
        for (int i = 0; i < 6 && cur != null; i++) {
            sb.append(cur.getClass().getName()).append(' ');
            int id = cur.getId();
            if (id != View.NO_ID) {
                sb.append(idNameCached(cur, id)).append(' ');
            }
            android.view.ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    /** 可能是锁屏 / AOD 窗口根或入口容器，值得在它 attach 时扫一次子树。 */
    private static boolean isKeyguardClockHost(View v) {
        if (v == null) {
            return false;
        }
        try {
            String cls = v.getClass().getName().toLowerCase(Locale.ROOT);
            String idn = idNameCached(v, v.getId()).toLowerCase(Locale.ROOT);
            String s = cls + " " + idn;
            return s.contains("keyguardstatusview") || s.contains("keyguard_root")
                    || s.contains("keyguardroot") || s.contains("notification_shade")
                    || s.contains("notification_shade_window") || s.contains("aodwindow")
                    || s.contains("aod_window") || s.contains("aodview")
                    || s.contains("dozemachine") || s.contains("dozeview");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static View findKeyguardClock(View v, int depth, int[] budget) {
        if (v == null || depth > 40 || budget[0] <= 0) {
            return null;
        }
        budget[0]--;
        if (isKeyguardClockNode(v)) {
            return v;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View c = findKeyguardClock(g.getChildAt(i), depth + 1, budget);
                if (c != null) {
                    return c;
                }
            }
        }
        return null;
    }

    private static void setKeyguardClockView(View v) {
        if (v == null || v == keyguardClockView) {
            return;
        }
        keyguardClockView = v;
        XposedInit.diagForce("KCLOCK found " + desc(v));
    }

    private static void scanKeyguardClock() {
        lastClockScanAt = SystemClock.elapsedRealtime();
        try {
            if (statusView != null) {
                View c = findKeyguardClock(statusView.getRootView(), 0, new int[]{6000});
                if (c != null) {
                    setKeyguardClockView(c);
                    return;
                }
            }
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object inst = wmg.getMethod("getInstance").invoke(null);
            Field f = wmg.getDeclaredField("mViews");
            f.setAccessible(true);
            Object raw = f.get(inst);
            if (raw instanceof List) {
                for (Object o : new ArrayList<>((List<?>) raw)) {
                    if (o instanceof View) {
                        View c = findKeyguardClock((View) o, 0, new int[]{6000});
                        if (c != null) {
                            setKeyguardClockView(c);
                            return;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 当前是否处于 AOD / 息屏显示（Display 状态为 DOZE / DOZE_SUSPEND）。 */
    private static boolean isAodShowing() {
        try {
            View ref = keyguardClockView != null ? keyguardClockView : statusView;
            if (ref == null) {
                return false;
            }
            android.hardware.display.DisplayManager dm =
                    (android.hardware.display.DisplayManager) ref.getContext()
                            .getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) {
                return false;
            }
            android.view.Display d = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
            if (d == null) {
                return false;
            }
            int st = d.getState();
            return st == android.view.Display.STATE_DOZE
                    || st == android.view.Display.STATE_DOZE_SUSPEND;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void tickKeyguardClock() {
        try {
            View clock = keyguardClockView;
            if (clock != null && !clock.isAttachedToWindow()) {
                XposedInit.diag("KCLOCK detached, re-acquire");
                keyguardClockView = null;
                clock = null;
            }
            if (clock == null) {
                if (Config.keyguardClockOn
                        && SystemClock.elapsedRealtime() - lastClockScanAt > 15000L) {
                    scanKeyguardClock();
                }
                return;
            }
            if (!Config.enableStatus || !Config.keyguardClockOn) {
                if (clock.getAlpha() != 1f) {
                    setAlphaSafe(clock, 1f);
                }
                return;
            }
            boolean interactive = isScreenOn();
            boolean aod = isAodShowing();
            boolean visible = clock.isAttachedToWindow() && clock.isShown();
            if (!visible || (!interactive && !aod)) {
                if (clock.getAlpha() != 1f) {
                    setAlphaSafe(clock, 1f);
                }
                return;
            }
            long kNow = SystemClock.elapsedRealtime();
            long kHideMs = Math.max(1, Config.hideSec) * 1000L;
            long kShowMs = Math.max(1, Config.showSec) * 1000L;
            long kPos = phasePos(kNow, kHideMs, kShowMs);
            boolean kTouching = Config.touchGrace > 0 && kNow < touchHoldUntil;
            float want = (kPos < kHideMs && !kTouching) ? 0f : 1f;
            if (clock.getAlpha() != want) {
                setAlphaSafe(clock, want);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * v2.7.4：视图存活检查 + 失效重抓。
     *
     * <p>SystemUI 在切换深色模式、改分辨率 / 字体、Flyme 换主题、折叠屏展开等场景
     * 会整棵重建状态栏窗口，旧引用变成一个已经 detach 的 View：alpha 改得再勤，
     * 屏幕上也毫无变化，用户看到的是「设置还开着，但完全没有效果」。
     * 旧版从 startCycle 之后再也不更新引用，只能重启 SystemUI 才能恢复。
     * 这里每轮校验一次 attach 状态，掉了就丢掉旧引用并主动重扫。</p>
     */
    private static void checkViewsAlive() {
        // v2.7.9：抓错对象的自愈。旧版 / 升级前的 statusView 可能是一个
        // 已 attach 的图标 View：isAttachedToWindow() 恒 true，旧逻辑永远不会纠正，
        // 引擎会一直「成功地把一个图标设透明」却毫无视觉效果。
        if (statusView != null && !isPlausibleStatusBar(statusView)) {
            XposedInit.diagForce("SYS BAD STATUS VIEW " + desc(statusView)
                    + ", drop & re-acquire");
            statusView = null;
            notifyArea = null;
            dimmed.clear();
            hidden = false;
        }
        if (statusView != null && !statusView.isAttachedToWindow()) {
            XposedInit.diag("SYS STATUS VIEW DETACHED, re-acquire");
            statusView = null;
            notifyArea = null;
            dimmed.clear();
            // 新窗口是可见的，旧 hidden=true 会让下一轮跳过 applyHide，
            // 表现为「重抓到了但一直不隐藏」。复位后按当前相位重新施加。
            hidden = false;
        }
        if (navView != null && !navView.isAttachedToWindow()) {
            XposedInit.diag("SYS NAV VIEW DETACHED, re-acquire");
            navView = null;
            hidden = false;
        }
        if (statusView != null && navView != null) {
            // 两个容器都在：本轮不需要 rescanc，退避也复位，万一下次真掉了还是 3 秒内回来
            rescanBackoffMs = 3000L;
            return;
        }
        long now = SystemClock.elapsedRealtime();
        // v3.4.36：状态栏已经抓到、只是没有导航栏 —— 手势导航下 navView 本来就是 null，
        // 旧逻辑会为此每 3 秒 rescan 一整天。这里降到 30 秒一次探测。
        if (statusView != null && navView == null) {
            if (now - lastNavProbeAt < 30000L) {
                return;
            }
            lastNavProbeAt = now;
        }
        if (now - lastRescanAt < rescanBackoffMs) {
            return;
        }
        lastRescanAt = now;
        rescanWindows();
        // 这一轮还是没凑齐：指数退避，封顶 60 秒
        if (statusView == null || navView == null) {
            rescanBackoffMs = Math.min(60000L, rescanBackoffMs * 2);
        } else {
            rescanBackoffMs = 3000L;
        }
    }

    /**
     * 从 SystemUI 自己的 WindowManagerGlobal 里找窗口根。
     *
     * <p>为什么需要这层：View.onAttachedToWindow 的兜底扫描只能抓到「钩子装好之后」
     * 才 attach 的视图。LSPosed 在某些 ROM 上注入较晚（Flyme 的系统界面启动更早），
     * 状态栏早已 attach 完毕，扫描永远等不到第二次，最终退化成「整窗透明」或完全无效。
     * 直接枚举当前进程的窗口根，不依赖任何厂商类名，也不依赖 attach 时序。</p>
     */
    private static void rescanWindows() {
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object inst = wmg.getMethod("getInstance").invoke(null);
            Field f = wmg.getDeclaredField("mViews");
            f.setAccessible(true);
            Object raw = f.get(inst);
            if (!(raw instanceof List)) {
                return;
            }
            List<?> views = new ArrayList<>((List<?>) raw);
            for (Object o : views) {
                if (!(o instanceof View)) {
                    continue;
                }
                View root = (View) o;
                String n = root.getClass().getName();
                // v2.7.9：不再靠 n.contains("StatusBar") 猜窗口根（ColorOS 的
                // 窗口根可能叫 DecorView / 自定义名）。对每个窗口根都尝试按 id
                // + 几何找真正的状态栏容器；此时视图已 layout，几何兜底才有效。
                if (statusView == null) {
                    View bar = findStatusBarContainer(root);
                    if (bar != null && isPlausibleStatusBar(bar)) {
                        statusView = bar;
                        findNotifyArea(statusView);
                        XposedInit.diagForce("SYS rescan status=" + desc(statusView));
                        startCycle();
                    }
                }
                if (navView == null) {
                    // v3.2.1：先把窗口根当容器按 id 找 navigation_bar。
                    // Pixel 的导航栏窗口根叫 DecorView，类名里根本没有 NavigationBar，
                    // 旧写法在 AOSP 上永远抓不到（真机 nv=none）。
                    View nb = findNavById(root);
                    if (nb != null) {
                        navView = nb;
                        XposedInit.diagForce("SYS rescan nav=" + desc(nb));
                        startCycle();
                    } else if (n.contains("NavigationBar") || n.contains("NavBar")) {
                        navView = root;
                        XposedInit.diagForce("SYS rescan nav=" + desc(root));
                        startCycle();
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "rescan windows failed: " + t);
        }
    }

    /** child 是否在 ancestor 这棵子树里（含自身）。 */
    private static boolean isDescendant(View child, View ancestor) {
        View cur = child;
        while (cur != null) {
            if (cur == ancestor) {
                return true;
            }
            android.view.ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return false;
    }

    /** 魅族 Flyme 判定：厂商 / 品牌 / 版本串任一命中即可。 */
    private static boolean detectFlyme() {
        try {
            String s = (android.os.Build.MANUFACTURER + " " + android.os.Build.BRAND + " "
                    + android.os.Build.DISPLAY + " " + android.os.Build.PRODUCT)
                    .toLowerCase(Locale.ROOT);
            return s.contains("meizu") || s.contains("flyme");
        } catch (Throwable t) {
            return false;
        }
    }

    private static void tick() {
        if (retired) {
            return;
        }
        try {
            // 覆盖安装后即使管理器不给热重载，也由模块自己把新代码换进来（20s 节流）。
            SelfReload.check();
        } catch (Throwable ignored) {
        }
        // v3.2.30：SelfReload 换代码成功后，本代已在 reload() 里被 HotReloadGuard 退役。
        // 旧版这里不复查 retired，会带着旧 View 引用继续跑完这一轮（恢复/隐藏各一次），
        // 与刚装好的新一代抢同一批控件 —— 真机表现就是换代码瞬间状态栏抽一下。
        if (retired) {
            return;
        }
        checkViewsAlive();
        // 拿到宿主 Context 才能经 ConfigProvider 跨进程读配置（SELinux 挡住直接读 /data/local/tmp）
        View ctxView = statusView != null ? statusView : navView;
        if (ctxView != null) {
            Config.attach(ctxView.getContext());
            ensureTouchReceiver(ctxView);
        }
        Config.reload();

        // v3.7.3：锁屏 / AOD 时钟防烧屏。独立于前台 App 名单与状态栏开关运行，
        // 只要求在 SystemUI 里抓到时钟容器、屏幕处于亮屏或 DOZE（AOD）。
        tickKeyguardClock();

        // v3.4.38：屏幕状态去抖。
        //
        // 真机（Redmi / HyperOS，日志 id 97）里 `isInteractive()` 会在解锁动画、抬手亮屏、
        // AOD 切换时短暂读到 false。旧版一读到 false 就走灭屏快路径：applyShow() 把 23 个
        // 状态栏子 View 的 alpha 从 0 拉回 1、PixelShift.shutdown()、收覆盖层、5 秒后重来——
        // 于是状态栏在几百毫秒内被"恢复→隐藏"反复重建，肉眼是闪一下，HyperOS 上还会留下
        // 红色/橙色残影。灭屏判定改为必须连续两轮读不到 interactive 才算数：
        // 真灭屏最多晚 5 秒（屏幕黑着没人看），抖动则完全不触发。
        boolean rawScreenOn = isScreenOn();
        if (rawScreenOn) {
            screenOffTicks = 0;
        } else {
            screenOffTicks++;
        }
        boolean screenOn = rawScreenOn || screenOffTicks < 2;
        // v2.7.5：把屏幕状态同步给配置预取线程，灭屏时它自己降到 60 秒一轮。
        Config.setScreenOn(screenOn);

        // v2.7.5 功耗修复（真机 AVG 4.91W）：灭屏快路径。
        // 旧版灭屏后仍然每 2 秒查一次前台包（两次跨进程 Binder 到 system_server）、
        // 每 5 秒写一条诊断日志、每 8 秒推进一次像素偏移——屏幕都黑了，这些全是白烧电。
        // 灭屏时只需要「把系统栏恢复回去」，然后 5 秒醒一次确认是否已亮屏。
        if (!screenOn) {
            touchHoldUntil = 0L;
            if (hidden) {
                applyShow();
                hidden = false;
            }
            if (PixelShift.isActive()) {
                PixelShift.shutdown();
                XposedInit.diag("SHIFT 停止：灭屏 ticks=" + screenOffTicks);
            }
            // v2.8.3：灭屏必须收窗，否则黑屏时还留着一层全屏合成
            updateOverlay(null, false);
            // v3.7.3：AOD（DOZE）期间虽然非交互，但锁屏时钟还亮着；保持 2 秒节奏
            // 让时钟藏显周期正常切换，真正灭屏仍按 5 秒低频。
            if (isAodShowing()) {
                scheduleCycle(2000L);
            } else {
                scheduleCycle(5000);
            }
            return;
        }

        String top = currentTopPackage();
        // v2.7.2：抖音 / 红果 直播间暂停信号。由 App 进程在识别到直播页时写文件
        // （带包名 + 15 秒有效期），这里只读不写，包名不匹配或过期即视为无信号。
        // v2.7.3：改为读内存缓存（后台线程刷新）。原实现每轮在主线程同步读三个路径的文件，
        // 任一 IO 阻塞都会拖慢甚至打断 tick —— 与「退出直播后彻底不工作」是同一类风险。
        boolean livePause = LivePause.readCached(top);
        // v3.6.19：悬浮球「显」模式联动系统栏。只有状态栏、导航栏两个开关都开着才采纳；
        // 任一关闭就完全忽略信号，不干扰另一侧原本的开关/相位逻辑。
        int ballState = (Config.enableStatusBar && Config.enableNav)
                ? BallShow.readCachedState(top) : BallShow.MODE_OFF;
        // v3.6.20：点球「隐」的广播先于 BallShow 文件落盘到达时，文件里残留的 SHOW
        // 会让本轮误判成「显」。按下重置广播后的 2 秒内压掉旧 SHOW，并加快重读文件。
        long touchHideAge = lastTouchHideResetAt <= 0L ? Long.MAX_VALUE
                : SystemClock.elapsedRealtime() - lastTouchHideResetAt;
        boolean touchHideRecent = touchHideAge >= 0L && touchHideAge < 2000L;
        if (ballState == BallShow.MODE_SHOW && touchHideRecent) {
            ballState = BallShow.MODE_OFF;
        }
        boolean ballShow = ballState == BallShow.MODE_SHOW;
        boolean ballResetHide = ballState == BallShow.MODE_HIDE_RESET
                && lastBallState != BallShow.MODE_HIDE_RESET;
        lastBallState = ballState;
        // v2.8：名单模式（白/黑/关闭）的解释权全部收进 shouldIntervene，
        // 这里不再出现 inWhitelist 这类把某一种模式写死的变量。
        boolean intervene = Config.shouldIntervene(top);
        boolean inList = top != null && Config.list.contains(top);

        // 名单诊断（5s 节流）：让用户从 diag 文件直接核对「前台包 vs 名单」是否命中
        // v2.7.5：旧版固定 5 秒一条，等于每分钟 12 次 open/write/close，日志文件还滚得飞快。
        // 现在改成「状态真的变了立刻记，没变化 30 秒记一次心跳」——排障信息一条不少，
        // 写盘次数降到 1/6。
        long nowWl = SystemClock.elapsedRealtime();
        // v2.7.7：把视图/alpha/相位状态并入签名——状态一变立刻落盘一条，
        // 不再只靠 logcat。ColorOS 15 上「周期在跑但屏幕没反应」就靠这几个字段区分
        // 「视图没抓到」和「抓到了但 setAlpha 不生效」。
        String diagSig = top + "|" + Config.listMode + "|" + intervene + "|" + inList
                + "|" + Config.enableStatus + Config.enableNav + Config.enableShift
                + Config.enableStatusBar + "|" + Config.uiStyle + "|" + Config.lastRev
                + "|" + livePause + "|" + ballState
                + "|tb=" + Config.touchBars;
        // v3.2：**把易变字段从「变化签名」里摘出去**（原先签名里带着 hideDiag()）。
        //
        // hideDiag 里有 hidden / dimmed.size() / nv@alpha / zone ——
        // 这几项在正常相位里每一轮都在变，于是「状态一变就记一条」退化成
        // **每秒一条 SYS**。真机日志 89 行跨 7 分钟，其中 32 条是 SYS，
        // 一天下来八万行：写盘、刷盘、wakeup 全是白耗的电。
        //
        // 现在签名只留「需要人看一眼才知道」的配置 / 前台 / 开关维度：
        // 前台换 App、改名单、改开关、切引擎各记一条，其余静默。
        // 相位与 dim 的变化由 SYS-ROUND（相位切换时打）和 MASK 事件负责，一条不少。
        boolean diagChanged = !diagSig.equals(lastDiagSig);
        // v3.4.34：心跳 60s → 300s。真机 388 行日志里 317 行是 SYS，5.26 小时就把
        // 120KB 上传上限写满，真正的 MASK / 异常行被挤掉。状态变化仍是「变化即记」，
        // 心跳只负责证明「周期还活着」，5 分钟粒度足够。
        if (diagChanged || nowWl - lastWlDiag >= 300000) {
            lastWlDiag = nowWl;
            lastDiagSig = diagSig;
            XposedInit.diag("SYS top=" + top + " mode=" + Config.listMode
                    + " list=" + Config.list + " hit=" + inList
                    + " intervene=" + intervene + " status=" + Config.enableStatus
                    + " nav=" + Config.enableNav + " shift=" + Config.enableShift
                    + " sb=" + Config.enableStatusBar
                    + " ui=" + Config.uiStyle + " src=" + Config.lastSource
                    + " rev=" + Config.lastRev + " cache=" + (Config.cacheReady() ? "ok" : "none")
                    + " fetch=" + Config.fetchState
                    // eng：哪条引擎在跑。升级期最容易出现的怪象就是「用户切了 overlay，
                    // SystemUI 里还是旧 Hook 在动手」，没有这个字段只能靠版本号猜。
                    + " eng=" + Config.engine
                    + " lp=" + livePause
                    + " ver=" + BuildConfig.VERSION_NAME
                    + hideDiag());
        }

        // 暂停条件：灭屏 / 该前台包按当前名单模式不需要干预。
        // 名单模式与总开关的解释统一在 Config.shouldIntervene 内完成（含 black 空集兜底）。
        // v2.5：总开关（防烧屏保护）是总闸。旧版条件是 (!status && !nav)，
        // 只要导航栏开关开着，总开关关了隐藏动作照跑；enableShift 更是完全不看总开关，
        // 真机日志里 status=false 时 SHIFT 仍连续跑了 25 分钟。现在关掉即全部停止。
        // v2.7.2：直播间暂停与灭屏 / 名单豁免同级 —— 命中即恢复系统栏并停掉像素偏移。
        // 灭屏已在上面提前返回，这里只剩「名单豁免」与「直播暂停」两种。
        if (!intervene || livePause) {
            // v3.2.6 修复（真机：微信放进白名单后仍停在「只遮一半」）：
            // `hidden` 只记录全局 hide/show 相位，不覆盖「子容器已被逐个透明化」的残留。
            // 切进豁免应用那一轮若恰好处于全局显示相位（hidden=false），applyShow()
            // 根本不会被调用，dimmed 里的视图原样留着，状态栏就卡在残影上，
            // 直到下一个相位边界才可能自愈。恢复条件必须把子容器残留一并算进来。
            if (hidden || statusChildrenHidden()) {
                applyShow();
                hidden = false;
            }
            if (PixelShift.isActive()) {
                PixelShift.shutdown();
                // v2.7.2：直播暂停时 pauseReason 会返回「直播中」，便于日志直接区分原因
                XposedInit.diag("SHIFT 停止：" + pauseReason(screenOn, intervene, top, livePause));
            }
            // 暂停期间古诗浮层同样必须移除（applyShow 只恢复系统栏，不清理 Overlay）
            // v2.8.3：应用内覆盖层同理，暂停即收
            updateOverlay(top, false);
            // 2 秒轮询，等恢复条件满足后继续周期
            scheduleCycle(2000);
            return;
        }

        // 统一周期相位：与抖音/红果（DouyinHook）共用「系统单调时钟对周期取模」判断此刻该隐藏还是显示，
        // 并在同一相位边界切换——状态栏/导航栏/抖音/红果四者完全同步，不再"这个隐藏完了那个才显示"。
        long now = SystemClock.elapsedRealtime();
        // v3.2.8：本轮歌词命中先清零，隐藏相位里由 isLyricView 重新置位
        lyricSeen = false;
        lyricOwner = "";
        long hideMs = Math.max(1, Config.hideSec) * 1000L;
        long showMs = Math.max(1, Config.showSec) * 1000L;
        // v3.6.5：可重锚相位（触摸后让开），语义与 DouyinHook.phasePos 完全一致。
        // v3.6.19：刚点球「隐」→ 相位钉到隐藏段起点，当场压暗系统栏并与视频 App 同步重置。
        if (ballResetHide) {
            phaseAnchor = now;
            // v3.6.20：点「隐」这一下也会被视频进程当成触摸发出广播，必须一起清掉宽限，
            // 否则状态栏 / 导航栏会因 touchHolding 留在显示段，点「隐」不生效。
            touchHoldUntil = 0L;
            lastTouchHideResetAt = 0L;
            touchHideRecent = false;
        }
        boolean touchHolding = Config.touchGrace > 0 && now < touchHoldUntil;
        long pos = phasePos(now, hideMs, showMs);
        // v3.4.27：状态栏常隐。仍受「状态栏」总开关约束。
        // v3.4.33：不再短路 shouldHide —— 那是把导航栏一起拖下水的老写法（见下面的独立通道）。
        boolean alwaysHide = Config.enableStatusBar && Config.statusBarAlwaysHide;
        boolean shouldHide = pos < hideMs;
        if (alwaysHide != lastAlwaysHide) {
            lastAlwaysHide = alwaysHide;
            XposedInit.diagForce("SB always=" + alwaysHide
                    + " period=" + hideMs + "/" + showMs);
        }

        // 开关本身变了也要重跑一次：hideSec 动辄 30 秒，如果只在 !hidden 时应用，
        // 用户中途关掉「状态栏」要等整个隐藏相位结束才看得到图标回来。
        boolean cfgChanged = lastStatusBarSwitch != Config.enableStatusBar
                || lastNavSwitch != Config.enableNav;

        // v3.2.7：超级岛 / 焦点通知联动。岛在屏幕上的这段时间里，即使处在「显示相位」，
        // 也只把状态栏静态元素（时钟 / 信号 / 电量）透明掉，导航栏保持不动。
        //
        // 为什么不是 applyHide()：那个会把导航栏一起藏，岛悬浮在顶部时底部导航栏消失
        // 属于误伤；而且岛本身是 SystemUI 里的独立窗口，不在这条透明化链路里。
        boolean islandNow = islandActive(now);
        // v3.6.20：触摸唤醒（含视频 App 画面触摸经广播传来的信号）与悬浮球「显」同样优先，
        // 宽限期内不跑常隐 / 岛隐藏 / 导航栏常隐，让状态栏和导航栏都回到用户眼前。
        boolean forceShowBars = ballShow || touchHolding;
        if (forceShowBars) {
            // v3.6.19：悬浮球点「显」→ 状态栏与导航栏一起恢复常亮，且本轮不跑常隐 / 岛隐藏；
            // 点「隐」后信号立即撤销，下一轮恢复原来的相位隐藏。
            if (hidden || statusChildrenHidden() || statusBarHeld || islandHid
                    || (navView != null && navView.getAlpha() != 1f)) {
                applyShow();
            }
            hidden = false;
            statusBarHeld = false;
            islandHid = false;
            updateOverlay(top, false);
        } else if (shouldHide) {
            islandHid = false;
            if (!hidden || cfgChanged) {
                applyHide();
                hidden = true;
            }
        } else if (islandNow) {
            if (!islandHid || cfgChanged) {
                if (Config.enableStatusBar) {
                    hideStatusKeepNotify();
                }
                islandHid = true;
            }
        } else {
            if (hidden) {
                applyShow();
                hidden = false;
            } else if (islandHid) {
                // 岛消失、且当前本来就是显示相位 → 把静态图标点亮
                applyShow();
                islandHid = false;
            }
        }
        // v2.8.3：应用内区域覆盖层与系统栏共用同一相位。
        // 真机日志证明视频 App 进程零注入、无障碍零连接，这条是那些设备上
        // 唯一可用的 App 内防护通道：SystemUI 自己 addView，盖在 App 之上。
        // v3.4.30：导航栏常隐。与状态栏不同，导航栏的恢复只有 applyShow 一处（上面 else 分支），
        // 所以这里在恢复之后就地压回透明即可 —— 同一帧完成，屏幕上不会闪一下；
        // 不必为此把 tick 拆成两个独立相位机（那要动 applyHide/applyShow 的全部结构）。
        boolean navAlways = Config.enableNav && Config.navBarAlwaysHide;
        if (navAlways != lastNavAlways) {
            lastNavAlways = navAlways;
            XposedInit.diagForce("NAV always=" + navAlways);
        }
        if (!forceShowBars && navView != null && Config.enableNav) {
            if (navAlways && navView.getAlpha() != 0f) {
                setAlphaSafe(navView, 0f);
            } else if (!navAlways && !shouldHide && navView.getAlpha() == 0f) {
                // v3.4.33：关掉常隐要立刻回来，不能等下一个隐藏相位结束
                setAlphaSafe(navView, 1f);
            }
        }
        // v3.4.33：状态栏常隐走独立通道，只压状态栏，绝不连带导航栏。
        // 旧写法把 alwaysHide 塞进 shouldHide，于是 applyHide() 连同导航栏一起藏，
        // 真机表现就是「只要开了状态栏常隐，导航栏也永远不回来」。
        // 现在两个开关各管各的：状态栏常隐只管状态栏，导航栏常隐只管导航栏，
        // 没开常隐的那一侧继续老老实实跟着藏/显周期走。
        if (!forceShowBars && alwaysHide) {
            if (!statusBarHeld || cfgChanged) {
                hideStatusKeepNotify();
                statusBarHeld = true;
            }
        } else if (!forceShowBars && statusBarHeld) {
            restoreStatusChildren();
            statusBarHeld = false;
        }
        updateOverlay(top, shouldHide);
        // v3.2.8：歌词命中日志（60 秒去抖）。放在相位块之后，岛分支与隐藏相位都能记到
        lyricDiag(now);
        // 像素偏移（与 AOSP BurnInProtectionController 同思路）：把状态栏 item 缓慢平移 1~2px，
        // 视觉几乎无感，但轮廓边缘不再固定压在同一批像素上。与「隐藏」互补 ——
        // 隐藏减少点亮时间，偏移分摊轮廓，两者叠加才接近厂商级防护。
        // 用 FeatureGuard 隔离：偏移逻辑若在某个 ROM 上反复抛异常，只熔断这一项，
        // 不影响隐藏/古诗等其它功能，更不会把 SystemUI 打崩。
        if (Config.enableShift) {
            FeatureGuard.guard("sys.shift", () -> {
                if (!Config.uiStyle.equals(lastShiftStyle)) {
                    lastShiftStyle = Config.uiStyle;
                    PixelShift.setStyle(Config.uiStyle);
                    // v2.7：日志带上归一后的 id 与三家参数，便于真机逐家核对
                    XposedInit.diagForce("SHIFT style=" + PixelShift.styleState());
                }
                PixelShift.bind(statusView, navView);
                // v2.7.5：系统栏已整体透明（hidden）时位移看不见，跳过步进，
                // 省掉每 8 秒一次的状态栏重绘。恢复显示时相位照常继续。
                // v3.0.14：hidden 只代表「已进入隐藏相位」。P-1 降级路径下状态栏窗口
                // 本身仍可见（alpha 保持 1.0），此时跳过步进会让相位彻底停住 ——
                // 真机表现就是「状态栏偏移失效」。仅当整窗确实不可见时才跳过。
                if (!hidden || statusWindowVisible()) {
                    PixelShift.tick();
                }
            });
        } else if (PixelShift.isActive()) {
            PixelShift.shutdown();
            XposedInit.diag("SHIFT 已关闭，位移归零");
        }

        // 调度：优先切到下一相位边界保持同步，但最迟 MIN_TICK_MS(3s) 重读一次配置。
        // v3.0.10：兜底重读 2s→3s 省空转唤醒；边界仍由 remain 精确调度，切换时刻不变。
        // 旧版直接等到相位边界（最长 hideSec 秒），导致改了开关要等几十秒才生效。
        long remain = alwaysHide ? MIN_TICK_MS
                : (shouldHide ? (hideMs - pos) : (hideMs + showMs - pos));
        if (touchHolding) {
            // 宽限结束那一刻再重算一次，到点就恢复原来的相位（该藏就藏）
            remain = Math.min(remain, Math.max(100L, touchHoldUntil - now));
        }
        if (touchHideRecent) {
            // 等 BallShow 文件刷新到 HIDE_RESET；250ms 一轮只持续最多 2 秒
            remain = Math.min(remain, 250L);
        }
        scheduleCycle(Math.min(MIN_TICK_MS, Math.max(100L, remain)));
    }

    /**
     * v2.8.3：刷新 SystemUI 侧的应用内区域覆盖层。
     *
     * <p>包一层 FeatureGuard：这条通道要往 SystemUI 的 WindowManager 里加窗口，
     * 任何 ROM 自定义（HyperOS / ColorOS 的窗口策略）都可能抛异常。一旦抛了，
     * 只熔断这一项，状态栏隐藏与像素偏移照常跑，绝不能把 SystemUI 拖崩。</p>
     */
    private static void updateOverlay(String top, boolean show) {
        FeatureGuard.guard("sys.appoverlay", () -> {
            View holder = statusView != null ? statusView : navView;
            if (holder == null) {
                return;
            }
            int inset = statusView != null ? statusView.getHeight() : 0;
            SysOverlay.tick(holder.getContext(), top, show, inset);
        });
    }

    /** 上一次应用到 PixelShift 的 UI 方案，变化时才重设并打日志 */
    private static String lastShiftStyle = "";
    /** v3.4.27：上一次的「状态栏常隐」状态，只在翻转时打一条 diag，不刷屏 */
    private static boolean lastAlwaysHide = false;
    /** v3.4.30：上一次的「导航栏常隐」状态，同样只在翻转时打一条 */
    private static boolean lastNavAlways = false;
    /** v3.4.33：状态栏是否被「常隐」单独压着（与周期相位无关，不复位导航栏） */
    private static boolean statusBarHeld = false;

    /**
     * v3.0.14：状态栏 / 导航栏窗口是否「真的可见」。
     * 用于决定像素偏移是否值得推进——hidden 相位下若整窗仍可见（P-1 降级只透明子项），
     * 位移必须继续，否则相位停住，用户看到的就是「偏移失效」。
     */
    private static boolean statusWindowVisible() {
        try {
            if (statusView != null && statusView.getVisibility() == View.VISIBLE
                    && statusView.getAlpha() > 0.01f) {
                return true;
            }
            if (navView != null && navView.getVisibility() == View.VISIBLE
                    && navView.getAlpha() > 0.01f) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 上一次 applyHide 时两个系统栏开关的状态，用于「开关变了立刻重画」 */
    private static boolean lastStatusBarSwitch = true;
    private static boolean lastNavSwitch = false;

    /**
     * v3.2.7：超级岛 / 焦点通知的保持窗口。
     *
     * <p>岛本身没有「关闭」回调可信（HyperIsland 更新同一通知、原生岛也会反复刷新），
     * 所以用「最后一次看到焦点通知 + 10 秒」的滑动窗口：岛在更新就一直续期，
     * 停止更新 10 秒后按当前相位恢复。比 hook onNotificationRemoved 更稳 ——
     * 后者在「同一 id 反复更新」「岛被折叠」时容易提前结束。</p>
     */
    private static final long ISLAND_HOLD_MS = 10_000L;
    private static volatile long islandUntil = 0L;
    /** 岛期间是否已把状态栏静态元素遮掉。与 hidden 互斥：岛只管状态栏，导航栏不参与。 */
    private static boolean islandHid = false;
    /** v3.5.8：本轮被当成玻璃层跳过多少个（GLASS 诊断用）。 */
    private static int lastGlassSkips = 0;
    /** GLASS 行 5 分钟一条。 */
    private static long lastGlassDiag = 0L;
    /** 被跳过的层类名样例（最多 3 个）：下份日志能直接看出 HyperLight 用的是什么类。 */
    private static final StringBuilder lastGlassNames = new StringBuilder();

    /** ISLAND 日志 60 秒一条，避免岛每次刷新都写盘。 */
    private static long lastIslandDiag = 0L;

    /**
     * v3.2.7：SystemUI 收到焦点通知（超级岛）时由 {@link IslandWatch} 调用。
     *
     * <p>只做两件事：续期窗口 + 立刻插一帧。具体遮/放由 {@link #tick()} 里的
     * {@code islandActive()} 分支决定 —— 岛在显示相位里也只遮状态栏静态图标，
     * 导航栏照常，岛窗口本身是独立视图，不会被这条链路误伤。</p>
     */
    static void onIslandDetected(String pkg) {
        try {
            if (!Config.enableIslandLink) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            islandUntil = Math.max(islandUntil, now + ISLAND_HOLD_MS);
            if (now - lastIslandDiag >= 60_000L) {
                lastIslandDiag = now;
                XposedInit.diag("ISLAND focus pkg=" + pkg
                        + " hold=" + (ISLAND_HOLD_MS / 1000L) + "s");
            }
            // 岛已经在屏幕上了，不能等下一轮 3 秒 tick
            handler.removeCallbacks(cycleRunnable);
            scheduleCycle(0);
        } catch (Throwable ignored) {
        }
    }

    /** 岛窗口是否仍然有效（开关关掉时永远 false，等价于没有这个功能）。 */
    private static boolean islandActive(long now) {
        return Config.enableIslandLink && islandUntil > now;
    }

    /**
     * v3.2.8：系统级歌词联动（HyperLyric / SuperLyric）。
     *
     * <p>HyperLyric 的包名是 {@code com.lidesheng.hyperlyric}（app/build.gradle.kts 的
     * namespace，v7.11 / vc1944）：Xposed 侧的类在 SystemUI 进程里加载，类名保留原包名；
     * SuperLyric 同理。Lyricon 只是歌词数据源、自己不画视图，不需要列。</p>
     *
     * <p>联动语义只有一条 —— **歌词视图不参与隐藏**：状态栏歌词落在 statusView 子树里时，
     * 逐叶透明 / 除通知外全透明 / 整层兜底三条路径都会把它一起抹掉，用户看到的是
     * 「防烧屏把歌词也藏了」。这里把整棵歌词子树跳过，其余静态图标照常隐藏，
     * 防烧屏与歌词共存。超级岛歌词走焦点通知，由 {@link IslandWatch} 那条链路负责。</p>
     */
    private static final String[] LYRIC_PKGS = {
            "com.lidesheng.hyperlyric", "com.hchen.superlyric", "com.limczhh."
    };
    /** 本轮隐藏相位里是否遇到歌词视图（写进 SYS 行的 ly=，便于用户抓 log 核对）。 */
    private static boolean lyricSeen = false;
    /** 本轮命中的歌词归属（包名或视图/资源名），日志用。 */
    private static String lyricOwner = "";
    /** LYRIC 日志 60 秒一条，避免每轮写盘。 */
    private static long lastLyricDiag = 0L;

    /**
     * 这个视图是不是系统级歌词注入的？
     *
     * <p>两条判据，宁可漏判也不误伤：</p>
     * <ol>
     * <li>类全名以歌词模块包名开头 → 一定是（最准，HyperLyric 自带 view 都在这个包下）；</li>
     * <li>类名/资源名含 lyric 且类全名不属于 SystemUI / MIUI / android 系统包 →
     *     其他歌词模块（SuperLyric 改包名、第三方注入）也能覆盖。</li>
     * </ol>
     * 开关关掉时恒 false —— 等价于 v3.2.7 的旧行为。
     */
    private static boolean isLyricView(View v) {
        if (v == null || !Config.enableLyricLink) {
            return false;
        }
        try {
            String cn = v.getClass().getName();
            for (int i = 0; i < LYRIC_PKGS.length; i++) {
                if (cn.startsWith(LYRIC_PKGS[i])) {
                    markLyric(LYRIC_PKGS[i]);
                    return true;
                }
            }
            // v3.2.9：HyperLyric 状态栏歌词宿主（MaxWidthFrameLayout → LinearLayout → RichLyricLineView）
            // 全在它自己的包名下，上面已命中。但它的封面 ImageView / 容器可能是系统类
            // （android.widget.ImageView / LinearLayout），包名判据够不到 ——
            // 用「父链上是否有歌词模块视图」兜：有就整支保留。
            if (parentIsLyric(v, 0)) {
                markLyric("parent:hyperlyric");
                return true;
            }
            if (cn.startsWith("com.android.systemui") || cn.startsWith("com.miui")
                    || cn.startsWith("miui.") || cn.startsWith("android.")) {
                return false;   // 系统自身的 *Lyric* 装饰不豁免
            }
            String sn = v.getClass().getSimpleName();
            if (sn != null && sn.toLowerCase(java.util.Locale.ROOT).contains("lyric")) {
                markLyric("view:" + cn);
                return true;
            }
            if (idName(v).contains("lyric")) {
                markLyric("res:" + idName(v));
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 资源名归一（小写）；拿不到返回空串。 */
    private static String idName(View v) {
        try {
            if (v.getId() == 0) {
                return "";
            }
            return v.getResources().getResourceName(v.getId())
                    .toLowerCase(java.util.Locale.ROOT);
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * v3.2.9：父链（最多 4 层）上是否有歌词模块的视图。
     *
     * <p>HyperLyric 的歌词宿主是 {@code MaxWidthFrameLayout}（它自己的类）→ 系统类
     * {@code LinearLayout} → 系统类 {@code ImageView}（封面）+ {@code RichLyricLineView}。
     * 包名判据能认出容器和歌词，认不出系统类的封面；用父链反查补齐。</p>
     */
    private static boolean parentIsLyric(View v, int depth) {
        if (v == null || depth > 4) {
            return false;
        }
        try {
            android.view.ViewParent p = v.getParent();
            if (!(p instanceof View)) {
                return false;
            }
            String cn = p.getClass().getName();
            for (int i = 0; i < LYRIC_PKGS.length; i++) {
                if (cn.startsWith(LYRIC_PKGS[i])) {
                    return true;
                }
            }
            return parentIsLyric((View) p, depth + 1);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void markLyric(String owner) {
        lyricSeen = true;
        if (lyricOwner.isEmpty()) {
            lyricOwner = owner;
        }
    }

    /** 整栏里是否存在歌词视图（整层透明 f4 的前置否决条件）。 */
    private static boolean hasLyricView(android.view.ViewGroup g, int depth) {
        if (g == null || depth > HEADS_UP_SCAN_MAX_DEPTH) {
            return false;
        }
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c == null || c.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (isLyricView(c)) {
                return true;
            }
            if (c instanceof android.view.ViewGroup) {
                android.view.ViewGroup cg = (android.view.ViewGroup) c;
                if (cg.getChildCount() > 0 && hasLyricView(cg, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 歌词命中日志（60 秒去抖）；没有命中就把归属清空。 */
    private static void lyricDiag(long now) {
        if (!lyricSeen) {
            lyricOwner = "";
            return;
        }
        if (!Config.enableLyricLink) {
            return;
        }
        if (now - lastLyricDiag >= 60_000L) {
            lastLyricDiag = now;
            XposedInit.diag("LYRIC 跳过歌词视图 owner=" + lyricOwner + "（静态图标照常隐藏）");
        }
    }



    /**
     * v2.7.7：把「周期相位 / 视图 / alpha / 已透明子视图数」压成一段可落盘的状态串。
     *
     * <p>旧版这些结论只走 Log.i(logcat)，用户导出的 antiburn.log 里一条都没有，
     * 排障只能靠猜「到底抓到视图没、alpha 改没改」。字段含义：</p>
     *  hid=  true 表示当前处于隐藏相位；
     *  cyc=  hide/show 秒数（周期配置是否合理）；
     *  sv=none           状态栏视图没抓到 → applyHide 被整个跳过（最常见的「没效果」）；
     *  sv=类名@alpha     抓到了；alpha=0 说明我们改成功，仍看不见就是 ROM 图层问题；
     *  nv=   同上（导航栏）；后缀 (det) 表示视图已 detach；
     *  dim=  本轮被透明化的子视图数（dimAlong 有没有真的动手）。
     */
    private static String hideDiag() {
        String s = statusView == null ? "none"
                : statusView.getClass().getSimpleName() + "@" + statusView.getAlpha()
                + (statusView.isAttachedToWindow() ? "" : "(det)");
        String n = navView == null ? "none"
                : navView.getClass().getSimpleName() + "@" + navView.getAlpha()
                + (navView.isAttachedToWindow() ? "" : "(det)");
        return " hid=" + hidden + " cyc=" + Config.hideSec + "/" + Config.showSec
                + " sv=" + s + " nv=" + n + " dim=" + dimmed.size()
                + " zone=" + lastZone
                + " ly=" + (!Config.enableLyricLink ? "off" : (lyricSeen ? "1" : "0"))
                + " svok=" + isPlausibleStatusBar(statusView);
    }


    /**
     * v3.5.4：状态栏结构快照 —— 每 5 分钟最多一条，走 diagForce（不受诊断日志开关影响）。
     *
     * <p>HyperOS 4 反馈「右侧静音/勿扰/闹钟/耳机一直亮」，而现有日志里只有一条
     * {@code SYS status container FrameLayout id=…}：够说明抓到了容器，不够说明
     * 那几颗图标挂在谁下面、落在哪个横坐标区间。没有这份结构，改规则只能靠猜
     * （前几版"改一个漏一个"就是这么来的）。这行把容器的直接子节点连同资源名、
     * 边界、可见性一次性写出来，一条日志就能定位到是哪一支没被遮到。</p>
     */
    private static long lastTreeAt = 0L;

    private static void dumpStatusTree(View sv) {
        long now = SystemClock.elapsedRealtime();
        if (sv == null || now - lastTreeAt < 5L * 60L * 1000L) {
            return;
        }
        lastTreeAt = now;
        StringBuilder sb = new StringBuilder("SBTREE w=").append(sv.getWidth())
                .append(" h=").append(sv.getHeight())
                .append(" dim=").append(dimmed.size())
                .append(" notify=").append(notifyArea == null ? "none"
                        : notifyArea.getClass().getSimpleName())
                .append(" zone=").append(lastZone)
                .append(" | ");
        if (sv instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) sv;
            int max = Math.min(g.getChildCount(), 10);
            for (int i = 0; i < max; i++) {
                View c = g.getChildAt(i);
                if (c == null) {
                    continue;
                }
                if (i > 0) {
                    sb.append(" ; ");
                }
                sb.append(nameOf(c)).append('@').append(String.format(java.util.Locale.ROOT, "%.2f", c.getAlpha()))
                        .append(' ').append(c.getLeft()).append(',').append(c.getRight())
                        .append(c.getVisibility() == View.VISIBLE ? "" : " inv")
                        .append(c instanceof android.view.ViewGroup
                                ? "(" + ((android.view.ViewGroup) c).getChildCount() + ")" : "");
            }
        }
        XposedInit.diagForce(sb.toString());
    }

    /** 类名 + 资源名（查不到就只写 id），用于 SBTREE 行。 */
    private static String nameOf(View v) {
        String n = v.getClass().getSimpleName();
        int id = v.getId();
        if (id == 0) {
            return n;
        }
        try {
            String r = v.getResources().getResourceName(id);
            int slash = r.lastIndexOf('/');
            return n + ":" + (slash > 0 ? r.substring(slash + 1) : r);
        } catch (Throwable ignored) {
            return n + ":" + id;
        }
    }

    private static void applyHide() {
        // 状态栏：用 alpha=0 透明化而非 GONE。
        // 关键：透明不点亮像素（防烧屏效果不变），但视图保留触摸与下拉把手，
        // 第三方 App 里也能正常下拉通知栏/控制中心。
        // v2.7：tick() 在 !enableStatus 时已提前 return + applyShow()，
        // 能走到这里总闸必然是开的。删掉旧版恒真的 if (enableStatus) 冗余判断，
        // 状态栏隐藏不再与总闸语义重复；恢复统一交给暂停分支处理。
        if (statusView != null) {
            if (Config.enableStatusBar) {
                hideStatusKeepNotify();
            } else if (statusView.getAlpha() != 1f || statusChildrenHidden()) {
                // 用户在功能页关掉了「状态栏」，但导航栏仍要按周期隐藏。
                // 旧版这里没有分支：总闸一开必然调用 hideStatusKeepNotify()，
                // 于是「关掉状态栏」这个诉求根本无处表达，真机反馈为
                // 「总开关一开，状态栏和导航栏百分百一起隐藏」。
                restoreStatusChildren();
                Log.i(TAG, "status shown (switch off)");
            }
        }
        if (navView != null) {
            if (Config.enableNav) {
                if (navView.getVisibility() != View.GONE && navView.getAlpha() != 0f) {
                    setAlphaSafe(navView, 0f);
                    Log.i(TAG, "nav transparent");
                }
            } else if (navView.getAlpha() != 1f) {
                setAlphaSafe(navView, 1f);
                Log.i(TAG, "nav shown (switch off)");
            }
        }
        lastStatusBarSwitch = Config.enableStatusBar;
        lastNavSwitch = Config.enableNav;
    }

    /** 隐藏状态栏静态元素（时钟/信号/电池等），但保留通知图标区，通知照常可见 */
    private static void hideStatusKeepNotify() {
        View sv = statusView;
        if (sv == null) {
            return;
        }
        // P-1（R1）：绝不整窗透明。S2：先把旧版残留的整窗透明恢复（这是"恢复"非"隐藏"）。
        if (sv.getAlpha() != 1f) {
            setAlphaSafe(sv, 1f);
        }
        // v3.5.5：结构快照放在入口，覆盖所有隐藏路径（3.5.4 只把它写在
        // 「连通知图标一起隐藏」那一支里，默认关就等于永远不记录 —— 真机日志
        // 里一条 SBTREE 都没有，正是这个错误）。
        flushGlassDiag(sv);
        dumpStatusTree(sv);
        if (!Config.statusClockOn && !Config.statusIconsOn) {
            return;      // v3.0.20：时间与图标都关 → 整条栏保持不动
        }
        if (!(sv instanceof android.view.ViewGroup)) {
            hideKnownStaticIconsOnly(sv, 0);
            return;
        }
        android.view.ViewGroup svg = (android.view.ViewGroup) sv;
        if (Config.statusNotifyHide) {
            // v3.5.4：用户要求连通知图标一起藏。整条栏只保留正在显示的 heads-up 横幅
            // 与歌词视图，通知图标区一并透明；横幅本身仍由 isHeadsUpBanner 豁免。
            int z = dimAllExceptBanner(svg);
            lastZone = "notifyoff/z" + z;
            return;
        }
        if (notifyArea == null) {
            // v3.0.17：HyperOS 4 的类名与 AOSP 不同，Clock/Signal/Battery 匹配全不命中
            // （真机 SYS 行 dim=0），状态栏在隐藏相位完全没变化。先按几何分区透明：
            // 左区时钟 / 右区信号电池透明，中区通知图标整棵保留。
            // v3.0.18：几何命中 < 2 时再走「除通知外全透明」兜底，仍为 0 才回退类名。
            dimFallbackChain(sv, svg);
            return;
        }
        // 父容器恢复为可见，再沿「通知区路径」逐层只隐藏兄弟节点
        List<View> path = pathTo(sv, notifyArea);
        if (path == null) {
            // 通知区已经不在当前视图树里（SystemUI 重建过窗口 / 换了主题）。
            // 旧版此时会把整条栏全隐藏，用户表现为「通知图标也没了」。
            // 先就地重找一次，还找不到才走几何分区/类名降级，下一轮 checkViewsAlive 再兜底。
            Log.w(TAG, "notify area detached, re-resolve");
            findNotifyArea(sv);
            path = (notifyArea != null) ? pathTo(sv, notifyArea) : null;
        }
        if (path == null || path.size() < 2) {
            notifyArea = null;
            dimFallbackChain(sv, svg);
            return;
        }
        dimAlong(path, 0);
        setAlphaTracked(notifyArea, 1f, false);
    }

    /**
     * v3.0.17：按几何分区透明状态栏静态图标，不依赖 ROM 类名。
     *
     * <p>真机日志（HyperOS 4 / Android 17）里 {@code sv=FrameLayout@1.0 dim=0}：
     * 状态栏视图抓到了、隐藏相位也进了，但类名匹配一个都没命中，整条栏纹丝不动，
     * 用户看到的就是「状态栏偏移失效」。</p>
     *
     * <p>分区规则（按 root 宽度）：水平中心 &lt; 34% = 左侧时钟区；
     * &gt; 62% = 右侧信号/电池/网速区；中间 34%~62% 是通知图标区，整棵保留。
     * 类名含 Notification 的叶子无论落在哪个区都保留，避免通知误伤；
     * 含 heads-up 的子树直接跳过，横幅照常显示。</p>
     *
     * @return 实际透明化的叶子数量；0 表示拿不到几何信息，调用方回退类名方案。
     */
    /** v3.0.18：最近一次几何分区的诊断（宽/命中/被横幅跳过数），写进 SYS 行 */
    private static String lastZone = "";
    private static int lastZoneH = 0;
    /** v3.0.36：最近一次几何分区「实际遮掉的横向像素宽度」，用于判定命中是否真的有效 */
    private static int lastDimW = 0;
    /**
     * v3.2.9：本轮降级链里是否已遮住「关键节点」（时钟 / 电池 / 信号 / wifi）。
     *
     * <p>真机日志（HyperOS，w1280）里 f2 已经遮了 19 个节点、通知图标还在，
     * 但因为宽度判据失败又上了第 4 级整层透明，通知图标跟着一起没了。
     * 只要 f0/f2 阶段确实遮到关键节点，就不该再上整层 —— 这条是 f4 的否决项。</p>
     */
    private static boolean lastKeyHit = false;

    private static int dimByZone(android.view.ViewGroup root) {
        int w = root.getWidth();
        if (w <= 0) {
            return 0;
        }
        lastZoneH = 0;
        lastDimW = 0;
        lastKeyHit = false;
        int n = dimLeaves(root, 0, w, 0,
                (int) (w * 0.34f), (int) (w * 0.62f), w);
        lastZone = "w" + w + "/n" + n + "/h" + lastZoneH + "/aw" + lastDimW;
        return n;
    }

    /** 关键静态图标：时钟 / 电池 / 信号 / 网络。类名与 hideKnownStaticIconsOnly 同一套词表。 */
    /**
     * v3.5.8：玻璃 / 背景绘制层。
     *
     * <p>HyperLight（{@code com.kiminonawa.HyperLight}）这类柔光玻璃模块在
     * {@code com.android.systemui} 里给状态栏、通知中心铺模糊/混色背景层。它们有两个特征：
     * 带 {@code RenderEffect}，或者铺满整条宽度，而且没有文字、不是图标。
     *
     * <p>我们的隐藏是逐叶 {@code setAlpha(0)}。旧版对「无子节点、类名不带 Notification」
     * 的层一律当叶子处理 —— 玻璃层正好符合这个形状，一旦被透明就是整块玻璃消失/发黑，
     * 表现为「装了 HyperLight 后状态栏玻璃没了」。这里把这类层整棵放过：
     * 图标永远是小块，铺满整条的不可能是我们想隐藏的东西。</p>
     */
    private static boolean isGlassLayer(View v, int width) {
        String cn;
        try {
            cn = v.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT);
        } catch (Throwable t) {
            return false;
        }
        // 名字里就写着玻璃/模糊/遮罩：HyperLight 这类模块的自定义 View 通常这么起名。
        if (cn.contains("glass") || cn.contains("blur") || cn.contains("frost")
                || cn.contains("backdrop") || cn.contains("scrim")
                || cn.contains("gradient")) {
            return true;
        }
        // 真正要藏的东西一律带名字：时钟 / 通知 / 图标 / 时间。
        if (cn.contains("clock") || cn.contains("notif") || cn.contains("icon")
                || cn.contains("time") || cn.contains("glyph") || cn.contains("battery")
                || cn.contains("signal") || cn.contains("text")) {
            return false;
        }
        try {
            // 铺满整条宽度（≥90%）的无名层：只可能是背景 / 玻璃 / 遮罩。
            // 状态栏图标最宽也就几颗小方块；时钟再宽也到不了九成。
            if (width > 0 && v.getWidth() >= width * 0.9f) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * v3.5.8：把上一轮被当成玻璃层跳过的情况写进日志，然后清零。
     *
     * <p>5 分钟一条。{@code hl=1} 表示状态栏子树里确实出现了 HyperLight 的类或资源名 ——
     * 有这一行，HyperLight 到底加了几层、叫什么，下一份日志直接能看出来，不用再猜。</p>
     */
    private static void flushGlassDiag(View sv) {
        if (lastGlassSkips > 0) {
            long now = SystemClock.elapsedRealtime();
            if (now - lastGlassDiag >= 300_000L) {
                lastGlassDiag = now;
                XposedInit.diagForce("GLASS skip=" + lastGlassSkips
                        + " hl=" + (hasHyperLight(sv, 0) ? 1 : 0)
                        + " names=" + lastGlassNames);
            }
        }
        lastGlassSkips = 0;
        lastGlassNames.setLength(0);
    }

    /** 记一个被跳过的玻璃层类名（最多 3 个，避免日志刷长）。 */
    private static void noteGlass(View v) {
        try {
            if (lastGlassNames.length() > 60) {
                return;
            }
            if (lastGlassNames.length() > 0) {
                lastGlassNames.append(',');
            }
            lastGlassNames.append(v.getClass().getSimpleName());
        } catch (Throwable ignored) {
        }
    }

    /** 子树里有没有 HyperLight 的痕迹（类名 / 资源名带 hyperlight / kiminonawa）。 */
    private static boolean hasHyperLight(View v, int depth) {
        if (v == null || depth > 6) {
            return false;
        }
        try {
            String cn = v.getClass().getName().toLowerCase(java.util.Locale.ROOT);
            if (cn.contains("hyperlight") || cn.contains("kiminonawa")) {
                return true;
            }
            String id = nameOf(v);
            if (id != null && (id.contains("hyperlight") || id.contains("kiminonawa"))) {
                return true;
            }
            if (v instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    if (hasHyperLight(g.getChildAt(i), depth + 1)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isKeyStaticIcon(View v) {
        String n = v.getClass().getSimpleName();
        return n.contains("Clock") || n.contains("Signal") || n.contains("Battery")
                || n.contains("Wifi") || n.contains("Network") || n.contains("Mobile")
                || n.contains("Carrier") || n.contains("Operator");
    }

    /**
     * v3.5.4：状态类小图标 —— 静音 / 勿扰 / 闹钟 / 耳机 / 蓝牙 / 定位 / 投屏 …
     *
     * <p>它们和时钟 / 信号 / 电量一样是常亮点，但位置常常紧贴居中时钟，
     * 落在几何分区里被当成「通知保留带」而漏掉（HyperOS 4 真机反馈就是这几颗一直在）。
     * 类名和资源 id 一起认：HyperOS 用 {@code MiuiStatusBarIconView} 这类泛类名，
     * 只能靠资源名区分；AOSP 反之。任一边命中即算。</p>
     */
    private static final String[] GLYPH_WORDS = {
            "mute", "zen", "dnd", "downtime", "alarm", "headset", "headphone",
            "earphone", "vibrat", "bluetooth", "location", "nfc", "cast",
            "hotspot", "airplane", "volte", "vowifi", "sdcard", "sd_card"};

    private static boolean isSystemGlyph(View v) {
        String n = v.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT);
        for (String w : GLYPH_WORDS) {
            if (n.contains(w)) {
                return true;
            }
        }
        int id = v.getId();
        if (id == 0) {
            return false;
        }
        try {
            String r = v.getResources().getResourceName(id).toLowerCase(java.util.Locale.ROOT);
            for (String w : GLYPH_WORDS) {
                if (r.contains(w)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // 资源名查不到（编译期裁掉 / 非本包资源）→ 只按类名判定
        }
        return false;
    }

    /** v3.5.4：状态类小图标不受「中间通知保留带」限制，只按所在侧开关决定。 */
    private static boolean glyphAllowed(int cx, int w) {
        if (w <= 0) {
            return false;
        }
        return cx < (int) (w * 0.34f) ? Config.statusClockOn : Config.statusIconsOn;
    }

    private static int dimLeaves(View v, int left, int right, int depth,
                                 int leftLimit, int rightLimit, int width) {
        if (v == null || depth > ICON_SCAN_MAX_DEPTH) {
            return 0;
        }
        if (v.getVisibility() != View.VISIBLE || v.getAlpha() <= 0.01f) {
            return 0;
        }
        // v3.2.8：歌词视图整棵跳过 —— 逐叶透明会把 HyperLyric 的状态栏歌词一起抹掉
        if (isLyricView(v)) {
            return 0;
        }
        // v3.2.1：无子 ViewGroup（ComposeView / 自绘容器）当叶子处理。
        // AOSP 16 的时钟与系统图标由 Compose 直接绘制，没有子 View，
        // 旧口径一律 return 0 —— 三级链全跑完也遮不到它们（Pixel 真机 dim=3 却无变化）。
        if (v instanceof android.view.ViewGroup && ((android.view.ViewGroup) v).getChildCount() > 0) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            int n = 0;
            for (int i = 0; i < g.getChildCount(); i++) {
                View c = g.getChildAt(i);
                if (c == null || c.getVisibility() == View.GONE) {
                    continue;
                }
                if (isHeadsUpBanner(c) && isHeadsUpVisible(c)) {
                    // v3.0.18：只跳过「真正在显示的横幅容器」本身。
                    // 旧版 containsHeadsUp(c, 0) 会把整个右侧系统图标容器一起跳过
                    // （真机 dim=1 即由此而来），状态栏看起来几乎没有变化。
                    lastZoneH++;
                    continue;
                }
                n += dimLeaves(c, left + c.getLeft(), left + c.getRight(), depth + 1,
                        leftLimit, rightLimit, width);
            }
            return n;
        }
        if (isGlassLayer(v, width)) {
            lastGlassSkips++;          // v3.5.8：玻璃层记账，见 GLASS 诊断行
            noteGlass(v);
            return 0;
        }
        String n = v.getClass().getSimpleName();
        boolean glyph = isSystemGlyph(v);
        // v3.5.4：通知图标默认保留；用户打开「连通知图标一起隐藏」后一起清。
        // 状态类小图标（静音/勿扰/闹钟/耳机）不算通知，走下面的独立判据。
        if (!glyph && !Config.statusNotifyHide && n.contains("Notification")) {
            return 0;
        }
        int cx = (left + right) / 2;
        if (glyph || cx < leftLimit || cx > rightLimit) {
            if (glyph ? !glyphAllowed(cx, width) : !sideAllowed(cx, width)) {
                return 0;      // 该侧开关关掉：保留
            }
            setAlphaTracked(v, 0f, true);
            if (isKeyStaticIcon(v)) {
                lastKeyHit = true;   // v3.2.9：关键节点（时钟/电池/信号）已遮
            }
            // v3.0.36：记下实际遮掉的横向像素宽度。判定成败要靠「盖住多宽」，
            // 不能靠「遮了几个」——一个占满整条的时钟只算 1 个，两个装饰小球算 2 个。
            // v3.2：真机日志里 aw 恒为 0（叠算出来的 right-left 在某些 ROM 上是 0），
            // 导致「宽度够不够」永远判失败、每轮都多跑一遍兜底。这里用 View 自身宽度兜底。
            // v3.2.9：反过来了 —— 先取 View 自身宽度，right-left 只在宽度不可信时兜底。
            // 真机日志（HyperOS，w1280）里 aw 恒 0 正是「两个值都是 0」，优先 getWidth()
            // 才拿得到真实宽度；否则 f2 遮了 19 个节点仍判「不够宽」，硬走整层兜底。
            int aw = v.getWidth();
            if (aw <= 0) {
                aw = right - left;
            }
            lastDimW += Math.max(0, aw);
            return 1;
        }
        return 0;
    }

    /**
     * v3.0.18：几何分区命中不足时的强兜底 —— 除通知分支外，整棵状态栏全部透明。
     *
     * <p>真机 v3.0.17 的 {@code dim=1} 说明状态栏视图树与分区假设不一致：右侧系统图标
     * 整支被 heads-up 误判跳过，只剩一个时钟叶子被透明。这里退一步递归遍历，
     * 凡类名/资源名带 notification 的分支、以及真正显示中的横幅容器一律保留，
     * 其余叶子全透明 —— 效果是「状态栏只剩通知」，隐藏明确可见且通知不误伤。</p>
     */
    private static int dimAllExceptNotify(android.view.ViewGroup root) {
        int w = root.getWidth();
        int n = 0;
        for (int i = 0; i < root.getChildCount(); i++) {
            View c = root.getChildAt(i);
            if (c == null || c.getVisibility() == View.GONE) {
                continue;
            }
            if (isLyricView(c)) {
                continue;          // v3.2.8：歌词视图整棵保留
            }
            if (c instanceof android.view.ViewGroup
                    && ((android.view.ViewGroup) c).getChildCount() > 0) {
                if (isHeadsUpBanner(c) && isHeadsUpVisible(c)) {
                    lastZoneH++;
                    continue;          // 只跳过真正显示中的横幅容器本身
                }
                n += dimTreeExceptNotify((android.view.ViewGroup) c,
                        c.getLeft(), c.getRight(), w);
            } else {
                if (isNotifyish(c) && !Config.statusNotifyHide) {
                    continue;          // 通知图标叶子保留（v3.5.4 开关打开则一起清）
                }
                int ccx = (c.getLeft() + c.getRight()) / 2;
                if (isSystemGlyph(c) ? !glyphAllowed(ccx, w) : !sideAllowed(ccx, w)) {
                    continue;          // v3.0.20：该侧开关关掉 → 保留
                }
                if (isKeyStaticIcon(c)) {
                    lastKeyHit = true;  // v3.2.9：f2 已遮到关键节点
                }
                setAlphaTracked(c, 0f, true);
                n++;
            }
        }
        return n;
    }

    private static int dimTreeExceptNotify(android.view.ViewGroup g,
                                           int left, int right, int w) {
        int n = 0;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c == null || c.getVisibility() == View.GONE) {
                continue;
            }
            if (isLyricView(c)) {
                continue;          // v3.2.8：歌词视图整棵保留
            }
            int cl = left + c.getLeft();
            int cr = left + c.getRight();
            if (c instanceof android.view.ViewGroup
                    && ((android.view.ViewGroup) c).getChildCount() > 0) {
                if (isHeadsUpBanner(c) && isHeadsUpVisible(c)) {
                    lastZoneH++;
                    continue;
                }
                n += dimTreeExceptNotify((android.view.ViewGroup) c, cl, cr, w);
            } else {
                if (isGlassLayer(c, w)) {
                    lastGlassSkips++;
                    noteGlass(c);
                    continue;
                }
                if (isNotifyish(c) && !Config.statusNotifyHide) {
                    continue;
                }
                int ccx = (cl + cr) / 2;
                if (isSystemGlyph(c) ? !glyphAllowed(ccx, w) : !sideAllowed(ccx, w)) {
                    continue;
                }
                if (isKeyStaticIcon(c) || isSystemGlyph(c)) {
                    lastKeyHit = true;  // v3.2.9：关键节点（时钟/电池/信号/状态小图标）
                }
                setAlphaTracked(c, 0f, true);
                n++;
            }
        }
        return n;
    }

    /**
     * 严格判定「heads-up 悬浮横幅」：类名或资源名带 heads_up / headsup 才算，
     * 不再用 notification 关键字（HyperOS 4 的通知图标区资源名同样带 notification，
     * 旧判据会把它当横幅整支跳过，真机 dim=1 就是这么来的）。
     */
    private static boolean isHeadsUpBanner(View v) {
        String n = v.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT);
        if (n.contains("heads_up") || n.contains("headsup") || n.contains("heads-up")) {
            return true;
        }
        try {
            if (v.getId() == 0) {
                return false;
            }
            String r = v.getResources().getResourceName(v.getId())
                    .toLowerCase(java.util.Locale.ROOT);
            return r.contains("heads_up") || r.contains("headsup") || r.contains("heads-up");
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * v3.0.20：状态栏左右两侧的独立开关（隐藏时间 / 隐藏右侧图标）。
     *
     * <p>两个都开时返回 true —— 保持 v3.0.19 已验证的「整栏除通知外全清」行为；
     * 只开一侧时按水平中心分区：左区（&lt;34%）归时间开关，右区（&gt;62%）归图标开关，
     * 中间 34%~62% 是通知图标区，任何情况下都不清。</p>
     */
    private static boolean sideAllowed(int cx, int w) {
        if (w <= 0) {
            return false;
        }
        int left = (int) (w * 0.34f);
        int right = (int) (w * 0.62f);
        if (Config.statusClockOn && Config.statusIconsOn) {
            return true;
        }
        if (cx >= left && cx <= right) {
            return false;
        }
        return cx < left ? Config.statusClockOn : Config.statusIconsOn;
    }

    /**
     * 第三级（必胜）兜底：除正在显示的横幅容器外，整棵状态栏一律透明。
     * <p>前两级都命中不足时才会走到这里，用于 ROM 把整条状态栏自绘在一个 View 里的情况。
     * heads-up 横幅在 HyperOS/AOSP 都是独立窗口，不在 statusView 子树内，
     * 因此这里不会误伤横幅；下拉通知面板同样在独立窗口，也不受影响。</p>
     */
    private static int dimAllExceptBanner(android.view.ViewGroup root) {
        int w = root.getWidth();
        int n = 0;
        for (int i = 0; i < root.getChildCount(); i++) {
            View c = root.getChildAt(i);
            if (c == null || c.getVisibility() == View.GONE) {
                continue;
            }
            if (isLyricView(c)) {
                continue;          // v3.2.8：歌词视图整棵保留
            }
            if (isHeadsUpBanner(c) && isHeadsUpVisible(c)) {
                continue;
            }
            if (c instanceof android.view.ViewGroup
                    && ((android.view.ViewGroup) c).getChildCount() > 0) {
                n += dimTreeAllExceptBanner((android.view.ViewGroup) c,
                        c.getLeft(), c.getRight(), w);
            } else {
                int ccx = (c.getLeft() + c.getRight()) / 2;
                if (isSystemGlyph(c) ? !glyphAllowed(ccx, w) : !sideAllowed(ccx, w)) {
                    continue;
                }
                setAlphaTracked(c, 0f, true);
                n++;
            }
        }
        return n;
    }

    private static int dimTreeAllExceptBanner(android.view.ViewGroup g,
                                              int left, int right, int w) {
        int n = 0;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c == null || c.getVisibility() == View.GONE) {
                continue;
            }
            if (isLyricView(c)) {
                continue;          // v3.2.8：歌词视图整棵保留
            }
            int cl = left + c.getLeft();
            int cr = left + c.getRight();
            if (isHeadsUpBanner(c) && isHeadsUpVisible(c)) {
                continue;
            }
            if (c instanceof android.view.ViewGroup
                    && ((android.view.ViewGroup) c).getChildCount() > 0) {
                n += dimTreeAllExceptBanner((android.view.ViewGroup) c, cl, cr, w);
            } else {
                if (isGlassLayer(c, w)) {
                    lastGlassSkips++;
                    noteGlass(c);
                    continue;
                }
                int ccx = (cl + cr) / 2;
                if (isSystemGlyph(c) ? !glyphAllowed(ccx, w) : !sideAllowed(ccx, w)) {
                    continue;
                }
                setAlphaTracked(c, 0f, true);
                n++;
            }
        }
        return n;
    }

    /**
     * 状态栏隐藏的三级降级链（v3.0.18）：
     * <ol>
     * <li>几何分区：左时钟 / 右信号电池透明，中间通知区保留；</li>
     * <li>除通知外全透明：递归所有容器（不再整体跳过），通知叶子保留；</li>
     * <li>除横幅外全透明：只留真正在显示的 heads-up，其余全透明（必胜）。</li>
     * </ol>
     * 三级都为 0 才回退旧类名方案（不放弃旧 ROM）。命中数与层级写进 SYS 行的 zone=。
     */
    private static int dimFallbackChain(View sv, android.view.ViewGroup svg) {
        // v3.0.36：整条链的成败判据从「遮了几个」换成「遮了多宽」。
        //
        // 旧版是 `if (z >= 2) return z;` —— 只要碰到 2 个节点就当分区成功、提前收工。
        // Pixel 真机 zone=w1080/n1/f2=3 就是被这条判死的：遮掉 3 个装饰节点算成功，
        // 而时钟（Clock）、电池（BatteryMeterView）一个没碰，用户看到「状态栏没反应」。
        // 快手那边同理：遮住一条细边就被判成功，正是「半拉隐藏、就显示一两个」。
        //
        // 现在的规则：
        //   1. 几何分区遮掉的横向像素 ≥ 55% 才算真成功，直接返回；
        //   2. 否则一律往下走到「除通知外全遮」，不够再走「除横幅外全遮」（必胜）；
        //   3. 只要几何路线没成功，最后**无条件**补一遍类名兜底。
        //      Pixel 的 Clock / BatteryMeterView / ModernStatusBarMobileView、
        //      小米的 MiuiClock 都在关键词表里，这一遍基本能扫干净。
        int w = svg.getWidth();
        int z = dimByZone(svg);
        if (z >= 2 && w > 0 && lastDimW >= w * 0.55f) {
            return z;
        }
        // v3.2.9：几何阶段是否已遮到关键节点，先留一份快照（f2 会继续累加 lastKeyHit）
        boolean keyZone = lastKeyHit;
        z = dimAllExceptNotify(svg);
        lastZone += "/f2=" + z;
        boolean keyNotify = lastKeyHit;
        if (z < 2) {
            z = dimAllExceptBanner(svg);
            lastZone += "/f3=" + z;
        }
        hideKnownStaticIconsOnly(sv, 0);
        // v3.2.9：f4 否决项 —— f0/f2 只要确实遮到时钟/电池/信号，就到此为止。
        //
        // 真机（HyperOS，w1280）的 zone=w1280/n1/h0/aw0/f2=19/f4=1 就是反例：
        // f2 已经遮了 19 个节点、通知图标还在，宽度判据却因 aw=0 失败，于是又走整层
        // 透明，把通知图标一起抹掉 —— 与「通知绝不误伤」冲突。现在有这条守卫，
        // HyperOS 停在 f2（通知保留），Pixel 上关键节点没命中时 f4 照旧兜底。
        if (z >= 2 && (keyZone || keyNotify)) {
            lastZone += "/f4key";
            return z;
        }
        // v3.2.1：上面几段都只作用在「能遍历到的节点」上。AOSP 16 的时钟与系统图标
        // 若由 Compose 直接绘制（无子 View），或 alpha 被 SystemUI 每帧重置，
        // 全部落空 —— 真机 v3.0.27 的 dim=3 / zone=w1080/n1/h0/f2=3 正是这个现场。
        // 这里补「整层透明」必胜项：v2.5.2 就靠这一招在 Pixel 10 Pro XL 上一直有效。
        if (dimWholeBarIfSafe(sv, svg)) {
            lastZone += "/f4=1";
            return 1;
        }
        return z;
    }

    /** 类名或资源名带 notification 的视图 = 通知图标/通知区，永远保留。 */
    private static boolean isNotifyish(View v) {
        String n = v.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT);
        if (n.contains("notification")) {
            return true;
        }
        try {
            return v.getId() != 0 && v.getResources().getResourceName(v.getId())
                    .toLowerCase(java.util.Locale.ROOT).contains("notification");
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * P-1 保守降级：递归只透明"子树不含 heads-up 的静态图标叶子"。
     * 命中 0 则什么都不做（fail-safe 到"不隐藏"）。诊断计数供真机评估降级频率（S4）。
     */
    private static void hideKnownStaticIconsOnly(View v, int depth) {
        if (v == null || depth > ICON_SCAN_MAX_DEPTH) {
            return;
        }
        if (isLyricView(v)) {
            return;                    // v3.2.8：歌词子树整支跳过
        }
        if (containsHeadsUp(v, 0)) {
            return;                    // 该子树含 heads-up → 整支跳过（祖先链保护）
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                hideKnownStaticIconsOnly(g.getChildAt(i), depth + 1);
            }
            return;
        }
        String n = v.getClass().getSimpleName();
        if (n.contains("Clock") || n.contains("Signal") || n.contains("Battery")
                || n.contains("Wifi") || n.contains("Network") || n.contains("Mobile")
                || n.contains("Carrier") || n.contains("Operator")
                || isSystemGlyph(v)) {           // v3.5.4：状态小图标一并兜住
            setAlphaTracked(v, 0f, true);   // 记账，restoreStatusChildren 原样恢复
        }
    }

    /** 从 root 到 target 的完整路径（root → … → target）；target 不在 root 下返回 null。 */
    private static List<View> pathTo(View root, View target) {
        List<View> path = new ArrayList<>();
        View cur = target;
        while (cur != null) {
            path.add(0, cur);
            if (cur == root) {
                return path;
            }
            android.view.ViewParent p = cur.getParent();
            if (!(p instanceof View)) {
                return null;
            }
            cur = (View) p;
        }
        return null;
    }

    /**
     * 沿路径隐藏：路径上的容器保持 alpha=1，其余兄弟节点透明。
     *
     * <p>只「保留通知区的直接父容器」会把同容器里的时钟一起留下（Flyme 的
     * mz_clock 就在左侧容器里）；只隐藏直接子节点又会让通知跟着消失。
     * 正确做法是沿路径逐层剥：每一层保留通往通知区的那一支，其余全部透明。</p>
     */
    private static void dimAlong(List<View> path, int idx) {
        View parent = path.get(idx);
        if (!(parent instanceof android.view.ViewGroup)) {
            return;
        }
        View keep = (idx + 1 < path.size()) ? path.get(idx + 1) : null;
        android.view.ViewGroup g = (android.view.ViewGroup) parent;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c == null || c.getVisibility() == View.GONE) {
                continue;
            }
            if (c == keep) {
                setAlphaTracked(c, 1f, false);
                // 只在「中间容器」上继续下钻；通知区本身要整棵保留，
                // 再往下走会把通知图标自己 setAlpha(0)，等于没保住通知。
                if (c != notifyArea) {
                    dimAlong(path, idx + 1);
                }
            } else if (isLyricView(c)) {
                // v3.2.8：歌词视图与横幅同级 —— 保持原样，不透明、不记账
                setAlphaTracked(c, 1f, false);
            } else if (containsHeadsUp(c, 0)) {
                // P-1（R2）：c 自身或子树含横幅 → 整支保持原样，不透明、不记账（INV-1）
                setAlphaTracked(c, 1f, false);
            } else {
                setAlphaTracked(c, 0f, true);
            }
        }
    }

    /** 改 alpha 并记账：只有我们改过的视图才会在恢复时被点亮。 */
    private static void setAlphaTracked(View v, float alpha, boolean track) {
        setAlphaSafe(v, alpha);
        if (track && !dimmed.contains(v)) {
            dimmed.add(v);
        }
    }

    /**
     * v3.2.32：Vector 注入的 SystemUI 里，状态栏 {@code RegionInterceptingFrameLayout}
     * 可能由非主线程创建；从主线程直接 {@code setAlpha()} 会触发
     * {@code CalledFromWrongThreadException}（异常被 ViewRootImpl 吞掉，但隐藏不生效）。
     * 有 AttachInfo 时走该 View 自己的 Handler，没有则仍直接改。
     */
    private static void setAlphaSafe(View v, float alpha) {
        if (v == null || v.getAlpha() == alpha) {
            return;
        }
        Handler h = v.getHandler();
        if (h != null && h.getLooper() != Looper.myLooper()) {
            h.post(() -> {
                try {
                    if (v.getAlpha() != alpha) {
                        v.setAlpha(alpha);
                    }
                } catch (Throwable ignored) {
                }
            });
        } else {
            v.setAlpha(alpha);
        }
    }

    /**
     * v3.2.1：整层透明兜底 —— AOSP / Pixel / Compose 自绘状态栏的「必胜项」。
     *
     * <p>为什么必须补回来：v2.5.2 及更早的做法是「按 id 找到整条栏 → setAlpha(0)
     * 整层消失」，不看内部结构，所以在 Pixel 10 Pro XL（AOSP 16）上一直有效。
     * v3.x 为了不误伤通知图标与横幅，把「整窗透明」封死，改成逐叶 / 沿通知区
     * 路径只遮兄弟；遇上 Compose 自绘或属性被每帧重置的栏，三级链全跑完也只遮到
     * 几个不承载图标的节点（真机 v3.0.27：sv=FrameLayout@1.0 dim=3
     * zone=w1080/n1/h0/f2=3），用户看到的就是「开了跟没开一样」。</p>
     *
     * <p>安全边界（用户硬约束：不影响悬浮通知）：
     * <ol>
     * <li>栏内若存在「正在显示的 heads-up 横幅」子树，放弃整层（宁可不遮也不误伤）；</li>
     * <li>heads-up 在 AOSP / HyperOS 上都是独立窗口，本就不在 statusView 子树内；</li>
     * <li>下拉通知面板与锁屏通知同样是独立窗口，不受整层 alpha 影响；</li>
     * <li>只有前面几段「遮得不够宽」时才走到这里，能正常遮的机型不会被它接管；</li>
     * <li>「隐藏时间 / 隐藏右侧图标」只开一侧时不做整层，避免清掉用户想留的那一侧。</li>
     * </ol>
     * 代价：状态栏内的通知图标会跟着消失 —— 与 v2.5.2 的既有行为一致。</p>
     */
    private static boolean dimWholeBarIfSafe(View sv, android.view.ViewGroup svg) {
        if (sv == null || svg == null) {
            return false;
        }
        if (!Config.statusClockOn || !Config.statusIconsOn) {
            return false;
        }
        if (hasLiveHeadsUp(svg, 0)) {
            return false;
        }
        if (hasLyricView(svg, 0)) {
            // v3.2.8：整层透明必然把状态栏歌词一起抹掉 —— 宁可不遮也不误伤歌词
            return false;
        }
        if (sv.getAlpha() <= 0.01f) {
            return true;
        }
        setAlphaTracked(sv, 0f, true);
        Log.i(TAG, "whole bar transparent (f4 fallback): " + desc(sv));
        return true;
    }

    /** 栏内是否存在「真正显示中」的 heads-up 横幅（整层透明前必须确认）。 */
    private static boolean hasLiveHeadsUp(android.view.ViewGroup g, int depth) {
        if (depth > HEADS_UP_SCAN_MAX_DEPTH) {
            return false;
        }
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c == null || c.getVisibility() == View.GONE) {
                continue;
            }
            if (isHeadsUpBanner(c) && isHeadsUpVisible(c)) {
                return true;
            }
            if (c instanceof android.view.ViewGroup
                    && hasLiveHeadsUp((android.view.ViewGroup) c, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    private static void applyShow() {
        restoreStatusChildren();
        islandHid = false;
        if (navView != null && navView.getAlpha() != 1f) {
            setAlphaSafe(navView, 1f);
            Log.i(TAG, "nav shown");
        }
    }

    /**
     * 状态栏里是否有子容器仍处于透明态。
     *
     * <p>父容器 alpha 恢复不等于子容器恢复：隐藏是逐个 setAlpha(0) 的，
     * 关掉「状态栏」开关时必须同样逐个还原。只看父容器会漏判，
     * 导致关了开关图标还是不见。</p>
     */
    private static boolean statusChildrenHidden() {
        return !dimmed.isEmpty() || (statusView != null && statusView.getAlpha() != 1f);
    }

    /**
     * 恢复状态栏父容器与「被我们透明化」的子容器。
     *
     * <p>v2.7.4：不再无差别把所有子视图 alpha 设回 1。ROM 自己管理的装饰
     * （Flyme 挖孔黑边、HyperOS 的瞬时隐藏层）本来就不是我们改的，
     * 一律点亮会让状态栏在恢复瞬间闪一下。</p>
     */
    private static void restoreStatusChildren() {
        for (int i = 0; i < dimmed.size(); i++) {
            View v = dimmed.get(i);
            try {
                if (v != null && v.getAlpha() != 1f) {
                    setAlphaSafe(v, 1f);
                }
            } catch (Throwable ignored) {
            }
        }
        dimmed.clear();
        if (statusView != null && statusView.getAlpha() != 1f) {
            setAlphaSafe(statusView, 1f);
            Log.i(TAG, "status shown");
        }
    }

    /**
     * 暂停原因。原来无论灭屏、名单命中还是总开关关闭都打印「总开关关闭」，
     * 真机日志里会出现「status=true 却报总开关关闭」这类自相矛盾的记录，
     * 排障时把人引向错误方向。三种原因必须分开写。
     */
    private static String pauseReason(boolean screenOn, boolean intervene, String top,
                                      boolean livePause) {
        if (!screenOn) {
            return "灭屏";
        }
        if (!Config.enableStatus) {
            return "总开关关闭";
        }
        if (livePause) {
            return "直播中暂停 top=" + top;
        }
        if (!intervene) {
            return "当前模式不干预该前台包 mode=" + Config.listMode + " top=" + top;
        }
        return "未知条件";
    }

    /** 缓存 PowerManager 实例与 Method：每轮 tick 都 getMethod 会白白吃一次反射查找。 */
    private static Object powerManager;
    private static java.lang.reflect.Method isInteractiveMethod;

    private static boolean isScreenOn() {
        try {
            if (powerManager == null) {
                View v = (statusView != null) ? statusView : navView;
                if (v == null) {
                    return true;
                }
                Context ctx = v.getContext();
                powerManager = ctx.getSystemService(Context.POWER_SERVICE);
                if (powerManager == null) {
                    return true;
                }
                isInteractiveMethod = powerManager.getClass().getMethod("isInteractive");
            }
            // 反射调用 PowerManager.isInteractive()，避免编译期依赖
            return (Boolean) isInteractiveMethod.invoke(powerManager);
        } catch (Throwable t) {
            powerManager = null;
            isInteractiveMethod = null;
            return true;
        }
    }

    /**
     * 获取前台应用包名（SystemUI 为系统进程，可查全局任务）。
     * 多层兜底：不同 ROM（HyperOS3/4、原生、其他定制）反射路径可能失败，逐级降级，
     * 任一成功即返回，避免黑名单因取不到前台包而失效。
     */
    /**
     * v2.7.5：ActivityTaskManager 的 Class 与 Service 缓存。
     *
     * <p>旧版每轮 tick 都 {@code Class.forName} 三次 + {@code getService()} 三次 ——
     * Class.forName 走 ClassLoader 锁、getService 是一次 Binder，两个加起来每 2 秒
     * 就有 4~6 次跨进程往返，而前台包绝大多数时候根本没变。
     * 现在 Class 只查一次，Service 代理缓存复用，结果再套一层 1 秒缓存。</p>
     */
    private static Class<?> atmsClass;
    private static Object atmsService;
    private static String lastTopCache = "";
    private static long lastTopAt = 0L;

    private static Object atms() {
        try {
            if (atmsClass == null) {
                atmsClass = Class.forName("android.app.ActivityTaskManager");
            }
            if (atmsService == null) {
                atmsService = XposedHelpers.callStaticMethod(atmsClass, "getService");
            }
            return atmsService;
        } catch (Throwable t) {
            atmsClass = null;
            atmsService = null;
            return null;
        }
    }

    private static String currentTopPackage() {
        long now = SystemClock.elapsedRealtime();
        // 同一轮 tick 里 isScreenOn / 名单判定 / 日志都要用，只查一次。
        // v3.2.5 功耗：缓存 1 秒 → 3 秒，与 MIN_TICK_MS 对齐。1 秒缓存意味着
        // 每 3 秒的 tick 里至少有 1 次必然穿透到 ATMS（一次跨进程 binder），
        // 而前台包切换本来就要靠窗口事件/下一轮感知，3 秒完全够用。
        // v3.4.35：3 秒 → 6 秒。3 秒缓存配 3 秒 tick 等于「每轮必然过期」——
        // 缓存形同虚设，SystemUI 一天照样打 28800 次 binder 把 system_server 叫醒。
        // 6 秒后每两轮才查一次，代价只是切到白名单应用后最多多遮 6 秒
        //（隐藏周期本身是 30/10 秒，体感上分不出来）。
        if (now - lastTopAt < 6000L && !lastTopCache.isEmpty()) {
            return lastTopCache;
        }
        String pkg = queryTopPackage();
        if (!pkg.isEmpty()) {
            lastTopCache = pkg;
            lastTopAt = now;
        }
        return pkg;
    }

    private static String queryTopPackage() {
        // 候选0：getFocusedRootTaskInfo() → 当前聚焦任务（API31+，Android12+/HyperOS 最可靠）
        try {
            Object atms = atms();
            if (atms != null) {
                Object info = XposedHelpers.callMethod(atms, "getFocusedRootTaskInfo");
                if (info != null) {
                    String top = topActivityOf(info);
                    if (top != null) {
                        return top;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "getFocusedRootTaskInfo failed: " + t);
        }
        // 候选1：ActivityTaskManager.getService().getTasks(1, false) → topActivity（Android 10+ 主流）
        try {
            Object atms = atms();
            if (atms == null) {
                throw new IllegalStateException("no atms");
            }
            Object tasks = XposedHelpers.callMethod(atms, "getTasks", 1, false);
            if (tasks instanceof List && !((List<?>) tasks).isEmpty()) {
                Object task = ((List<?>) tasks).get(0);
                String top = topActivityOf(task);
                if (top != null) {
                    return top;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "ATMS.getTasks(1,false) failed: " + t);
        }
        // 候选2：getTasks(1, true)（withResolvedActivity 为 true 时字段更完整）
        try {
            Object atms = atms();
            if (atms == null) {
                throw new IllegalStateException("no atms");
            }
            Object tasks = XposedHelpers.callMethod(atms, "getTasks", 1, true);
            if (tasks instanceof List && !((List<?>) tasks).isEmpty()) {
                Object task = ((List<?>) tasks).get(0);
                String top = topActivityOf(task);
                if (top != null) {
                    return top;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "ATMS.getTasks(1,true) failed: " + t);
        }
        // 候选3：ActivityManager.getRunningTasks(1)（老 API，部分 ROM 仍可用）
        try {
            Object am = XposedHelpers.callStaticMethod(
                    Class.forName("android.app.ActivityManager"), "getService");
            Object tasks = XposedHelpers.callMethod(am, "getRunningTasks", 1);
            if (tasks instanceof List && !((List<?>) tasks).isEmpty()) {
                Object task = ((List<?>) tasks).get(0);
                String top = topActivityOf(task);
                if (top != null) {
                    return top;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "AM.getRunningTasks failed: " + t);
        }
        return "";
    }

    /**
     * 从 RunningTaskInfo / RootTaskInfo 取前台 Activity 包名。
     * 优先 topActivity 字段；再反射扫描字段，但按语义分优先级：
     *   - 字段名含 activity/top 的 ComponentName/Intent 优先（当前页）；
     *   - baseIntent/root 只作最后兜底（它是任务入口，不是当前页，误取会导致白名单永远不中）；
     * 最后才退 baseIntent。
     */
    private static String topActivityOf(Object task) {
        if (task == null) {
            return null;
        }
        // 快速路径：topActivity（AOSP 标准字段）
        String fast = readComponentPkg(task, "topActivity");
        if (fast != null) {
            return fast;
        }
        // 反射扫描全部字段：优先"当前活动"相关字段，baseIntent/root 作兜底
        String genericPkg = null;
        String baseIntentPkg = null;
        try {
            for (java.lang.reflect.Field f : task.getClass().getDeclaredFields()) {
                f.setAccessible(true);
                Object val;
                try {
                    val = f.get(task);
                } catch (Throwable ignored) {
                    continue;
                }
                String n = f.getName().toLowerCase();
                String p;
                if (val instanceof ComponentName) {
                    p = pkgOf((ComponentName) val);
                } else if (val instanceof Intent) {
                    p = pkgOf((Intent) val);
                } else {
                    continue;
                }
                if (p == null) {
                    continue;
                }
                if (n.contains("baseintent") || n.contains("root")) {
                    baseIntentPkg = p;
                } else if (n.contains("activity") || n.contains("top")) {
                    return p; // 明确是当前活动字段，直接返回
                } else {
                    genericPkg = p; // 未分类字段暂存，最后兜底
                }
            }
        } catch (Throwable ignored) {
        }
        if (genericPkg != null) {
            return genericPkg;
        }
        // 最后兜底：baseIntent（仅当上面全失败）
        String base = readComponentPkg(task, "baseIntent");
        if (base == null) {
            base = baseIntentPkg;
        }
        return base;
    }

    private static String readComponentPkg(Object task, String field) {
        try {
            ComponentName c = (ComponentName) XposedHelpers.getObjectField(task, field);
            return pkgOf(c);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String pkgOf(ComponentName c) {
        if (c == null || c.getPackageName() == null || c.getPackageName().isEmpty()) {
            return null;
        }
        return c.getPackageName();
    }

    private static String pkgOf(Intent in) {
        if (in == null || in.getComponent() == null) {
            return null;
        }
        String p = in.getComponent().getPackageName();
        return (p == null || p.isEmpty()) ? null : p;
    }

    /**
     * 热重载退役（旧一代代码里执行）。
     *
     * <p>框架只会 unhook 方法钩子，**不会**帮我们撤掉已经排进主线程 Looper 的
     * 周期任务、也不会把已经 setAlpha(0) 的视图点亮 —— 不主动退役的话，
     * 热重载后旧一代的循环继续跑、新一代又起一套，表现是日志翻倍、状态栏反复闪，
     * 而且旧类加载器永远回收不掉。</p>
     */
    static void shutdownForReload() {
        retired = true;
        try {
            handler.removeCallbacksAndMessages(null);
        } catch (Throwable ignored) {
        }
        try {
            releaseTouchReceiver();
        } catch (Throwable ignored) {
        }
        cycleScheduled = false;
        try {
            restoreStatusChildren();
        } catch (Throwable ignored) {
        }
        try {
            if (navView != null && navView.getAlpha() != 1f) {
                setAlphaSafe(navView, 1f);
            }
        } catch (Throwable ignored) {
        }
        try {
            if (keyguardClockView != null && keyguardClockView.getAlpha() != 1f) {
                setAlphaSafe(keyguardClockView, 1f);
            }
        } catch (Throwable ignored) {
        }
        try {
            PixelShift.shutdown();
        } catch (Throwable ignored) {
        }
        try {
            SysOverlay.release();
        } catch (Throwable ignored) {
        }
        hidden = false;
        islandHid = false;
        started = false;
        statusView = null;
        navView = null;
        notifyArea = null;
        XposedInit.diag("HOTRELOAD retire SystemUI controller");
    }

}
