package com.seekstars.muselauncher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.AnimationDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.GradientDrawable;
import android.icu.text.BreakIterator;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.DisplayMetrics;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

/**
 * 头像磁贴工厂。
 *
 * 文字头像：按实际字形宽度自动缩小字号（Paint.measureText），双字符不再换行/裁切，
 * CJK 与 Emoji 都按真实宽度计算；单行居中。
 * 图片头像：圆角 ImageView，CENTER_CROP 填满磁贴（与文字磁贴同圆角比例）。
 */
final class AvatarTile {

    /** 文本宽度预算（占磁贴边长比例），同时保证纵向不被裁切 */
    static final float WIDTH_BUDGET = 0.82f;
    private static final Typeface SERIF_BOLD_ITALIC =
            Typeface.create("serif", Typeface.BOLD_ITALIC);
    /** 缓存已算好的自适应字号，避免每次 renderAccounts 重复构建数十个 StaticLayout */
    private static final LruCache<String, Float> FIT_CACHE = new LruCache<>(64);

    private AvatarTile() {
    }

    static void trimMemory() {
        FIT_CACHE.evictAll();
    }

    private static final java.util.Map<Long, java.lang.ref.WeakReference<MuseVideoAvatarView>> LIVE_VIDEO_TILES =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 状态变化时原地双槽交叉淡入切换已挂载的 Muse 视频头像，不触发整栏重建。 */
    static boolean updateLiveVideoTile(Context c, long accountId, String videoPath,
                                       int startPosMs, int transitionMs) {
        java.lang.ref.WeakReference<MuseVideoAvatarView> ref = LIVE_VIDEO_TILES.get(accountId);
        MuseVideoAvatarView v = ref != null ? ref.get() : null;
        if (v == null || !v.isAttachedToWindow()) return false;
        v.switchVideo(videoPath, AvatarStore.loadMuse(c, accountId), startPosMs, transitionMs);
        return true;
    }

    /** 组合入口（默认静态兜底，不占用硬件视频解码器；左侧栏传 allowVideo=true 启用 24fps MP4 动态头像） */
    static View create(Context c, int sizePx, float maxTextSp, Account a) {
        return create(c, sizePx, maxTextSp, a, false);
    }

    /** 组合入口：用户手动上传图片优先，否则左侧栏优先 24fps 硬件解码 Muse MP4 动态头像，再回退静态 Muse 图与文字磁贴 */
    static View create(Context c, int sizePx, float maxTextSp, Account a, boolean allowVideo) {
        if (a != null) {
            if (a.hasImage) {
                Bitmap bmp = AvatarStore.load(c, a.id);
                if (bmp != null) return image(c, sizePx, bmp);
            } else {
                if (allowVideo) {
                    String vidPath = AvatarStore.loadMuseVideoPath(c, a.id);
                    if (vidPath != null && !vidPath.isEmpty()) {
                        Bitmap fallback = AvatarStore.loadMuse(c, a.id);
                        MuseVideoAvatarView vidView = new MuseVideoAvatarView(c, sizePx, vidPath, fallback);
                        LIVE_VIDEO_TILES.put(a.id, new java.lang.ref.WeakReference<>(vidView));
                        return vidView;
                    }
                    java.util.List<Bitmap> frames = AvatarStore.loadMuseFrames(c, a.id);
                    if (frames.size() > 1) return animatedImage(c, sizePx, frames);
                    if (frames.size() == 1) return image(c, sizePx, frames.get(0));
                } else {
                    Bitmap staticMuse = AvatarStore.loadMuse(c, a.id);
                    if (staticMuse != null) return image(c, sizePx, staticMuse);
                }
            }
        }
        return text(c, sizePx, maxTextSp, a == null ? null : a.avatar);
    }

    static ImageView animatedImage(Context c, int sizePx, java.util.List<Bitmap> frames) {
        ImageView iv = new ImageView(c);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        AnimationDrawable anim = new AnimationDrawable();
        anim.setOneShot(false);
        for (Bitmap f : frames) {
            if (f != null && !f.isRecycled()) {
                anim.addFrame(new BitmapDrawable(c.getResources(), f), 260);
            }
        }
        iv.setImageDrawable(anim);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(sizePx * 0.275f);
        iv.setBackground(bg);
        iv.setClipToOutline(true);
        iv.setLayoutParams(new ViewGroup.LayoutParams(sizePx, sizePx));
        iv.post(anim::start);
        return iv;
    }

    /** 合并工作组头像磁贴：优先使用工作组自定义图片/文字头像，未配置时回退至当前活跃子号头像 */
    static View createForPool(Context c, int sizePx, float maxTextSp,
                              MergedPoolStore.MergedAccountPool pool, Account fallbackMember) {
        return createForPool(c, sizePx, maxTextSp, pool, fallbackMember, false);
    }

    static View createForPool(Context c, int sizePx, float maxTextSp,
                              MergedPoolStore.MergedAccountPool pool, Account fallbackMember,
                              boolean allowVideo) {
        if (pool != null) {
            if (pool.hasImage) {
                Bitmap bmp = AvatarStore.loadPool(c, pool.id);
                if (bmp != null) return image(c, sizePx, bmp);
            }
            if (pool.avatar != null && !pool.avatar.trim().isEmpty()) {
                return text(c, sizePx, maxTextSp, pool.avatar);
            }
        }
        return create(c, sizePx, maxTextSp, fallbackMember, allowVideo);
    }

    static TextView text(Context c, int sizePx, float maxTextSp, String raw) {
        TextView t = new TextView(c);
        String s = normalize(raw);
        t.setText(s);
        t.setTypeface(SERIF_BOLD_ITALIC);
        t.setTextColor(0xFF2F7CF6);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX,
                fitTextSizePx(c, s, maxTextSp, sizePx));
        t.setSingleLine(true);
        t.setGravity(Gravity.CENTER);
        t.setIncludeFontPadding(false);
        t.setBackgroundResource(R.drawable.bg_mtile);
        t.setLayoutParams(new ViewGroup.LayoutParams(sizePx, sizePx));
        return t;
    }

    static ImageView image(Context c, int sizePx, Bitmap bmp) {
        ImageView iv = new ImageView(c);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setImageBitmap(bmp);
        // 与 bg_mtile（40dp 圆角 11dp）一致的比例裁圆角，并裁掉透明角
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(sizePx * 0.275f);
        iv.setBackground(bg);
        iv.setClipToOutline(true);
        iv.setLayoutParams(new ViewGroup.LayoutParams(sizePx, sizePx));
        return iv;
    }

    /** 头像文本归一化：去掉首尾空白，按字形（grapheme）截到 2 个，空则回退 "m" */
    static String normalize(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return "m";
        s = limit(s, 2);
        return s.isEmpty() ? "m" : s;
    }

    /** 按字形截断（surrogate pair / 组合字符不劈半），比按 char 截断安全 */
    static String limit(String s, int max) {
        if (s == null || s.isEmpty()) return "";
        BreakIterator it = BreakIterator.getCharacterInstance();
        it.setText(s);
        int end = it.first();
        for (int i = 0; i < max; i++) {
            int next = it.next();
            if (next == BreakIterator.DONE) break;
            end = next;
        }
        return s.substring(0, end);
    }

    /** 使用最终像素字号测量宽高，包含系统字体缩放及 Emoji 的回退字体行高（二分查找 + 结果缓存）。 */
    private static float fitTextSizePx(Context c, String s, float maxTextSp, int sizePx) {
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        String cacheKey = s + "|" + sizePx + "|" + maxTextSp + "|" + dm.density + "|" + dm.scaledDensity;
        Float cached = FIT_CACHE.get(cacheKey);
        if (cached != null) return cached;

        TextPaint p = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        p.setTypeface(SERIF_BOLD_ITALIC);
        float maxPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, maxTextSp, dm);
        float budget = sizePx * WIDTH_BUDGET;
        Rect bounds = new Rect();

        float best;
        if (maxPx <= 1f || fits(s, sizePx, maxPx, budget, p, bounds)) {
            best = Math.max(maxPx, 1f);
        } else {
            float lo = 1f;
            float hi = maxPx;
            while (hi - lo > 0.5f) {
                float mid = (lo + hi) * 0.5f;
                if (fits(s, sizePx, mid, budget, p, bounds)) {
                    lo = mid;
                } else {
                    hi = mid;
                }
            }
            best = Math.max(lo, 1f);
        }
        FIT_CACHE.put(cacheKey, best);
        return best;
    }

    private static boolean fits(String s, int sizePx, float px, float budget,
                                TextPaint p, Rect bounds) {
        p.setTextSize(px);
        p.getTextBounds(s, 0, s.length(), bounds);
        if (Math.max(p.measureText(s), bounds.width()) > budget) return false;
        StaticLayout layout = StaticLayout.Builder.obtain(s, 0, s.length(), p,
                        Math.max(1, sizePx))
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .setUseLineSpacingFromFallbacks(true)
                .build();
        return layout.getLineCount() == 1 && layout.getHeight() <= budget;
    }
}
