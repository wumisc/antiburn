package io.github.wumisc.antiburn;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;

/**
 * v3.6.4：护眼暖色层「只在四个视频 App 里」的那一版实现。
 *
 * <p>用户的原话是「护眼仅在这 4 个 APP 上使用」。全局悬浮窗虽然覆盖得全，
 * 但它要一条「显示在其他应用上层」的权限，而且看相册、看股票时也泛着暖色，
 * 并不符合直觉。所以默认改成：</p>
 *
 * <ul>
 *   <li><b>仅视频 App（默认）</b>：暖色层是本 App 进程里加进 DecorView 的一个子 View。
 *       它跟着宿主页面一起出现、一起销毁，天然只在抖音 / 快手 / 红果 / B站 里；
 *       不需要悬浮窗权限，也不会在别的 App 上多一层。</li>
 *   <li><b>全部界面</b>：仍走 {@link EyeWarmOverlay} 的 2038 全屏窗，用户自己选。</li>
 * </ul>
 *
 * <p>两个关键约束：</p>
 * <ol>
 *   <li>必须是最上层的子 View —— 宿主自己的白色背景 / RecyclerView 会把它盖住，
 *       那就等于没画。加在 DecorView 末尾即可，SurfaceView 的视频画面在窗口下面，
 *       同样被这层压住。</li>
 *   <li>必须不吃触摸、不进读屏。{@code clickable=false} 的 View 在
 *       {@code onTouchEvent} 返回 false，触摸会继续派发给下面的兄弟节点，
 *       所以「评论、点赞、滑动」全都不受影响。</li>
 * </ol>
 */
public final class WarmLayer {

    /** 挂到 DecorView 上的标记，重复 onResume 时认得出自己。 */
    private static final int TAG_KEY = 0x616e7469; // "anti"

    private WarmLayer() {
    }

    /**
     * 按当前配置挂上 / 改色 / 摘掉。幂等，onResume 与 tick 都可以直接调。
     *
     * <p>{@code root} 必须是当前前台页的 DecorView；不是 ViewGroup 时直接放弃——
     * 宁可这一页不偏色，也不要 throw 出去把宿主页面拖崩。</p>
     */
    static void sync(Activity act, View root) {
        if (!(root instanceof ViewGroup)) {
            return;
        }
        // 「全部界面」交给全局悬浮窗，这里再画一层就是双倍偏色
        int argb = Config.eyeWarmScope == 0 ? Config.eyeWarmArgb(act) : 0;
        ViewGroup parent = (ViewGroup) root;
        View old = parent.findViewWithTag(TAG_KEY);
        if (argb == 0) {
            if (old != null) {
                parent.removeView(old);
            }
            return;
        }
        if (old instanceof TintView) {
            ((TintView) old).setColor(argb);
            // 可能是上一页残留的层级，重新提到最上面（切换 Activity 时偶发）
            if (parent.indexOfChild(old) != parent.getChildCount() - 1) {
                parent.removeView(old);
                parent.addView(old, params());
            }
            return;
        }
        if (old != null) {
            parent.removeView(old);
        }
        TintView v = new TintView(act);
        v.setColor(argb);
        v.setTag(TAG_KEY);
        try {
            parent.addView(v, params());
        } catch (Throwable t) {
            XposedInit.diag("EYEAPP add fail " + t.getClass().getSimpleName());
        }
    }

    /** 只改颜色，不重挂。窗口没打开时什么也不做。 */
    static void recolor(android.content.Context ctx, View root) {
        if (!(root instanceof ViewGroup)) {
            return;
        }
        View old = ((ViewGroup) root).findViewWithTag(TAG_KEY);
        if (old instanceof TintView) {
            ((TintView) old).setColor(
                    Config.eyeWarmScope == 0 ? Config.eyeWarmArgb(ctx) : 0);
        }
    }

    /** 热重载 / 退出前摘干净，别把旧类加载器的 View 留在宿主树上。 */
    static void releaseFrom(View root) {
        if (!(root instanceof ViewGroup)) {
            return;
        }
        View old = ((ViewGroup) root).findViewWithTag(TAG_KEY);
        if (old != null) {
            try {
                ((ViewGroup) root).removeView(old);
            } catch (Throwable ignored) {
            }
        }
    }

    private static ViewGroup.LayoutParams params() {
        return new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
    }

    /** 纯色层。不吃触摸、不抢焦点、不进读屏。 */
    private static final class TintView extends View {
        private final android.graphics.Paint paint = new android.graphics.Paint();
        private int argb;

        TintView(Activity act) {
            super(act);
            paint.setStyle(android.graphics.Paint.Style.FILL);
            paint.setAntiAlias(false);
            setWillNotDraw(false);
            setClickable(false);
            setFocusable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            // 不想被「隐藏固定元素」那套 alpha 逻辑顺带改亮度
            setTag(TAG_KEY);
        }

        void setColor(int next) {
            if (argb == next) {
                return;
            }
            argb = next;
            invalidate();
        }

        @Override
        public boolean onTouchEvent(android.view.MotionEvent e) {
            // 返回 false 才会把事件继续派给下面的兄弟节点（评论 / 点赞 / 滑动都靠它）
            return false;
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            super.onDraw(canvas);
            if (argb == 0) {
                return;
            }
            paint.setColor(argb);
            canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
        }
    }
}
