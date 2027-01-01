package io.github.wumisc.antiburn;

import android.app.Application;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

import dalvik.system.DexClassLoader;
import io.github.wumisc.antiburn.compat.XposedBridge;
import io.github.libxposed.api.XposedModule;

/**
 * 模块自换代码（v3.2.28）。
 *
 * <p><b>为什么需要它</b>：框架热重载只在管理器支持 `autoHotReload` 时才发生，而用户要求
 * 「只有第一次安装才允许重启系统界面」。管理器一旦不给我们热重载，唯一还能让新版代码
 * 进到已在运行的 SystemUI 里的办法，就是模块自己发起：把新 APK 当 dex 载进来，
 * 退役旧一代、装上新一代。这不依赖管理器实现，也不重启 SystemUI 进程。</p>
 *
 * <p><b>代际结构</b>：父加载器用 {@code XposedModule.class.getClassLoader()}（框架加载器），
 * 而不是本代自己的加载器 —— 否则每换一次代码就在 loader 链上套一层，旧代永远回收不掉。
 * 新一代的类从新 APK 加载，框架类、android 类仍由父链提供。</p>
 *
 * <p><b>失败策略</b>：先验证新 APK 能载入 {@link SelfEntry}，验证不过就原地不动、继续用旧代；
 * 验证通过才退役旧代并安装新一代。安装失败不更新基线时间，20 秒后自动重试。</p>
 */
final class SelfReload {

    /** 模块自己的包名，用于 sourceDir 兜底取 APK。 */
    private static final String MODULE_PKG = "io.github.wumisc.antiburn";
    private static final String ENTRY = "io.github.wumisc.antiburn.SelfEntry";
    /** {@link SelfDexLoader#loadClass} 被真正调到的次数：0 就说明又被 native 绕过了。 */
    private static final java.util.concurrent.atomic.AtomicInteger LOADER_CALLS =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final long CHECK_MS = 20_000L;
    /**
     * v3.4.21：失败退避。原先固定 20 秒重试，一旦设备上载不动新代码（Android 14+ 拒绝可写 dex、
     * 或 provider 拷 APK 失败）就会每 20 秒写一行，把云端 12 万字符预算全刷成同一句，
     * 真正有用的诊断行全被挤掉。改成 20s → 40s → 80s … 封顶 15 分钟，连续 6 次放弃到下一次装包。
     */
    private static final int MAX_FAILS = 6;
    private static final long MAX_BACKOFF_MS = 15L * 60_000L;

    private static volatile XposedModule module;
    private static volatile long genApkTime = 0L;
    private static volatile String genApkPath = "";
    private static volatile long lastCheckAt = 0L;
    private static volatile boolean busy = false;
    /** 连续失败次数；成功后清零。 */
    private static volatile int failStreak = 0;
    /** 下一次允许尝试的时刻（elapsedRealtime）；0 = 随时可试。 */
    private static volatile long nextTryAt = 0L;
    /** 已放弃的 APK 版本（lastUpdateTime）；同一版本不再重试。 */
    private static volatile long abandonedApkTime = 0L;

    /**
     * 纯判定：要不要自己换代码。抽成静态纯函数是为了能在 JVM 沙盒里钉住所有分支，
     * 不依赖 PackageManager / Binder。
     *
     * @param frameworkReloadAt 框架热重载被记账到的时间（0 = 没发生）；它已经处理过这一版就不重复装
     */
    static boolean needsReload(long genApkTime, String genApkPath,
                               long apkTime, String apkPath, long frameworkReloadAt) {
        if (apkTime <= 0L || apkPath == null || apkPath.isEmpty()) {
            return false;
        }
        if (frameworkReloadAt >= apkTime) {
            return false;
        }
        return apkTime > genApkTime || !apkPath.equals(genApkPath);
    }

    /** 框架这一代要不要放弃装钩（本进程已由 SelfReload 装过同一版）。 */
    static boolean frameworkShouldSkip(Context ctx) {
        try {
            android.content.pm.PackageInfo pi =
                    ctx.getPackageManager().getPackageInfo(MODULE_PKG, 0);
            long apkTime = pi.lastUpdateTime;
            long[] g = genTimes(ctx);
            return apkTime > 0L && g != null && g[1] >= apkTime;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 一次读回 {框架热重载时间, 自换代码时间, 首次跑过时间}；读不到返回 null。 */
    private static long[] genTimes(Context ctx) {
        try {
            android.os.Bundle req = new android.os.Bundle();
            req.putString(ConfigProvider.KEY_TOKEN, ConfigProvider.TOKEN);
            // v3.7.5：必须走模块包身份的 resolver。宿主自己的 resolver 在 ColorOS / 红果
            // 多进程上解析不到我们的 authority，会抛 Unknown authority，导致代际时间永远
            // 读不到、框架热重载协调失效（真机日志 id 248 里反复出现）。
            android.content.ContentResolver cr = ConfigProvider.resolverFor(ctx);
            if (cr == null) {
                return null;
            }
            android.os.Bundle b = cr.call(
                    android.net.Uri.parse("content://" + ConfigProvider.AUTHORITY),
                    ConfigProvider.METHOD_GET_GEN, null, req);
            if (b == null) {
                return null;
            }
            return new long[]{
                    b.getLong(ConfigProvider.KEY_RELOAD_AT, 0L),
                    b.getLong(ConfigProvider.KEY_SELF_AT, 0L),
                    b.getLong(ConfigProvider.KEY_SEEN_AT, 0L)
            };
        } catch (Throwable t) {
            return null;
        }
    }

    private SelfReload() {
    }

    /** 每个进程在当前代装上钩子后调用一次：记下「这一代来自哪个 APK、哪次更新」。 */
    static void arm(XposedModule m) {
        module = m;
        try {
            Context ctx = AppContextHolder.currentApplication();
            if (ctx == null) {
                return;
            }
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(MODULE_PKG, 0);
            genApkTime = pi.lastUpdateTime;
            genApkPath = pi.applicationInfo == null ? "" : pi.applicationInfo.sourceDir;
            XposedInit.diagForce("SELFLOAD arm apk_t=" + genApkTime + " path=" + genApkPath);
            note(ctx, ConfigProvider.METHOD_PUT_SEEN);
        } catch (Throwable t) {
            XposedInit.diag("SELFLOAD arm-fail " + t.getClass().getSimpleName());
        }
    }

    /** 向 App 进程记账（模块已在系统界面跑过 / 刚刚换过代码）；失败不影响功能。 */
    /** 自换代码成功后记账：存「换到的那一版 lastUpdateTime」，与框架热重载互斥。 */
    static void noteSelf(Context ctx, long apkTime) {
        try {
            android.os.Bundle req = new android.os.Bundle();
            req.putString(ConfigProvider.KEY_TOKEN, ConfigProvider.TOKEN);
            req.putLong(ConfigProvider.KEY_CONF, apkTime);
            android.content.ContentResolver cr = ConfigProvider.resolverFor(ctx);
            if (cr == null) {
                return;
            }
            cr.call(
                    android.net.Uri.parse("content://" + ConfigProvider.AUTHORITY),
                    ConfigProvider.METHOD_PUT_SELF, null, req);
        } catch (Throwable ignored) {
        }
    }

    static void note(Context ctx, String method) {
        try {
            android.os.Bundle req = new android.os.Bundle();
            req.putString(ConfigProvider.KEY_TOKEN, ConfigProvider.TOKEN);
            android.content.ContentResolver cr = ConfigProvider.resolverFor(ctx);
            if (cr == null) {
                return;
            }
            cr.call(
                    android.net.Uri.parse("content://" + ConfigProvider.AUTHORITY), method, null, req);
        } catch (Throwable ignored) {
        }
    }

    /** Controller 每轮 tick 调一次，内部 20 秒节流；只在 SystemUI 里跑。 */
    static void check() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastCheckAt < CHECK_MS) {
            return;
        }
        lastCheckAt = now;
        if (busy || module == null) {
            return;
        }
        // v3.4.21：退避窗口内直接跳过，不重复读包信息、不重复写失败行
        if (now < nextTryAt) {
            return;
        }
        Context ctx = AppContextHolder.currentApplication();
        if (ctx == null) {
            return;
        }
        PackageInfo pi;
        try {
            pi = ctx.getPackageManager().getPackageInfo(MODULE_PKG, 0);
        } catch (Throwable t) {
            return; // 管理器 / 权限挡住查询：不猜，保持现状
        }
        if (pi == null || pi.applicationInfo == null) {
            return;
        }
        long apkTime = pi.lastUpdateTime;
        String apk = pi.applicationInfo.sourceDir;
        // v3.7.5：arm() 若早于 Application 可用来调用会拿不到 Context 而静默返回，
        // genApkTime 永远停在 0 —— 之后每轮 check 都把「当前已安装的同一版 APK」
        // 当成新版本来自换，6 次失败后放弃，SystemUI 每次重启又来一遍。真机日志
        // id 248 里几十条 SELFLOAD giveup 全是这么来的（每轮还白拷 4MB APK）。
        // 首次拿到 Context 时按「当前安装包」补齐代际基线，不做无意义的自换。
        if (genApkTime <= 0L) {
            genApkTime = apkTime;
            genApkPath = apk;
            XposedInit.diagForce("SELFLOAD baseline apk_t=" + apkTime
                    + "（启动时未取得 Context，按当前安装包登记，不触发自换）");
            return;
        }
        if (abandonedApkTime > 0L && apkTime == abandonedApkTime) {
            return; // 这一版已判定装不上，等下一次装包（lastUpdateTime 变化）再试
        }
        long frameReload = 0L;
        long[] gens = genTimes(ctx);
        if (gens != null) {
            frameReload = gens[0];
        }
        if (!needsReload(genApkTime, genApkPath, apkTime, apk, frameReload)) {
            if (frameReload >= apkTime && apkTime > genApkTime) {
                // 框架已经热重载过这一版：把基线跟上，避免我们 20 秒后再装一遍
                genApkTime = apkTime;
                genApkPath = apk;
                XposedInit.diag("SELFLOAD skip=framework-reloaded");
            }
            return;
        }
        busy = true;
        try {
            reload(ctx, apk, apkTime);
            failStreak = 0;
            nextTryAt = 0L;
            abandonedApkTime = 0L;
        } catch (Throwable t) {
            boolean deterministic = t instanceof ClassNotFoundException
                    || t.getCause() instanceof ClassNotFoundException;
            failStreak = deterministic ? MAX_FAILS : (failStreak + 1);
            nextTryAt = now + backoffMs(failStreak);
            // 只把第一次失败与放弃那次强制记进公开日志；中间的重试降为普通行，
            // 避免一条刷屏把 12 万字符的诊断预算吃光。
            String msg = "SELFLOAD fail " + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : " " + t.getMessage())
                    + " streak=" + failStreak;
            if (failStreak >= MAX_FAILS) {
                abandonedApkTime = apkTime;
                XposedInit.diagForce(msg + " give-up apk_t=" + apkTime
                        + (deterministic
                        ? "（APK dex 无法载入：确定性失败，不再重试/拷贝）"
                        : "（这一版不再自换代码，等下次装包）"));
            } else if (failStreak == 1) {
                XposedInit.diagForce(msg + " retry=" + (backoffMs(failStreak) / 1000) + "s");
            } else {
                XposedInit.diag(msg);
            }
        } finally {
            busy = false;
        }
    }

    /** 指数退避：20s → 40s → 80s → … 封顶 15 分钟。 */
    private static long backoffMs(int streak) {
        if (streak <= 1) {
            return CHECK_MS;
        }
        long ms = CHECK_MS;
        for (int i = 1; i < streak && ms < MAX_BACKOFF_MS; i++) {
            ms *= 2;
        }
        return Math.min(ms, MAX_BACKOFF_MS);
    }

    /**
     * 换代码：先验证新 APK 可载入，再退役旧代、安装新代。
     * 没有调用 {@link HotReloadGuard} 之前不会产生任何副作用，验证失败直接放弃。
     */
    private static void reload(Context ctx, String apk, long apkTime) throws Exception {
        // v3.2.32：不能用框架加载器直接当父加载器。Vector 的框架加载器会把
        // de.robv.android.xposed / libxposed API 等“框架类”暴露成自己的混淆实现；
        // 直接做父加载器时，新代解析 XposedModule 会失败（SELFLOAD install-fail）。
        // 这里做一层隔离：只把 libxposed API 放给框架，模块自己的类一律抛
        // ClassNotFoundException，让 DexClassLoader 从新 APK 里取新代码。
        ClassLoader api = XposedModule.class.getClassLoader();
        if (api == null) {
            api = SelfReload.class.getClassLoader();
        }
        String loadPath = apk;
        DexClassLoader child = new SelfDexLoader(loadPath, dexDir(ctx), null, new ApiOnlyParent(api));
        // 预检：只加载类，不执行静态初始化之外的任何动作
        Class<?> entry;
        try {
            entry = resolveEntry(child);
        } catch (ClassNotFoundException cnf) {
            // v3.5.3：旧版这条路径失败时一句日志都没有 —— 真机 id 107 / 108 里只有
            // `SELFLOAD fail ClassNotFoundException … SelfEntry`，无法区分「APK 路径读不到」
            // 与「拷到缓存也载不进」。两次尝试各自留痕。
            XposedInit.diagForce("SELFLOAD precheck-miss path=" + new File(loadPath).getName()
                    + " " + cnf);
            // v3.2.37：SystemUI 等 hook 进程受 SELinux 限制读不到模块 /data/app APK，
            // DexClassLoader 载不到任何类。改经 provider 只读 FD 把 APK 拷到本进程缓存再载。
            String staged = stageApk(ctx);
            if (staged == null) {
                XposedInit.diagForce("SELFLOAD giveup stage=null path=" + new File(loadPath).getName());
                throw cnf;
            }
            loadPath = staged;
            child = new SelfDexLoader(loadPath, dexDir(ctx), null, new ApiOnlyParent(api));
            try {
                entry = resolveEntry(child);
            } catch (ClassNotFoundException cnf2) {
                XposedInit.diagForce("SELFLOAD giveup staged=" + new File(loadPath).getName()
                        + " len=" + new File(loadPath).length() + " " + cnf2
                        + " r=" + new File(loadPath).canRead()
                        + " w=" + new File(loadPath).canWrite()
                        + " ldc=" + LOADER_CALLS.get()
                        + " tra=" + briefStack(cnf2));
                throw cnf2;
            }
            XposedInit.diagForce("SELFLOAD precheck-ok staged len=" + new File(loadPath).length());
        }

        // 先把「旧代是谁」记下来：新一代 install 失败时要原样回滚，不能把我们自己的
        // 基线推进到新版 —— 否则下一轮 20s check 会认为「已经换过了」，永不重试。
        Application app = (Application) AppContextHolder.currentApplication();
        if (app == null) {
            throw new IllegalStateException("no Application");
        }
        String proc = currentProcessName(app);
        long oldGenTime = genApkTime;
        String oldGenPath = genApkPath;

        int removed = XposedBridge.unhookAll();
        HotReloadGuard.shutdown();
        XposedInit.diagForce("SELFLOAD reload apk_t=" + apkTime
                + " unhooked=" + removed + " path=" + new File(loadPath).getName());

        try {
            Object ok = entry.getMethod("install", XposedModule.class, Application.class, String.class)
                    .invoke(null, module, app, proc);
            if (!Boolean.TRUE.equals(ok)) {
                throw new IllegalStateException("install returned false");
            }
            genApkTime = apkTime;
            genApkPath = apk;
            noteSelf(ctx, apkTime);
            XposedInit.diagForce("SELFLOAD done apk_t=" + apkTime);
        } catch (Throwable t) {
            // v3.2.30：旧版在 install 失败后只把 busy 清掉，但本代 Controller 已经被
            // HotReloadGuard 退役，周期不再跑 —— 所谓「20 秒后重试」永远不会发生，
            // 模块会一直躺到 SystemUI 重启。这里立刻用旧代自己的 SelfEntry 重新装回，
            // 并把基线退回旧版；下一轮 check 仍会重试新版。
            boolean rolled = false;
            try {
                rolled = SelfEntry.install(module, app, proc);
            } catch (Throwable ignored) {
            }
            genApkTime = oldGenTime;
            genApkPath = oldGenPath;
            XposedInit.diagForce("SELFLOAD install-fail rollback=" + rolled + " : " + t);
            if (t instanceof Exception) {
                throw (Exception) t;
            }
            throw new RuntimeException(t);
        }
    }

    /**
     * 载入新代的入口类。
     *
     * <p><b>v3.5.10 修复（真机全量失败 0 成功）</b>：旧版这里用
     * {@code Class.forName(ENTRY, true, child)}。ART 对 {@code BaseDexClassLoader}
     * 有一条 native 快路径（ClassLinker 直接查 DexPathList），<b>不经过 Java 层的
     * {@code loadClass} 虚方法</b> —— 所以 {@link SelfDexLoader} 对模块前缀的定向加载
     * 从来没被调用过，日志里 {@code SELFLOAD done} 出现 0 次、栈上也没有任何
     * DexPathList 帧（只有 {@code Class#classForName|Class#forName}），就是这条的证据。</p>
     *
     * <p>现在改成显式 {@code child.loadClass(ENTRY)}：这是纯 Java 虚调用，一定走
     * {@link SelfDexLoader} 的重写；拿到 Class 后再用 {@code Class.forName} 触发静态初始化
     * （此时类已在 findLoadedClass 缓存里，native 直接命中返回，不会再绕开）。</p>
     */
    private static Class<?> resolveEntry(ClassLoader cl) throws ClassNotFoundException {
        Class<?> c = cl.loadClass(ENTRY);
        if (c == null) {
            throw new ClassNotFoundException(ENTRY);
        }
        return Class.forName(ENTRY, true, cl);
    }

    private static String dexDir(Context ctx) {
        File d = new File(ctx.getCacheDir(), "selfreload");
        if (!d.exists()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d.getAbsolutePath();
    }

    /**
     * v3.2.37：经 provider 只读 FD 把模块 APK 拷到本进程缓存，返回本地路径。
     * FD 由模块 App 进程打开自己的 base.apk 后经 Binder 传来，不受 /data/app SELinux 限制。
     * 任何一步失败返回 null，调用方退回原异常。
     */
    /**
     * 把模块 APK 拷到本进程缓存。
     *
     * <p>v3.5.10：provider 通道加 sourceDir 兜底。真机日志里 9 条
     * {@code SELFLOAD stage-fail IllegalArgumentException Unknown authority
     * io.github.wumisc.antiburn.config}（OPPO / OnePlus 多条）说明 provider 在某些
     * 机型上根本解析不到 —— 此时 ConfigProvider 起没起来、包可见性给没给都不可控。
     * SystemUI 是 system uid，读 {@code ApplicationInfo.sourceDir} 这条路不依赖 provider，
     * 也不依赖 App 是否被杀，成功率高得多。</p>
     */
    private static String stageApk(Context ctx) {
        String viaProvider = stageFromProvider(ctx);
        if (viaProvider != null) {
            return viaProvider;
        }
        return stageFromSourceDir(ctx);
    }

    /** 经 ConfigProvider 拿只读 FD 再拷（常规路径，不受 SELinux 限制）。 */
    private static String stageFromProvider(Context ctx) {
        ParcelFileDescriptor fd = null;
        try {
            android.os.Bundle req = new android.os.Bundle();
            req.putString(ConfigProvider.KEY_TOKEN, ConfigProvider.TOKEN);
            android.content.ContentResolver cr = ConfigProvider.resolverFor(ctx);
            if (cr == null) {
                XposedInit.diagForce("SELFLOAD stage-no-resolver");
                return null;
            }
            android.os.Bundle b = cr.call(
                    android.net.Uri.parse("content://" + ConfigProvider.AUTHORITY),
                    ConfigProvider.METHOD_GET_APK, null, req);
            if (b == null) {
                XposedInit.diagForce("SELFLOAD stage-null bundle（provider 没返回，模块进程可能没起来）");
                return null;
            }
            fd = b.getParcelable(ConfigProvider.KEY_APK_FD);
            if (fd == null) {
                XposedInit.diagForce("SELFLOAD stage-null fd（provider 没给 APK 句柄）");
                return null;
            }
            InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd);
            fd = null; // 交给 AutoCloseInputStream 关闭
            return writeStaged(ctx, in);
        } catch (Throwable t) {
            XposedInit.diagForce("SELFLOAD stage-fail " + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : " " + t.getMessage()));
            return null;
        } finally {
            if (fd != null) {
                try {
                    fd.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 直接读模块安装目录里的 APK 再拷一份。
     *
     * <p>只有 {@link #stageFromProvider} 失败才会走到这里。SystemUI 的 system uid 能读
     * {@code /data/app/...}，普通 App 进程读不到 —— 读不到就照旧返回 null，不硬撑。</p>
     */
    private static String stageFromSourceDir(Context ctx) {
        try {
            android.content.pm.ApplicationInfo ai = ctx.getPackageManager()
                    .getApplicationInfo(MODULE_PKG, 0);
            if (ai == null || ai.sourceDir == null) {
                XposedInit.diagForce("SELFLOAD stage-src empty（拿不到 sourceDir）");
                return null;
            }
            File src = new File(ai.sourceDir);
            if (!src.canRead()) {
                XposedInit.diagForce("SELFLOAD stage-src unreadable " + src.getName());
                return null;
            }
            try (InputStream in = new java.io.FileInputStream(src)) {
                String p = writeStaged(ctx, in);
                XposedInit.diagForce("SELFLOAD stage-src ok len=" + new File(p).length()
                        + " from=" + src.getName());
                return p;
            }
        } catch (Throwable t) {
            XposedInit.diagForce("SELFLOAD stage-src fail " + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : " " + t.getMessage()));
            return null;
        }
    }

    /** 写缓存副本：先恢复可写再覆盖，写完立刻转只读（Android 14+ 拒绝可写 dex）。 */
    private static String writeStaged(Context ctx, InputStream in) throws Exception {
        File out = new File(dexDir(ctx), "staged.apk");
        // 上一轮留下的只读文件要先恢复可写，否则 FileOutputStream 直接 EACCES。
        if (out.exists()) {
            //noinspection ResultOfMethodCallIgnored
            out.setWritable(true, true);
            //noinspection ResultOfMethodCallIgnored
            out.delete();
        }
        try (InputStream src = in; FileOutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = src.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
        }
        // v3.4.21：Android 14+ 拒绝加载「可写」dex —— 真机日志里就是
        // SecurityException Writable dex file '…/selfreload/staged.apk' is not allowed，
        // 之前每 20 秒失败一次。写完立刻转只读，才过得了这一关。
        //noinspection ResultOfMethodCallIgnored
        out.setReadable(true, true);
        //noinspection ResultOfMethodCallIgnored
        out.setWritable(false, false);
        //noinspection ResultOfMethodCallIgnored
        out.setExecutable(false, false);
        return out.getAbsolutePath();
    }

    private static String currentProcessName(Application app) {
        try {
            String p = app.getProcessName();
            if (p != null && !p.isEmpty()) {
                return p;
            }
        } catch (Throwable ignored) {
        }
        return app.getPackageName();
    }

    /**
     * v3.5.6：**模块类必须由本加载器先查，不能先问父加载器。**
     *
     * <p>v3.2.32 引入 {@link ApiOnlyParent} 的意图是「模块类一律抛 CNFE，让
     * DexClassLoader 从新 APK 取新代码」。但 {@code ClassLoader.loadClass} 是双亲委派：
     * **先问父、再问自己**。父一上来就抛 CNFE，子根本没有机会去自己的 dex 里找 ——
     * 于是 {@code Class.forName(ENTRY, true, child)} 在所有机型、所有 Android 版本上
     * 都稳定失败（真机 id 119/121/124/126/130 全是同一句）。异常消息只有裸类名，
     * 没有 DexPathList 的 "Didn't find class ... on path" 前缀，正好证明它来自
     * ApiOnlyParent 而不是 dex 查找失败。</p>
     *
     * <p>修法：对模块自己的包名做定向「先子后父」，其余完全走标准委派。
     * 这样既保住「新代码从新 APK 加载」的初衷，也不会把类请求挡在门外。</p>
     */
    private static final class SelfDexLoader extends DexClassLoader {
        SelfDexLoader(String dexPath, String optimizedDirectory, String libraryPath, ClassLoader parent) {
            super(dexPath, optimizedDirectory, libraryPath, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            LOADER_CALLS.incrementAndGet();
            if (!name.startsWith("io.github.wumisc.antiburn.")) {
                return super.loadClass(name, resolve);
            }
            Class<?> c = findLoadedClass(name);
            if (c == null) {
                c = findClass(name);
            }
            if (resolve) {
                resolveClass(c);
            }
            return c;
        }
    }

    /** 只取异常的前三层调用点：足够分辨「父加载器拒绝」与「dex 里没有」。 */
    private static String briefStack(Throwable t) {
        try {
            StackTraceElement[] st = t.getStackTrace();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < st.length && i < 3; i++) {
                sb.append('|').append(st[i].getClassName()).append('#').append(st[i].getMethodName());
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 只向框架借 libxposed API；模块类全部留给 DexClassLoader 自己加载。 */
    private static final class ApiOnlyParent extends ClassLoader {
        private final ClassLoader api;

        ApiOnlyParent(ClassLoader api) {
            super(null);
            this.api = api;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("io.github.wumisc.antiburn.")) {
                throw new ClassNotFoundException(name);
            }
            if (name.startsWith("io.github.libxposed.api.")) {
                return api.loadClass(name);
            }
            return super.loadClass(name, resolve);
        }
    }
}
