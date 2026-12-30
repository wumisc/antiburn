package io.github.wumisc.antiburn;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

/**
 * v3.6.20：视频 App → SystemUI 的触摸唤醒信号。
 *
 * <p>为什么需要跨进程：{@link TouchWake} 在 SystemUI 里只能收到状态栏 / 导航栏
 * 自己窗口上的触摸；用户在视频画面里滑动时，触摸事件走的是视频 App 的
 * ViewRootImpl，SystemUI 的 TouchWake 一条都收不到（3.6.5 的「状态栏也触摸
 * 唤醒」因此只在直接摸系统栏时生效）。这里由视频 App 进程发一条显式广播，
 * SystemUI 收到后把状态栏 / 导航栏相位同样钉到显示段起点。</p>
 *
 * <p>只在用户打开「触摸唤醒」且打开「联动状态栏与导航栏」时发送；广播目标
 * 固定为 com.android.systemui，避免被别的应用收到。350ms 节流避免滑动时
 * 每一帧都发广播，同时足以在宽限期内持续续期。</p>
 */
final class TouchSignal {
    static final String ACTION = "io.github.wumisc.antiburn.action.TOUCH_WAKE";
    static final String EXTRA_PKG = "pkg";
    static final String EXTRA_TS = "ts";
    static final String EXTRA_KIND = "kind";
    static final int KIND_WAKE = 1;
    static final int KIND_HIDE_RESET = 2;
    private static final String SYSTEMUI_PKG = "com.android.systemui";
    private static final long MIN_GAP_MS = 350L;

    private static volatile long lastSentAt = 0L;

    private TouchSignal() {
    }

    static void publish(Context ctx, String pkg) {
        try {
            if (!VideoApps.isTarget(pkg)) {
                return;
            }
            if (Config.touchGrace <= 0 || !Config.touchBars) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            if (now - lastSentAt < MIN_GAP_MS) {
                return;
            }
            Context c = ctx != null ? ctx : AppContextHolder.currentApplication();
            if (c == null) {
                return;
            }
            lastSentAt = now;
            send(c, pkg, KIND_WAKE, now);
        } catch (Throwable ignored) {
            // 发不出去只丢这一次系统栏联动，绝不会影响 App 内的触摸唤醒
        }
    }

    /**
     * 点悬浮球切到「隐」：通知 SystemUI 立刻清掉触摸宽限并当场进入隐藏段。
     * 不受触摸开关约束（悬浮球显隐是独立功能）；时间戳用于压掉同一批触摸里
     * 可能晚到的 KIND_WAKE 广播，避免刚点隐又被唤醒。
     */
    static void publishHideReset(Context ctx, String pkg) {
        try {
            if (!VideoApps.isTarget(pkg)) {
                return;
            }
            Context c = ctx != null ? ctx : AppContextHolder.currentApplication();
            if (c == null) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            send(c, pkg, KIND_HIDE_RESET, now);
        } catch (Throwable ignored) {
        }
    }

    private static void send(Context c, String pkg, int kind, long ts) {
        Intent i = new Intent(ACTION);
        i.setPackage(SYSTEMUI_PKG);
        i.putExtra(EXTRA_PKG, pkg);
        i.putExtra(EXTRA_KIND, kind);
        i.putExtra(EXTRA_TS, ts);
        c.sendBroadcast(i);
    }

    static void stopForReload() {
        lastSentAt = 0L;
    }
}
