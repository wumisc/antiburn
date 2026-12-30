package io.github.wumisc.antiburn;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * v3.6.19：悬浮球「显」模式跨进程信号。
 *
 * <p>悬浮球挂在视频 App 的 DecorView 上，点击后只改本进程的 forceShow；
 * 状态栏 / 导航栏由 SystemUI 里的 Controller 负责，两边相位各自独立。
 * 用户要求：点「显」时系统栏也要一起亮出来，点「隐」时一起恢复隐藏。
 * 这里沿用 LivePause 的共享文件 + 心跳 + 过期机制：视频进程发布，
 * SystemUI 只做后台缓存读取，主线程永不阻塞。</p>
 *
 * <p>重要边界：只有「状态栏」和「导航栏」两个开关**都开着**时，Controller
 * 才采纳这个信号；任一开关关闭就完全忽略，用户自己关掉的那侧按原逻辑走。</p>
 */
public final class BallShow {
    static final String FILE_NAME = "antiburn_ball_show.state";
    static final long TTL_MS = 12000L;
    /** 「隐」重置事件的有效窗口：足够 SystemUI 刷新到一次，又不至于反复重置。 */
    static final long HIDE_RESET_TTL_MS = 2500L;
    static final int MODE_OFF = 0;
    static final int MODE_SHOW = 1;
    static final int MODE_HIDE_RESET = 2;
    private static final long HEARTBEAT_MS = 3000L;
    private static final long REFRESH_MS = 500L;
    private static final int MAX_BYTES = 256;

    /** 与 LivePause 同源的共享写入路径（宿主可写、SystemUI 可读）。 */
    private static final String[] PATHS = {
            "/data/local/tmp/" + FILE_NAME,
            ConfStore.LOG_DIR_FALLBACK + "/" + FILE_NAME,
            ConfStore.LOG_DIR + "/" + FILE_NAME,
    };

    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "antiburn-ballshow-io");
        t.setDaemon(true);
        return t;
    });

    private static volatile boolean published = false;
    private static volatile boolean lastActive = false;
    private static volatile long lastPublishAt = 0L;
    private static volatile long lastResetAt = 0L;
    private static volatile boolean writeBroken = false;

    private static volatile String cachedPkg = "";
    private static volatile int cachedMode = MODE_OFF;
    private static volatile long cachedAt = 0L;
    private static volatile long refreshAt = 0L;

    private BallShow() {
    }

    /** 只对四大短视频 App 生效。 */
    static boolean supports(String pkg) {
        return VideoApps.isTarget(pkg);
    }

    /**
     * 纯函数：编码悬浮球状态。
     * MODE_OFF → 0；MODE_SHOW → +时间戳（12s 心跳有效）；MODE_HIDE_RESET → -时间戳（2.5s 一次性事件）。
     */
    static String encode(String pkg, int mode, long nowMs) {
        long v = mode == MODE_SHOW ? nowMs : mode == MODE_HIDE_RESET ? -nowMs : 0L;
        return (pkg == null ? "" : pkg.trim()) + "\n" + v + "\n";
    }

    /** 纯函数：解析当前前台包对应的球状态（0 无 / 1 显 / 2 刚点隐需重置相位）。 */
    static int parseMode(String text, String topPkg, long nowMs) {
        if (text == null || !supports(topPkg)) {
            return MODE_OFF;
        }
        try {
            String[] lines = text.trim().split("\\n");
            if (lines.length < 2 || !topPkg.equals(lines[0].trim())) {
                return MODE_OFF;
            }
            long v = Long.parseLong(lines[1].trim());
            long ts = Math.abs(v);
            if (ts <= 0L || nowMs < ts) {
                return MODE_OFF;
            }
            if (v > 0L) {
                return nowMs - ts <= TTL_MS ? MODE_SHOW : MODE_OFF;
            }
            return nowMs - ts <= HIDE_RESET_TTL_MS ? MODE_HIDE_RESET : MODE_OFF;
        } catch (Throwable ignored) {
            return MODE_OFF;
        }
    }

    /** 纯函数：显模式信号是否仍有效。 */
    static boolean isActive(String text, String topPkg, long nowMs) {
        return parseMode(text, topPkg, nowMs) == MODE_SHOW;
    }

    /** 视频进程发布：状态变化立即写，显模式期间每 3 秒心跳。 */
    static void publish(String pkg, boolean active) {
        if (!supports(pkg)) {
            return;
        }
        long now = System.currentTimeMillis();
        // 「隐」重置事件窗口内不要把 signal 写成 OFF，否则 SystemUI 可能还没刷到事件。
        if (!active && lastResetAt > 0L && now - lastResetAt < HIDE_RESET_TTL_MS) {
            return;
        }
        if (published && active == lastActive
                && (!active || now - lastPublishAt < HEARTBEAT_MS)) {
            return;
        }
        published = true;
        lastActive = active;
        lastPublishAt = now;
        final String content = encode(pkg, active ? MODE_SHOW : MODE_OFF, now);
        submit(() -> writeDirect(content));
    }

    /** 点「隐」：立即写一次性重置事件，让 SystemUI 当场进入隐藏段并与视频 App 对齐相位。 */
    static void publishHideReset(String pkg) {
        if (!supports(pkg)) {
            return;
        }
        long now = System.currentTimeMillis();
        published = true;
        lastActive = false;
        lastPublishAt = now;
        lastResetAt = now;
        final String content = encode(pkg, MODE_HIDE_RESET, now);
        submit(() -> writeDirect(content));
    }

    static boolean writeDirect(String content) {
        if (writeBroken) {
            return false;
        }
        byte[] data = content.getBytes(StandardCharsets.UTF_8);
        for (String path : PATHS) {
            try (FileOutputStream out = new FileOutputStream(path, false)) {
                out.write(data);
                return true;
            } catch (Throwable ignored) {
            }
        }
        writeBroken = true;
        return false;
    }

    static String readText() {
        for (String path : PATHS) {
            File f = new File(path);
            try {
                if (!f.isFile() || f.length() <= 0 || f.length() > MAX_BYTES) {
                    continue;
                }
                try (FileInputStream in = new FileInputStream(f)) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[MAX_BYTES];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        out.write(buf, 0, n);
                    }
                    return new String(out.toByteArray(), StandardCharsets.UTF_8);
                }
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    /** SystemUI 侧读取：主线程只读内存缓存，后台最多每 500ms 回源一次。 */
    static int readCachedState(String topPkg) {
        if (!supports(topPkg)) {
            return MODE_OFF;
        }
        long now = System.currentTimeMillis();
        if (now - refreshAt >= REFRESH_MS) {
            refreshAt = now;
            final String want = topPkg;
            submit(() -> {
                int v = parseMode(readText(), want, System.currentTimeMillis());
                cachedPkg = want;
                cachedMode = v;
                cachedAt = System.currentTimeMillis();
            });
        }
        if (topPkg == null || !topPkg.equals(cachedPkg)) {
            return MODE_OFF;
        }
        long age = System.currentTimeMillis() - cachedAt;
        if (cachedMode == MODE_HIDE_RESET) {
            return age <= HIDE_RESET_TTL_MS ? MODE_HIDE_RESET : MODE_OFF;
        }
        return cachedMode == MODE_SHOW && age <= TTL_MS ? MODE_SHOW : MODE_OFF;
    }

    /** 兼容旧调用：是否处于显模式。 */
    static boolean readCached(String topPkg) {
        return readCachedState(topPkg) == MODE_SHOW;
    }

    /**
     * v3.6.20：收到点球「隐」的广播时立即丢掉旧 SHOW 缓存，让 SystemUI 当场按隐藏处理，
     * 不等 BallShow 文件下一轮刷新（避免广播先到、文件里还残留 SHOW 造成闪回显示）。
     */
    static void invalidateCacheForHideReset() {
        cachedPkg = "";
        cachedMode = MODE_OFF;
        cachedAt = 0L;
        refreshAt = 0L;
    }

    /** 热重载退役：后台 IO 线程一起收掉。 */
    static void stopForReload() {
        try {
            IO.shutdownNow();
        } catch (Throwable ignored) {
        }
    }

    private static void submit(Runnable task) {
        try {
            IO.execute(() -> {
                try {
                    task.run();
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }
}
