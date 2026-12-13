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
 * 硬件解码循环播放 Muse 480x480 24fps MP4/WebM 动态头像的圆角磁贴视图：
 * - 底层垫静态 WebP/PNG 兜底图（首帧解码前或状态切换时零黑屏闪烁）；
 * - 顶层 TextureView + MediaPlayer 静音循环硬解，不抢音频焦点，GPU 合成极低 CPU 开销；
 * - 支持状态变化（idle / working / making_something）时原地无缝切换视频文件，无需重建左侧栏；
 * - 窗口不可见时自动暂停、销毁时自动释放 MediaPlayer 句柄。
 */
final class MuseVideoAvatarView extends FrameLayout implements TextureView.SurfaceTextureListener {

    private final ImageView fallbackImage;
    private final TextureView textureView;
    private String videoPath;
    private MediaPlayer mediaPlayer;
    private Surface surface;
    private int videoWidth;
    private int videoHeight;
    private boolean windowVisible = true;

    MuseVideoAvatarView(Context context, int sizePx, String videoPath, Bitmap fallbackBitmap) {
        super(context);
        this.videoPath = videoPath;

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(sizePx * 0.275f);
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

        textureView = new TextureView(context);
        textureView.setOpaque(false);
        textureView.setAlpha(0f); // 首帧渲染前保持透明，露出静态兜底图防黑屏
        textureView.setSurfaceTextureListener(this);
        addView(textureView, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** 原地切换视频源（如 idle.mp4 -> working.mp4），避免整栏重绘与黑屏闪烁。 */
    void switchVideo(String newVideoPath, Bitmap newFallback) {
        if (newFallback != null && !newFallback.isRecycled()) {
            fallbackImage.setImageBitmap(newFallback);
        }
        if (newVideoPath == null || newVideoPath.isEmpty()) return;
        if (newVideoPath.equals(videoPath) && mediaPlayer != null) return;
        videoPath = newVideoPath;
        if (surface != null) {
            startPlayback();
        }
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
        releaseSurface();
        surface = new Surface(st);
        startPlayback();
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

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = (visibility == View.VISIBLE);
        if (mediaPlayer == null) return;
        try {
            if (windowVisible) {
                if (!mediaPlayer.isPlaying()) mediaPlayer.start();
            } else {
                if (mediaPlayer.isPlaying()) mediaPlayer.pause();
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        releasePlayer();
        releaseSurface();
        super.onDetachedFromWindow();
    }

    private void startPlayback() {
        releasePlayer();
        if (surface == null || videoPath == null || videoPath.isEmpty()) return;
        File f = new File(videoPath);
        if (!f.exists() || f.length() <= 0) return;

        MediaPlayer mp = new MediaPlayer();
        try {
            mp.setSurface(surface);
            mp.setDataSource(videoPath);
            mp.setLooping(true);
            mp.setVolume(0f, 0f);
            mp.setOnVideoSizeChangedListener((player, w, h) -> {
                videoWidth = w;
                videoHeight = h;
                applyCenterCropTransform(textureView.getWidth(), textureView.getHeight());
            });
            mp.setOnInfoListener((player, what, extra) -> {
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    textureView.setAlpha(1f);
                }
                return false;
            });
            mp.setOnPreparedListener(player -> {
                if (player != mediaPlayer) return;
                videoWidth = player.getVideoWidth();
                videoHeight = player.getVideoHeight();
                applyCenterCropTransform(textureView.getWidth(), textureView.getHeight());
                if (windowVisible) {
                    try {
                        player.start();
                    } catch (Exception ignored) {
                    }
                }
            });
            mp.setOnErrorListener((player, what, extra) -> {
                textureView.setAlpha(0f);
                releasePlayer();
                return true;
            });
            mediaPlayer = mp;
            mp.prepareAsync();
        } catch (Exception e) {
            try {
                mp.release();
            } catch (Exception ignored) {
            }
            textureView.setAlpha(0f);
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
        textureView.setTransform(m);
    }

    private void releasePlayer() {
        MediaPlayer mp = mediaPlayer;
        mediaPlayer = null;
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

    private void releaseSurface() {
        Surface s = surface;
        surface = null;
        if (s != null) {
            try {
                s.release();
            } catch (Exception ignored) {
            }
        }
    }
}
