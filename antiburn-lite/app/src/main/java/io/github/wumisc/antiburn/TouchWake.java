package io.github.wumisc.antiburn;

import android.os.SystemClock;
import android.view.MotionEvent;

import io.github.wumisc.antiburn.compat.XC_MethodHook;
import io.github.wumisc.antiburn.compat.XposedHelpers;

/**
 * v3.6.0：交互感知 —— 手指一动就先亮，停手再藏。
 *
 * <p><b>为什么要有这一条</b>：旧版是纯时间周期（藏 30s / 显 10s），它跟人的动作毫无关系。
 * 真机上的典型场景就是用户说的那两句 ——「想看评论区，刚要点就隐藏了」「想分享，
 * 按钮刚没了」。幽灵隐藏虽然点得到，但看不见就等于点不到；周期藏得再省电，
 * 只要和用户节奏错开就是纯粹的干扰。</p>
 *
 * <p><b>怎么做</b>：Hook 目标 App 进程的 {@code ViewRootImpl.dispatchTouchEvent}，
 * 只取 DOWN / MOVE / UP 三种动作，记下最后一次触摸时间。判定规则两条：</p>
 * <ol>
 *   <li>距离最后一次触摸 &lt; 宽限期（默认 5 秒）时，任何隐藏请求一律转为「显」——
 *       手指还在屏幕上、或者刚松手，这时候藏东西一定是打扰；</li>
 *   <li>触摸一发生就先做一次全量还原（{@code DouyinHook.onUserTouch()} → 台账撤销），
 *       已经藏掉的按钮立刻回来，不用等下一轮周期。</li>
 * </ol>
 *
 * <p><b>为什么不是「一直显」</b>：静止观看时那些常驻按钮才是烧屏主因。用户不动手的时候
 * 收回去，既保住防烧屏，又不会在操作时捣乱 —— 这才是「跟用户节奏搭上」。</p>
 *
 * <p><b>边界</b>：只作用于被注入的视频 App 进程，SystemUI 的状态栏/导航栏不走这里
 * （它们没有用户手势语义）；{@code touch_grace=0} 即完全关闭本机制，回到纯周期；
 * 所有回调一律 try/catch，触摸回调抛异常会直接崩宿主，绝不允许冒出去。</p>
 */
final class TouchWake {

    /** 两次全量还原之间的最小间隔：MOVE 每秒几十次，不能跟着刷。 */
    private static final long MIN_SWEEP_GAP_MS = 120L;

    /** 最后一次触摸的 uptimeMillis；0 表示还没摸过。 */
    private static volatile long lastTouchAt = 0L;

    private static volatile long lastSweepAt = 0L;

    private static volatile boolean installed = false;

    private TouchWake() {
    }

    /** 现在是否处在「用户正在操作」的宽限期内。 */
    static boolean holding() {
        // 直接读 Config：它只是几个 volatile 字段，不依赖 xposed；
        // 反过来让 Config 调 TouchWake 就会在宿主进程触发 NoClassDefFoundError（3.0.29 的老坑）。
        int g = Config.touchGrace;
        if (g <= 0) {
            return false;
        }
        long t = lastTouchAt;
        if (t == 0L) {
            return false;
        }
        return SystemClock.uptimeMillis() - t < g * 1000L;
    }

    /** 距最后一次触摸过了多久（毫秒）；没摸过返回 Long.MAX_VALUE。 */
    static long idleMs() {
        long t = lastTouchAt;
        return t == 0L ? Long.MAX_VALUE : SystemClock.uptimeMillis() - t;
    }

    /**
     * 在目标 App 进程里挂一次。重复调用安全（幂等）。
     *
     * @param cl 目标进程的 ClassLoader
     */
    static void install(ClassLoader cl) {
        if (installed) {
            return;
        }
        installed = true;
        try {
            XposedHelpers.findAndHookMethod("android.view.ViewRootImpl", cl,
                    "dispatchTouchEvent", MotionEvent.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Object a = param.args != null && param.args.length > 0
                                        ? param.args[0] : null;
                                if (a instanceof MotionEvent) {
                                    onTouch((MotionEvent) a);
                                }
                            } catch (Throwable ignored) {
                                // 触摸回调里抛异常会直接带走宿主进程，绝不能漏出去
                            }
                        }
                    });
            XposedInit.diagForce("TOUCH hook ok grace=" + Config.touchGrace + "s");
        } catch (Throwable t) {
            installed = false;
            // 挂不上就退化为旧的纯周期行为，功能不丢，只是少了唤醒
            XposedInit.diagForce("TOUCH hook fail " + t.getClass().getSimpleName());
        }
    }

    private static void onTouch(MotionEvent e) {
        if (e == null) {
            return;
        }
        // touch_grace=0 是「关闭交互感知」的显式意图：连全量还原也不能做，
        // 否则关掉开关后仍然一碰屏就闪一下，等于开关没关。
        if (Config.touchGrace <= 0) {
            return;
        }
        int a = e.getActionMasked();
        if (a != MotionEvent.ACTION_DOWN && a != MotionEvent.ACTION_MOVE
                && a != MotionEvent.ACTION_UP) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        lastTouchAt = now;
        if (now - lastSweepAt >= MIN_SWEEP_GAP_MS) {
            lastSweepAt = now;
            DouyinHook.onUserTouch();
        }
    }
}
