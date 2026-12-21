package io.github.wumisc.antiburn;

import android.content.Context;
import android.media.AudioManager;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * v3.6.0：四个视频 App 的「静音喇叭」—— 判据与呈现的唯一真源。
 *
 * <p><b>为什么单独一个类</b>：抖音那条几何判据是 v3.4.24 真机试出来的，快手的
 * {@code cancel_mute_button} 是 NDUMP 实测 id，两者原本各写一份、还各自绑在不同的
 * 母开关上（抖音挂在顶部栏分支里，快手挂在右侧列分支里）—— 关掉顶部栏，抖音的静音键
 * 就跟着不藏了，这是上一版的真实缺陷。合并成一处之后，判据只有一套，四个 App 只在
 * 「哪个开关、哪些 id」上不同。</p>
 *
 * <p><b>三级判据</b>：id 白名单 → 子树文案 → 几何兜底。id 只有真机实证过的才写进来；
 * 拿不到 id 的（抖音全系、B站部分版本）一律走几何。几何只认叶子视图：
 * 近正方（宽高差 ≤ 3.5% 屏宽）、5%~14% 屏宽、落在右下或右上两条带里、
 * 自身不含视频画面。最多收 2 枚（横屏可能左右各一）。</p>
 *
 * <p><b>三种呈现</b>：GHOST 常藏（alpha=0，点得到）；SHOW 常显（完全不动）；
 * AUTO 按静音状态 —— 已静音就显（这时用户要的是「取消静音」），没静音就藏
 * （这时的喇叭只是个常亮的小图标）。AUTO 读不到音频状态时退回「显」，
 * 宁可多一个亮点，也不让用户点不到取消静音。</p>
 *
 * <p><b>安全边界</b>：本类不做任何 View 写入，只负责「找出哪些 View」和「该藏还是该显」。
 * 真正的 write 仍走 {@code DouyinHook.hideGhost / showDeep}，语义与回滚快照单一真源。</p>
 */
final class MuteHit {

    /** 呈现方式。数值与 conf 的 mute_mode 一一对应，顺序不能改。 */
    enum Mode {
        /** 0：常藏（幽灵，看不见但点得到） */
        GHOST,
        /** 1：常显（模块完全不碰这个按钮） */
        SHOW,
        /** 2：自动（静音时显、未静音时藏） */
        AUTO
    }

    /** 遍历深度上限：与 DouyinHook.MAX_DEPTH 保持同一口径，防 Compose 深层嵌套 */
    private static final int MAX_DEPTH = 32;
    /** 单个页面最多收几枚静音键：竖屏 1 枚，横屏左右各 1 枚 */
    private static final int MAX_HITS = 2;

    /** id 白名单：只写真机 NDUMP 实证过的，猜出来的 id 一律不进。 */
    private static final String[] IDS_KUAISHOU = {"cancel_mute_button"};
    private static final String[] IDS_NONE = {};

    /**
     * 文案判据。只用于「一个 ViewGroup 里就一两个短文案」的小按钮，
     * 且要求整段文本 equals 而不是 contains —— 「静音」两字在设置页到处都是，contains 必误伤。
     */
    private static final String[] TEXTS = {"取消静音", "静音", "已静音", "mute", "unmute"};

    /** 宿主提供的几何基元。判据只写一份，屏幕尺寸/自身遮罩/视频面判定复用 DouyinHook。 */
    interface Host {
        int screenW(View root);

        int screenH(View root);

        boolean isOwnOverlay(View v);

        boolean containsVideoSurface(View v);

        int[] loc(View v);
    }

    private MuteHit() {
    }

    static Mode modeOf(int raw) {
        switch (raw) {
            case 1:
                return Mode.SHOW;
            case 2:
                return Mode.AUTO;
            default:
                return Mode.GHOST;
        }
    }

    static String label(Mode m) {
        switch (m) {
            case SHOW:
                return "show";
            case AUTO:
                return "auto";
            default:
                return "ghost";
        }
    }

    /** 这一个 App 的 id 白名单。红果 / B站 暂无实证 id，整条走几何兜底。 */
    static String[] idsFor(VideoApps.Kind kind) {
        if (kind == VideoApps.Kind.KUAISHOU) {
            return IDS_KUAISHOU;
        }
        return IDS_NONE;
    }

    /**
     * 这一轮该不该藏。
     *
     * @return true = 藏（幽灵），false = 显
     */
    static boolean hideNow(Context ctx, Mode m) {
        if (m == Mode.SHOW) {
            return false;
        }
        if (m == Mode.GHOST) {
            return true;
        }
        return !isMuted(ctx);
    }

    /**
     * 音乐流是否已静音。
     *
     * <p>读不到（无 AudioManager / ROM 屏蔽 / 抛异常）时返回 true，即 {@link Mode#AUTO} 下
     * 退化为「显」——宁可多一个亮点，也不能让用户找不到「取消静音」。</p>
     */
    static boolean isMuted(Context ctx) {
        try {
            if (ctx == null) {
                return true;
            }
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                return true;
            }
            return am.isStreamMute(AudioManager.STREAM_MUSIC);
        } catch (Throwable t) {
            return true;
        }
    }

    /** 收集本轮命中的静音键。只读，不改任何属性。 */
    static List<View> collect(View root, VideoApps.Kind kind, Host host) {
        List<View> out = new ArrayList<>(MAX_HITS);
        if (root == null || host == null) {
            return out;
        }
        int w;
        int h;
        try {
            w = host.screenW(root);
            h = host.screenH(root);
        } catch (Throwable t) {
            return out;
        }
        if (w <= 0 || h <= 0) {
            return out;
        }
        walk(root, 0, kind, host, out, w, h);
        return out;
    }

    private static void walk(View v, int depth, VideoApps.Kind kind, Host host,
                             List<View> out, int w, int h) {
        if (v == null || depth > MAX_DEPTH || out.size() >= MAX_HITS) {
            return;
        }
        try {
            // v3.6.11：isShown() 同时覆盖「父容器被上一轮 hideSafe 压成 INVISIBLE」的情况。
            // 旧版只判自身 GONE，右侧互动列里的心形/评论图标（同为近方小叶子）会抢在
            // 真正的静音键之前占满 MAX_HITS=2 —— 日志 MUTE x2 hid 但静音键纹丝不动即此。
            if (host.isOwnOverlay(v) || !v.isShown()) {
                return;
            }
            if (hit(v, kind, host, w, h)) {
                out.add(v);
                // 命中即止：命中父容器后再往里走会把「子节点 + 父容器」各藏一次，
                // 恢复时容易出现只回来一半的残影。
                return;
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    walk(g.getChildAt(i), depth + 1, kind, host, out, w, h);
                }
            }
        } catch (Throwable ignored) {
            // 单个节点异常不能中断整轮扫描，更不能冒到宿主主线程
        }
    }

    private static boolean hit(View v, VideoApps.Kind kind, Host host, int w, int h) {
        // 1) id 白名单。加了尺寸门槛，与 v3.4.19 的原实现一致：
        // 同名 id 在别的页面可能是整条容器，收进来会一次藏掉半屏。
        String id = idOf(v);
        if (id != null) {
            for (String want : idsFor(kind)) {
                if (want.equals(id) && smallEnough(v, w, h)) {
                    return true;
                }
            }
        }
        // 2) 小按钮上的整段文案
        if (v instanceof ViewGroup && textOnly(v, host)) {
            return true;
        }
        // 3) 几何兜底
        return geometry(v, kind, host, w, h);
    }

    /** id 命中的节点也必须是「小控件」：宽 &lt; 30% 屏宽、高 &lt; 12% 屏高，且真的布局过。 */
    private static boolean smallEnough(View v, int w, int h) {
        int vw = v.getWidth();
        int vh = v.getHeight();
        return vw > 0 && vh > 0 && vw < w * 0.30f && vh < h * 0.12f;
    }

    /**
     * 子树里只有一两个 TextView、且整段文本等于 TEXTS 之一。
     *
     * <p>加「文本数 ≤ 2、单条 ≤ 6 字」两道限制，是为了把「设置页里写着静音的一大块卡片」
     * 挡在外面 —— 那种东西一旦被藏，用户连怎么开回来都找不到。</p>
     */
    private static boolean textOnly(View v, Host host) {
        List<String> texts = new ArrayList<>(3);
        collectText(v, texts, 0);
        if (texts.isEmpty() || texts.size() > 2) {
            return false;
        }
        String all = "";
        for (String s : texts) {
            if (s == null) {
                continue;
            }
            String t = s.trim();
            if (t.isEmpty() || t.length() > 6) {
                return false;
            }
            all = all.isEmpty() ? t : all + " " + t;
        }
        for (String want : TEXTS) {
            if (all.equalsIgnoreCase(want)) {
                // 文案对上了还要落在屏幕上才能信：设置页、列表页也有「静音」两个字。
                return onScreen(v, host);
            }
        }
        return false;
    }

    private static void collectText(View v, List<String> out, int depth) {
        if (v == null || depth > 6 || out.size() > 3) {
            return;
        }
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            if (cs != null) {
                out.add(cs.toString());
            }
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectText(g.getChildAt(i), out, depth + 1);
            }
        }
    }

    /**
     * 只认纯图形叶子：父容器的宽高是整块布局，按几何判会一次收掉半屏；
     * TextView 也要排除 —— 右下角那些「关注 / 展开」文字本身就近正方，收进来会误藏。
     * v3.4.24 的原实现就是 {@code !(ViewGroup) && !(TextView)}，这里原样保留。
     */
    private static boolean geometry(View v, VideoApps.Kind kind, Host host, int w, int h) {
        if (v instanceof TextView) {
            return false;
        }
        int vw = v.getWidth();
        int vh = v.getHeight();
        if (vw < w * 0.05f || vw > w * 0.14f) {
            return false;
        }
        // v3.6.10：红果漫剧/短剧播放页的静音键在左下角（「弹」旁边），且直径约 4.9% 屏高，
        // 刚好低于旧版 5% 下限——真机截图 1280x2772 实测 115x135。红果单独放宽高度下限。
        boolean dramaBottomLeft = false;
        if (kind == VideoApps.Kind.DRAMA) {
            int[] dl = host.loc(v);
            if (dl != null) {
                float dx = dl[0] + vw / 2f;
                float dy = dl[1] + vh / 2f;
                dramaBottomLeft = dx < w * 0.30f && dy > h * 0.55f && dy < h * 0.85f;
            }
        }
        if (vh < h * (dramaBottomLeft ? 0.03f : 0.05f) || vh > h * 0.14f) {
            return false;
        }
        // 近正方：排除进度条、胶囊、细条
        if (Math.abs(vw - vh) > w * 0.035f) {
            return false;
        }
        // v3.6.11：抖音主页静音键本体是 143x143 的 FrameLayout（id=syg/ssh），图标只是
        // 里面的子 ImageView；只藏子 ImageView 会留下白色圆底继续烧屏。小尺寸近方容器
        // （≤3 个子、不含文字）与叶子同等对待，整只按钮一起藏。
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            if (g.getChildCount() == 0 || g.getChildCount() > 3 || containsTextView(g, 0)) {
                return false;
            }
        }
        if (host.containsVideoSurface(v)) {
            return false;
        }
        int[] l = host.loc(v);
        if (l == null) {
            return false;
        }
        float cx = l[0] + vw / 2f;
        float cy = l[1] + vh / 2f;
        // v3.6.11：只收当前屏幕内的节点 —— 信息流预加载的下一页/上一页静音键也在同一几何带，
        // 不校验屏幕范围会把 2 个配额先塞满，当前页的反而没收。
        if (cx <= 0 || cx >= w || cy <= 0 || cy >= h) {
            return false;
        }
        // 右下（竖屏主位置）与右上（横屏 / B站全屏）两条带；右缘中部是头像与互动列，不碰。
        boolean bottomRight = cx > w * 0.72f && cy > h * 0.60f;
        boolean topRight = cx > w * 0.72f && cy < h * 0.18f;
        return bottomRight || topRight || dramaBottomLeft;
    }

    private static boolean containsTextView(View v, int depth) {
        if (v == null || depth > 4) {
            return false;
        }
        if (v instanceof TextView) {
            return true;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (containsTextView(g.getChildAt(i), depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 视图是否真的在屏幕里（排除被滚出屏幕的复用节点）。 */
    private static boolean onScreen(View v, Host host) {
        try {
            if (!v.isShown() || v.getWidth() <= 0 || v.getHeight() <= 0) {
                return false;
            }
            int[] l = host.loc(v);
            if (l == null) {
                return false;
            }
            int w = host.screenW(v.getRootView());
            int h = host.screenH(v.getRootView());
            if (w <= 0 || h <= 0) {
                return false;
            }
            float cx = l[0] + v.getWidth() / 2f;
            float cy = l[1] + v.getHeight() / 2f;
            return cx > 0 && cx < w && cy > 0 && cy < h;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String idOf(View v) {
        try {
            int id = v.getId();
            if (id == View.NO_ID || id == 0) {
                return null;
            }
            return v.getResources().getResourceEntryName(id);
        } catch (Throwable t) {
            return null;
        }
    }
}
