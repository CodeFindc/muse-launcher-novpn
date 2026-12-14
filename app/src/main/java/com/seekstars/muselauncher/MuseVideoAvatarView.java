package com.seekstars.muselauncher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.io.File;

/**
 * 与 muse.ai 官方 Hatch 头像渲染机制一致的双槽交叉淡入淡出硬件解码视图：
 * - 底层垫静态 WebP/PNG 兜底图（首帧解码前零黑屏）；
 * - 上层双 TextureView 槽位（current / incoming）：切换状态视频（idle -> working -> making_something）时，
 *   旧视频继续 24fps 播放不中断，新视频在备用槽位预解码就绪后按页面同款 500ms 交叉淡入，
 *   淡入完成再释放旧 MediaPlayer，彻底消除切视频时的卡顿、黑屏与闪回静态图；
 * - 支持同步页面视频当前播放相位（currentTimeMs），与主页面 Muse 动作自然一致。
 */
final class MuseVideoAvatarView extends FrameLayout {

    private final ImageView fallbackImage;
    private final VideoSlot slotA;
    private final VideoSlot slotB;
    private VideoSlot activeSlot;
    private VideoSlot pendingSlot;
    private String currentVideoPath;
    private boolean windowVisible = true;

    MuseVideoAvatarView(Context context, int sizePx, String videoPath, Bitmap fallbackBitmap) {
        this(context, sizePx, videoPath, fallbackBitmap, false);
    }

    MuseVideoAvatarView(Context context, int sizePx, String videoPath, Bitmap fallbackBitmap, boolean circular) {
        super(context);
        this.currentVideoPath = videoPath;

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(circular ? (sizePx * 0.5f) : (sizePx * 0.275f));
        setBackground(bg);
        setClipToOutline(true);
        setLayoutParams(new ViewGroup.LayoutParams(sizePx, sizePx));

        fallbackImage = new ImageView(context);
        fallbackImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
        if (fallbackBitmap != null && !fallbackBitmap.isRecycled()) {
            fallbackImage.setImageBitmap(fallbackBitmap);
        }
        addView(fallbackImage, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        slotA = new VideoSlot(context);
        slotB = new VideoSlot(context);
        addView(slotA.view, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        addView(slotB.view, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        activeSlot = slotA;
        slotA.load(videoPath, 0, 220, true);
    }

    /** 原地双槽交叉淡入切换状态视频（默认 500ms，与 muse.ai 一致）。 */
    void switchVideo(String newVideoPath, Bitmap newFallback, int startPosMs, int transitionMs) {
        if (newFallback != null && !newFallback.isRecycled()) {
            fallbackImage.setImageBitmap(newFallback);
        }
        if (newVideoPath == null || newVideoPath.isEmpty()) return;
        if (newVideoPath.equals(currentVideoPath) && activeSlot != null && activeSlot.isPlayingOrPreparing()) {
            return;
        }
        currentVideoPath = newVideoPath;
        int dur = transitionMs > 0 ? Math.min(transitionMs, 1500) : 500;

        // 若当前槽位尚未起播，直接在当前槽位播放；否则在备用槽位预加载并交叉淡入
        if (activeSlot == null || !activeSlot.hasRenderedFirstFrame) {
            VideoSlot target = activeSlot != null ? activeSlot : slotA;
            activeSlot = target;
            pendingSlot = null;
            target.load(newVideoPath, startPosMs, dur, true);
            return;
        }

        VideoSlot incoming = (activeSlot == slotA) ? slotB : slotA;
        if (pendingSlot != null && pendingSlot != activeSlot && pendingSlot != incoming) {
            pendingSlot.releasePlayer();
        }
        pendingSlot = incoming;
        incoming.view.animate().cancel();
        incoming.view.setAlpha(0f);
        incoming.view.bringToFront();
        incoming.load(newVideoPath, startPosMs, dur, false);
    }

    private void onSlotFirstFrameRendered(VideoSlot slot, int transitionMs, boolean immediate) {
        if (slot == activeSlot) {
            slot.view.animate().cancel();
            if (immediate || slot.view.getAlpha() >= 0.99f) {
                slot.view.setAlpha(1f);
            } else {
                slot.view.animate().alpha(1f).setDuration(Math.min(transitionMs, 300)).start();
            }
            return;
        }
        if (slot != pendingSlot) {
            slot.releasePlayer();
            return;
        }
        final VideoSlot outgoing = activeSlot;
        activeSlot = slot;
        pendingSlot = null;
        slot.view.animate().cancel();
        slot.view.animate()
                .alpha(1f)
                .setDuration(transitionMs)
                .withEndAction(() -> {
                    if (outgoing != null && outgoing != activeSlot) {
                        outgoing.view.animate().cancel();
                        outgoing.view.setAlpha(0f);
                        outgoing.releasePlayer();
                    }
                })
                .start();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = (visibility == View.VISIBLE);
        if (activeSlot != null) activeSlot.setWindowVisible(windowVisible);
        if (pendingSlot != null) pendingSlot.setWindowVisible(windowVisible);
    }

    @Override
    protected void onDetachedFromWindow() {
        slotA.releaseAll();
        slotB.releaseAll();
        pendingSlot = null;
        super.onDetachedFromWindow();
    }

    private final class VideoSlot implements TextureView.SurfaceTextureListener {
        final TextureView view;
        private Surface surface;
        private MediaPlayer player;
        private String targetPath;
        private int targetStartPosMs;
        private int targetTransitionMs = 500;
        private boolean targetImmediate;
        private int videoWidth;
        private int videoHeight;
        private boolean prepared;
        boolean hasRenderedFirstFrame;

        VideoSlot(Context context) {
            view = new TextureView(context);
            view.setOpaque(false);
            view.setAlpha(0f);
            view.setSurfaceTextureListener(this);
        }

        boolean isPlayingOrPreparing() {
            return player != null;
        }

        void load(String path, int startPosMs, int transitionMs, boolean immediate) {
            this.targetPath = path;
            this.targetStartPosMs = Math.max(0, startPosMs);
            this.targetTransitionMs = transitionMs > 0 ? transitionMs : 500;
            this.targetImmediate = immediate;
            this.hasRenderedFirstFrame = false;
            if (surface != null) {
                startPlayback();
            }
        }

        void setWindowVisible(boolean visible) {
            if (player == null || !prepared) return;
            try {
                if (visible) {
                    if (!player.isPlaying()) player.start();
                } else {
                    if (player.isPlaying()) player.pause();
                }
            } catch (Exception ignored) {
            }
        }

        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
            releaseSurface();
            surface = new Surface(st);
            if (targetPath != null && !targetPath.isEmpty()) {
                startPlayback();
            }
        }

        @Override
        public void onSurfaceTextureSizeChanged(SurfaceTexture st, int width, int height) {
            applyCenterCropTransform(width, height);
        }

        @Override
        public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
            releasePlayer();
            releaseSurface();
            return true;
        }

        @Override
        public void onSurfaceTextureUpdated(SurfaceTexture st) {
        }

        private void startPlayback() {
            releasePlayer();
            if (surface == null || targetPath == null || targetPath.isEmpty()) return;
            File f = new File(targetPath);
            if (!f.exists() || f.length() <= 0) return;

            final int startMs = targetStartPosMs;
            final int transMs = targetTransitionMs;
            final boolean immediate = targetImmediate;

            MediaPlayer mp = new MediaPlayer();
            try {
                mp.setSurface(surface);
                mp.setDataSource(targetPath);
                mp.setLooping(true);
                mp.setVolume(0f, 0f);
                mp.setOnVideoSizeChangedListener((p, w, h) -> {
                    videoWidth = w;
                    videoHeight = h;
                    applyCenterCropTransform(view.getWidth(), view.getHeight());
                });
                mp.setOnInfoListener((p, what, extra) -> {
                    if (p == player && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                        hasRenderedFirstFrame = true;
                        onSlotFirstFrameRendered(this, transMs, immediate);
                    }
                    return false;
                });
                mp.setOnPreparedListener(p -> {
                    if (p != player) return;
                    prepared = true;
                    videoWidth = p.getVideoWidth();
                    videoHeight = p.getVideoHeight();
                    applyCenterCropTransform(view.getWidth(), view.getHeight());
                    try {
                        int dur = p.getDuration();
                        if (startMs > 50 && dur > 300) {
                            p.seekTo(startMs % dur);
                        }
                        if (windowVisible) {
                            p.start();
                        }
                    } catch (Exception ignored) {
                    }
                });
                mp.setOnCompletionListener(p -> {
                    if (p != player || !windowVisible) return;
                    try {
                        p.seekTo(0);
                        p.start();
                    } catch (Exception ignored) {
                    }
                });
                mp.setOnErrorListener((p, what, extra) -> {
                    if (p == player) {
                        view.animate().cancel();
                        view.setAlpha(0f);
                        releasePlayer();
                    }
                    return true;
                });
                player = mp;
                mp.prepareAsync();
            } catch (Exception e) {
                try {
                    mp.release();
                } catch (Exception ignored) {
                }
                view.setAlpha(0f);
            }
        }

        private void applyCenterCropTransform(int viewW, int viewH) {
            if (viewW <= 0 || viewH <= 0 || videoWidth <= 0 || videoHeight <= 0) return;
            float viewRatio = (float) viewW / viewH;
            float videoRatio = (float) videoWidth / videoHeight;
            float scaleX = 1f;
            float scaleY = 1f;
            if (videoRatio > viewRatio) {
                scaleX = videoRatio / viewRatio;
            } else {
                scaleY = viewRatio / videoRatio;
            }
            Matrix m = new Matrix();
            m.setScale(scaleX, scaleY, viewW / 2f, viewH / 2f);
            view.setTransform(m);
        }

        void releasePlayer() {
            prepared = false;
            hasRenderedFirstFrame = false;
            MediaPlayer mp = player;
            player = null;
            if (mp != null) {
                try {
                    mp.setSurface(null);
                } catch (Exception ignored) {
                }
                try {
                    mp.stop();
                } catch (Exception ignored) {
                }
                try {
                    mp.release();
                } catch (Exception ignored) {
                }
            }
        }

        void releaseSurface() {
            Surface s = surface;
            surface = null;
            if (s != null) {
                try {
                    s.release();
                } catch (Exception ignored) {
                }
            }
        }

        void releaseAll() {
            view.animate().cancel();
            releasePlayer();
            releaseSurface();
        }
    }
}
