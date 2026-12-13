package io.github.wumisc.antiburn;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

/**
 * v3.6.3：护眼暖色层（宿主进程自绘，不依赖 LSPosed 作用域）。
 *
 * <p>3.6.2 把暖色画在 SystemUI 进程里（{@link SysOverlay}），前提是用户把
 * SystemUI 勾进了 LSPosed 作用域、且 HyperOS 允许 SystemUI 加一层 2038 窗口。
 * 真机上这两条任一不成立，用户看到的就是「开了护眼但屏幕一点没变暖」——
 * 这正是 3.6.2 交付后被反馈「感觉不到偏色」的原因。</p>
 *
 * <p>所以这一版把暖色搬到本应用自己身上：申请「显示在其他应用上层」后，
 * 由前台服务 {@link GuardService} 常驻一张全屏、不吃触摸的 2038 窗口。
 * 它不看引擎、不看作用域、不看目标 App，所有界面（包括系统设置、浏览器、
 * 微信读书）都在同一层暖色底下，效果与权限一致、可解释。</p>
 *
 * <p>功耗：一帧静态色块，只在配置变化时 {@code invalidate} 一次；灭屏时窗口
 * 本来就不显示，不做任何轮询。</p>
 */
public final class EyeWarmOverlay {

    private static final String TAG = "antiburn-eye";

    /** 窗口是否已挂上（同一个进程内，无障碍服务也读它来避免叠两层）。 */
    private static volatile boolean attached = false;
    /** 最近一次失败原因，给设置页显示，不让用户对着「开了没反应」猜。 */
    private static volatile String reason = "init";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static View view;
    private static WindowManager wm;

    private EyeWarmOverlay() {
    }

    public static boolean isActive() {
        return attached;
    }

    public static String reason() {
        return reason;
    }

    /**
     * 按当前配置同步窗口：该画就挂/改色，不该画就撤。
     *
     * <p>幂等、可从任意线程调用；真正的窗口操作扔回主线程。</p>
     */
    public static void sync(Context ctx) {
        if (ctx == null) {
            return;
        }
        final Context app = ctx.getApplicationContext() == null
                ? ctx : ctx.getApplicationContext();
        int argb = color(app);
        if (argb == 0) {
            detach(app);
            reason = "off";
            return;
        }
        if (!canDraw(app)) {
            detach(app);
            reason = "no_permission";
            return;
        }
        View cur = view;
        if (attached && cur instanceof WarmView) {
            ((WarmView) cur).setColor(argb);
            reason = "ok";
            return;
        }
        attach(app, argb);
    }

    /** 用户刚授完权：把窗口补上。失败不影响任何功能。 */
    public static void requestSync(Context ctx) {
        sync(ctx);
    }

    public static void release() {
        detach(null);
        reason = "released";
    }

    /** 是否拿到了「显示在其他应用上层」。读不到按没有处理，绝不假装能画。 */
    public static boolean canDraw(Context ctx) {
        try {
            return Settings.canDrawOverlays(ctx);
        } catch (Throwable t) {
            return false;
        }
    }

    // ---- 颜色 ----

    /**
     * 与 {@link Config#eyeWarmArgb} 同一套算法，但值从 conf 镜像现读。
     *
     * <p>必须现读：宿主进程的 Config 字段没有走过 load，直接读会拿到默认值，
     * 用户调了强度/色调之后窗口却不变色，看起来又像「没做」。</p>
     */
    static int color(Context ctx) {
        return color(ctx, true);
    }

    /** 设置页样张用：不按作用范围过滤，否则「仅视频 App」模式下样张会是全白。 */
    static int previewColor(Context ctx) {
        return color(ctx, false);
    }

    private static int color(Context ctx, boolean gateScope) {
        boolean on = true;
        int strength = 30;
        int tone = 0;
        boolean dayOff = false;
        int scope = 0;
        try {
            String text = ConfStore.readMirror();
            if (text != null) {
                for (String line : text.split("\n")) {
                    int eq = line.indexOf('=');
                    if (eq <= 0) {
                        continue;
                    }
                    String k = line.substring(0, eq).trim();
                    String v = line.substring(eq + 1).trim();
                    switch (k) {
                        case "eye_warm": on = "1".equals(v); break;
                        case "eye_warm_strength": strength = parseInt(v, strength); break;
                        case "eye_warm_tone": tone = parseInt(v, tone); break;
                        case "eye_warm_day_off": dayOff = "1".equals(v); break;
                        case "eye_warm_scope": scope = parseInt(v, scope); break;
                        default: break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        // v3.6.4：默认「仅视频 App」，暖色由宿主进程里的 WarmLayer 画，
        // 这里（全局悬浮窗）只在用户显式选「全部界面」时才开。
        if (!on || strength <= 0) {
            return 0;
        }
        if (gateScope && scope != 1) {
            return 0;
        }
        if (dayOff && ctx != null) {
            try {
                android.content.res.Configuration c = ctx.getResources().getConfiguration();
                boolean night = (c.uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                        == android.content.res.Configuration.UI_MODE_NIGHT_YES;
                if (!night) {
                    return 0;
                }
            } catch (Throwable ignored) {
            }
        }
        int base;
        switch (tone) {
            case 1: base = 0xFFFF9A3C; break;   // 琥珀
            case 2: base = 0xFF7FD17F; break;   // 偏绿
            default: base = 0xFFFFB45C; break;  // 暖黄
        }
        int a = Math.min(255, Math.max(0, strength) * 2);
        return (a << 24) | (base & 0x00FFFFFF);
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    // ---- 窗口 ----

    private static void attach(Context ctx, int argb) {
        runOnMain(() -> {
            try {
                if (wm == null) {
                    wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
                }
                if (wm == null) {
                    throw new IllegalStateException("no WindowManager");
                }
                WarmView v = new WarmView(ctx);
                v.setColor(argb);
                wm.addView(v, params());
                view = v;
                attached = true;
                reason = "ok";
                XposedInit.diag("EYE warm attached argb=" + Integer.toHexString(argb));
            } catch (Throwable t) {
                attached = false;
                view = null;
                reason = "attach_failed:" + t.getClass().getSimpleName();
                XposedInit.diag("EYE warm attach FAILED " + t.getClass().getSimpleName()
                        + ": " + t.getMessage());
            }
        });
    }

    private static void detach(Context ctx) {
        runOnMain(() -> {
            try {
                if (wm != null && view != null && attached) {
                    wm.removeViewImmediate(view);
                }
            } catch (Throwable ignored) {
            }
            attached = false;
            view = null;
        });
    }

    /** 主线程执行；已经在主线程就直接跑，避免多排一次消息。 */
    private static void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
            return;
        }
        MAIN.post(r);
    }

    private static WindowManager.LayoutParams params() {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                // 不吃触摸、不抢焦点、铺到刘海与手势区后面
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.setTitle("antiburn-eye-warm");
        try {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams
                    .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        } catch (Throwable ignored) {
        }
        try {
            lp.setFitInsetsTypes(0);
        } catch (Throwable ignored) {
        }
        return lp;
    }

    /** 只铺一层纯色，不做任何交互。 */
    private static final class WarmView extends View {
        private final Paint paint = new Paint();
        private int argb;

        WarmView(Context c) {
            super(c);
            paint.setStyle(Paint.Style.FILL);
            paint.setAntiAlias(false);
            setWillNotDraw(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            setFocusable(false);
            setClickable(false);
        }

        void setColor(int next) {
            if (argb == next) {
                return;
            }
            argb = next;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (argb == 0) {
                return;
            }
            paint.setColor(argb);
            canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
        }
    }
}
