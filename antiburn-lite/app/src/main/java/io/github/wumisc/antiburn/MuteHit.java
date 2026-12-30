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
 * 母开关上 —— 关掉顶部栏，抖音的静音键就跟着不藏了。合并成一处之后，判据只有一套，
 * 四个 App 只在「哪个开关、哪些 id」上不同。</p>
 *
 * <p><b>v3.6.12 全面加固</b>：旧版按 DFS 顺序「先到先得」，收满 2 个就停 —— 只要
 * 右侧互动列、幽灵窗里任何一个近方图标先被扫到，真正的静音键就会因为名额耗尽而漏掉
 * （日志 MUTE x2 hid 但白圆静音键还在，即此）。现在改成<b>候选池 + 置信度排序</b>：
 * 先把全树所有可能命中的节点收进池子、逐项打分，再取分数最高的 1~2 枚。等级：
 * 实证 id &gt; 无障碍描述 &gt; 整段文案 &gt; 几何带；同等条件下 clickable / 含图标
 * 的按钮优先。同时新增 contentDescription 语义锚点（很多版本只给喇叭挂「关闭静音」
 * 之类的无障碍文案，没有 id 也未必落在老的几何带里）。</p>
 *
 * <p><b>几何带收紧</b>：右下带下限从 60% 屏高抬到 76% 屏高 —— 右侧互动列的心形 /
 * 评论 / 收藏集中 60%~75%，旧下限把它们全划进静音候选；真正的静音键在 80% 以下
 * （抖音 0.886h、红果 0.709h 走独立的左下带）。</p>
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

    /**
     * v3.6.12：无障碍描述判据（contentDescription）。只做「整段归一化后等于或以这些词开头」，
     * 不拿 contains 去扫整段长描述，避免「静音播放提示」之类的说明文字误入。
     */
    private static final String[] DESCS = {
            "取消静音", "关闭静音", "开启静音", "打开静音", "静音", "已静音",
            "开启声音", "打开声音", "关闭声音", "声音已关闭", "声音已开启",
            "mute", "unmute", "soundoff", "soundon", "volumeoff", "volumeon"
    };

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

    /** 候选：view + 置信度分数（越大越可信）。 */
    private static final class Cand {
        final View view;
        final int score;

        Cand(View view, int score) {
            this.view = view;
            this.score = score;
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
        List<Cand> pool = new ArrayList<>(8);
        walk(root, 0, kind, host, pool, w, h);
        // 置信度降序（插入排序，池子很小）
        for (int i = 1; i < pool.size(); i++) {
            Cand cur = pool.get(i);
            int j = i - 1;
            while (j >= 0 && pool.get(j).score < cur.score) {
                pool.set(j + 1, pool.get(j));
                j--;
            }
            pool.set(j + 1, cur);
        }
        for (Cand c : pool) {
            if (out.size() >= MAX_HITS) {
                break;
            }
            boolean overlap = false;
            for (View p : out) {
                if (isAncestorOrSelf(p, c.view) || isAncestorOrSelf(c.view, p)) {
                    overlap = true;
                    break;
                }
            }
            if (!overlap) {
                out.add(c.view);
            }
        }
        return out;
    }

    private static boolean isAncestorOrSelf(View a, View b) {
        if (a == null || b == null) {
            return false;
        }
        if (a == b) {
            return true;
        }
        View cur = b;
        for (int i = 0; i < 40 && cur != null; i++) {
            if (cur == a) {
                return true;
            }
            if (!(cur.getParent() instanceof View)) {
                break;
            }
            cur = (View) cur.getParent();
        }
        return false;
    }

    private static void walk(View v, int depth, VideoApps.Kind kind, Host host,
                             List<Cand> pool, int w, int h) {
        if (v == null || depth > MAX_DEPTH || pool.size() >= 24) {
            return;
        }
        try {
            // v3.6.11：isShown() 同时覆盖「父容器被上一轮 hideSafe 压成 INVISIBLE」的情况。
            if (host.isOwnOverlay(v) || !v.isShown()) {
                return;
            }
            int sc = score(v, kind, host, w, h);
            if (sc > 0) {
                pool.add(new Cand(v, sc));
                // 命中即止：命中父容器后再往里走会把「子节点 + 父容器」各藏一次，
                // 恢复时容易出现只回来一半的残影。
                return;
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    walk(g.getChildAt(i), depth + 1, kind, host, pool, w, h);
                }
            }
        } catch (Throwable ignored) {
            // 单个节点异常不能中断整轮扫描，更不能冒到宿主主线程
        }
    }

    /** @return &gt;0 = 候选及置信度；0 = 不是候选。 */
    private static int score(View v, VideoApps.Kind kind, Host host, int w, int h) {
        int bonus = 0;
        try {
            if (v.isClickable()) {
                bonus += 60;
            }
            if (hasImage(v, 0)) {
                bonus += 40;
            }
            if (!(v instanceof ViewGroup)) {
                bonus += 20;
            }
        } catch (Throwable ignored) {
        }
        // 1) id 白名单（实证过）—— 最高置信。加尺寸门槛，防止同名 id 是整条容器。
        String id = idOf(v);
        if (id != null) {
            for (String want : idsFor(kind)) {
                if (want.equals(id) && smallEnough(v, w, h)) {
                    return 1000 + bonus;
                }
            }
        }
        // 1b) 通用 id 语义：宿主给静音键起过 slide_play_mute / story_ctrl_mute /
        //     cancel_mute_button 等各种名字，只靠白名单永远追不上版本。id 里带 mute/sound/
        //     volume 的小型近方控件视作静音键（仍限定 smallEnough + nearSquare + onScreen，
        //     设置页整条卡片不会被误收）。v3.6.13。
        if (id != null && idMuteLike(id) && smallEnough(v, w, h)
                && nearSquare(v, w) && onScreen(v, host)) {
            return 950 + bonus;
        }
        // 2) 无障碍描述（contentDescription）—— 只看小按钮 + 近方 + 屏内。
        if (descMatch(v) && smallEnough(v, w, h) && nearSquare(v, w) && onScreen(v, host)) {
            return 800 + bonus;
        }
        // 3) 小按钮上的整段文案 —— 同样要求小尺寸近方 + 屏内，不再「屏幕上任何地方
        //    出现『静音』二字就收」（设置页 / 评论里的文字会误入）。
        if (textOnly(v) && smallEnough(v, w, h) && nearSquare(v, w) && onScreen(v, host)) {
            return 700 + bonus;
        }
        // 4) 几何兜底（小尺寸近方 + 落在静音键专属带里）。
        int g = geometry(v, kind, host, w, h);
        return g > 0 ? g + bonus : 0;
    }

    private static boolean idMuteLike(String id) {
        String s = id.toLowerCase(java.util.Locale.ROOT);
        return s.contains("mute") || s.contains("sound") || s.contains("volume");
    }

    private static boolean hasImage(View v, int depth) {
        if (v == null || depth > 4) {
            return false;
        }
        if (v instanceof android.widget.ImageView) {
            return true;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (hasImage(g.getChildAt(i), depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean nearSquare(View v, int w) {
        int vw = v.getWidth();
        int vh = v.getHeight();
        return vw > 0 && vh > 0 && Math.abs(vw - vh) <= w * 0.05f;
    }

    private static boolean descMatch(View v) {
        try {
            CharSequence cs = v.getContentDescription();
            if (cs == null) {
                return false;
            }
            String s = cs.toString().trim().toLowerCase(java.util.Locale.ROOT)
                    .replace(" ", "").replace("，", "").replace(",", "")
                    .replace("。", "").replace("：", "").replace(":", "");
            if (s.isEmpty() || s.length() > 12) {
                return false;
            }
            for (String d : DESCS) {
                if (s.equals(d) || s.startsWith(d)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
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
    private static boolean textOnly(View v) {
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
                return true;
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
     * 只认纯图形叶子 / 小容器：TextView 排除 —— 右下角那些「关注 / 展开」文字本身就近正方，
     * 收进来会误藏。
     *
     * @return 置信度（几何带内）或 0（不是候选）
     */
    private static int geometry(View v, VideoApps.Kind kind, Host host, int w, int h) {
        if (v instanceof TextView) {
            return 0;
        }
        int vw = v.getWidth();
        int vh = v.getHeight();
        if (vw < w * 0.05f || vw > w * 0.14f) {
            return 0;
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
        // v3.6.21：快手片场页的白圆静音键实测约 140x143（5.16% 屏高），与旧下限
        // 5% 只差几像素，不同分辨率/主题下就会被挡掉；统一放宽到 3% 屏高，
        // 仍由近正方 + 右下专属带 + 无文字约束兜底，不会把正文/胶囊收进来。
        if (vh < h * 0.03f || vh > h * 0.14f) {
            return 0;
        }
        // 近正方：排除进度条、胶囊、细条
        if (Math.abs(vw - vh) > w * 0.035f) {
            return 0;
        }
        // v3.6.11：抖音主页静音键本体是 143x143 的 FrameLayout（id=syg/ssh），图标只是
        // 里面的子 ImageView；只藏子 ImageView 会留下白色圆底继续烧屏。小尺寸近方容器
        // （≤3 个子、不含文字）与叶子同等对待，整只按钮一起藏。
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            if (g.getChildCount() == 0 || g.getChildCount() > 3 || containsTextView(g, 0)) {
                return 0;
            }
        }
        if (host.containsVideoSurface(v)) {
            return 0;
        }
        int[] l = host.loc(v);
        if (l == null) {
            return 0;
        }
        float cx = l[0] + vw / 2f;
        float cy = l[1] + vh / 2f;
        // v3.6.11：只收当前屏幕内的节点 —— 信息流预加载的下一页/上一页静音键也在同一几何带，
        // 不校验屏幕范围会把配额先塞满，当前页的反而没收。
        if (cx <= 0 || cx >= w || cy <= 0 || cy >= h) {
            return 0;
        }
        // 右下（竖屏主位置）与右上（横屏 / B站全屏）两条带。
        // v3.6.12：右下带下限 0.60h → 0.76h，彻底让开右侧互动列（心形/评论约 0.64h）。
        boolean bottomRight = cx > w * 0.72f && cy > h * 0.76f;
        boolean topRight = cx > w * 0.72f && cy < h * 0.18f;
        if (dramaBottomLeft) {
            return 330;
        }
        if (bottomRight) {
            // 越靠右下角越像静音键（真正的静音键贴右下；互动列在同带上方）。
            return 300 + (int) ((cy / h - 0.76f) * 200f);
        }
        if (topRight) {
            return 280;
        }
        return 0;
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