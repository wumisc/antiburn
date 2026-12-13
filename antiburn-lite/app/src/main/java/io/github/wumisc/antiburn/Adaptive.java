package io.github.wumisc.antiburn;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;

import java.util.Calendar;

/**
 * v3.6.0 自适应调整 —— 只推荐，从不擅自改。
 *
 * <p><b>为什么不做「自动帮你打开」</b>：用户对模块的容忍度是有限资源。一次没打招呼的
 * 自动变更，代价是用户以后每次都要怀疑「现在生效的是我设的，还是它自己改的」。
 * 所以第一版只做三件事：记住首次使用、按场景给一条建议、允许用户 24 小时内不再被打扰。
 * 真正自动执行的那一档（高置信项、单次 ≤1 项、带渐变）留到下一版，等这里的样本够了再说。</p>
 *
 * <p><b>信号只用三样</b>：系统深浅色、本地时间、用户手动开关的历史。不采集任何
 * 前台应用名、不读通知、不碰定位 —— 自适应不需要知道你在看什么，只需要知道现在是白天还是夜里。</p>
 *
 * <p><b>存储</b>：独立 SharedPreferences（{@code antiburn_adaptive}），与 conf 分开。
 * 它是「行为记录」，不是「配置」：清配置不应该把学习结果一起清掉，反之亦然。</p>
 */
public final class Adaptive {

    private static final String P = "antiburn_adaptive";
    private static final String K_FIRST = "first_at";
    private static final String K_SESSIONS = "sessions";
    private static final String K_MISTAKES = "mistakes";
    private static final String K_SNOOZE = "snooze_until";
    private static final String K_LAST_SUG = "last_sug";
    private static final String K_LAST_SESSION = "last_session_at";

    /** 建议：夜间开深色跟随。 */
    public static final String SUG_DARK = "dark_follow";

    /** 一条建议。字段是给人看的，不含任何自动化入口。 */
    public static final class Suggestion {
        public final String id;
        public final String title;
        public final String desc;
        /** 一键按钮上的字 */
        public final String accept;

        Suggestion(String id, String title, String desc, String accept) {
            this.id = id;
            this.title = title;
            this.desc = desc;
            this.accept = accept;
        }
    }

    private Adaptive() {
    }

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(P, Context.MODE_PRIVATE);
    }

    /**
     * 每次 App 进前台调一次：记首次使用与累计会话数。
     *
     * <p>60 秒去抖：onCreate 在旋转屏幕、分屏切换、深色切换时都会被重建，
     * 不节流的话「用了 30 次」可能只是把手机转了 30 次，阶段判定会提前跳到「稳定期」。</p>
     */
    public static void session(Context ctx) {
        try {
            SharedPreferences p = sp(ctx);
            long now = System.currentTimeMillis();
            SharedPreferences.Editor e = p.edit();
            if (p.getLong(K_FIRST, 0L) == 0L) {
                e.putLong(K_FIRST, now);
                Diag.force("ADAPT first");
            }
            if (now - p.getLong(K_LAST_SESSION, 0L) >= 60_000L) {
                e.putLong(K_LAST_SESSION, now);
                e.putInt(K_SESSIONS, p.getInt(K_SESSIONS, 0) + 1);
            }
            e.apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 新手期 / 成长期 / 稳定期。
     *
     * <p>只用于文案与「要不要更主动地提示」，不参与任何开关判定 ——
     * 阶段判断写错最多是一句话说得不对，不会把用户的配置改坏。</p>
     */
    public static String stage(Context ctx) {
        try {
            SharedPreferences p = sp(ctx);
            long first = p.getLong(K_FIRST, 0L);
            int sessions = p.getInt(K_SESSIONS, 0);
            long days = first == 0L ? 0 : (System.currentTimeMillis() - first) / 86_400_000L;
            if (days < 7 || sessions < 5) {
                return "新手期";
            }
            if (sessions < 30 || p.getInt(K_MISTAKES, 0) > 0) {
                return "成长期";
            }
            return "稳定期";
        } catch (Throwable t) {
            return "新手期";
        }
    }

    /**
     * 当前场景是否该给一条建议。返回 null 表示「什么都不说」。
     *
     * @param darkFollowOn 用户当前的深色跟随开关
     * @param adaptiveOn   自适应总开关
     */
    public static Suggestion suggestion(Context ctx, boolean darkFollowOn, boolean adaptiveOn) {
        if (!adaptiveOn || darkFollowOn) {
            return null;
        }
        try {
            SharedPreferences p = sp(ctx);
            if (System.currentTimeMillis() < p.getLong(K_SNOOZE, 0L)) {
                return null;
            }
            int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
            boolean night = hour >= 22 || hour < 6;
            int mode = ctx.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK;
            boolean sysDark = mode == Configuration.UI_MODE_NIGHT_YES;
            if (!night && !sysDark) {
                return null;
            }
            String when = sysDark ? "系统已经是深色" : "现在是夜里";
            return new Suggestion(SUG_DARK, when,
                    "把白底文档换黑底，图片不变色；白天或系统切回浅色会自动恢复。只对已勾进 LSPosed 作用域的 App 生效",
                    "开启深色跟随");
        } catch (Throwable t) {
            return null;
        }
    }

    /** 用户点了「开启」：写一个键，然后记一笔。 */
    public static void accept(Context ctx) {
        try {
            ConfStore.update("eye_dark_follow", "1");
            sp(ctx).edit().putString(K_LAST_SUG, SUG_DARK).apply();
            Diag.force("ADAPT accept " + SUG_DARK);
        } catch (Throwable ignored) {
        }
    }

    /** 用户点了「以后再说」：24 小时内不再提示。 */
    public static void dismiss(Context ctx) {
        try {
            sp(ctx).edit()
                    .putLong(K_SNOOZE, System.currentTimeMillis() + 24L * 3600_000L)
                    .apply();
            Diag.force("ADAPT snooze 24h");
        } catch (Throwable ignored) {
        }
    }

    /**
     * 用户反馈「刚才那下不合适」。
     *
     * <p>累计 3 次就不再给任何主动建议 —— 一个总在猜错的东西，最礼貌的做法是闭嘴。</p>
     */
    public static void mistake(Context ctx) {
        try {
            SharedPreferences p = sp(ctx);
            int n = p.getInt(K_MISTAKES, 0) + 1;
            p.edit().putInt(K_MISTAKES, n).apply();
            Diag.force("ADAPT mistake n=" + n);
        } catch (Throwable ignored) {
        }
    }

    /** 是否已经「猜错太多次」，此时 UI 应彻底不再出现建议条。 */
    public static boolean muted(Context ctx) {
        try {
            return sp(ctx).getInt(K_MISTAKES, 0) >= 3;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 诊断行：一行说明当前阶段与是否被静音。 */
    public static String diagLine(Context ctx) {
        try {
            SharedPreferences p = sp(ctx);
            return "ADAPT stage=" + stage(ctx)
                    + " sessions=" + p.getInt(K_SESSIONS, 0)
                    + " mistakes=" + p.getInt(K_MISTAKES, 0)
                    + " snooze=" + (System.currentTimeMillis() < p.getLong(K_SNOOZE, 0L) ? 1 : 0);
        } catch (Throwable t) {
            return "ADAPT stage=?";
        }
    }
}
