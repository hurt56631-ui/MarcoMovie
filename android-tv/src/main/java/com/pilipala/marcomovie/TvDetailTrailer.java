package com.pilipala.marcomovie;

import android.graphics.Matrix;
import android.net.Uri;
import android.view.TextureView;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.ExoPlayer;
import org.json.JSONArray;
import org.json.JSONObject;

/** A short-lived, direct official trailer behind the unchanged detail artwork scrim. */
final class TvDetailTrailer {
    private static final long START_DELAY_MS = 2500L;
    private static final long BUFFER_TIMEOUT_MS = 12000L;
    private final MainActivity host;
    private final FrameLayout root;
    private final ImmersivePoster.Backdrop backdrop;
    private final boolean enabled;
    private boolean finished;
    private boolean offered;
    private TextureView texture;
    private ExoPlayer player;
    private Runnable pendingStart;
    private Runnable timeout;
    private VideoSize videoSize;
    private boolean firstFrame;
    private PlaybackStateListener playbackStateListener;

    interface PlaybackStateListener {
        void onChanged(boolean available, boolean playing);
    }

    void setPlaybackStateListener(PlaybackStateListener listener) {
        playbackStateListener = listener;
    }

    private void notifyPlaybackState() {
        if (playbackStateListener != null) {
            playbackStateListener.onChanged(
                    firstFrame && player != null, firstFrame && player != null && player.isPlaying());
        }
    }

    void togglePlayback() {
        if (player == null || !firstFrame) return;
        if (player.getPlayWhenReady()) player.pause();
        else if (canPlay()) player.play();
    }

    private final ViewTreeObserver.OnWindowFocusChangeListener windowFocus =
            focused -> {
                if (!focused && (player != null || pendingStart != null)) stop();
            };

    TvDetailTrailer(
            MainActivity host,
            FrameLayout root,
            ImmersivePoster.Backdrop backdrop,
            boolean enabled) {
        this.host = host;
        this.root = root;
        this.backdrop = backdrop;
        this.enabled = enabled;
        if (!enabled) return;
        root.addOnAttachStateChangeListener(
                new View.OnAttachStateChangeListener() {
                    @Override
                    public void onViewAttachedToWindow(View v) {
                        v.getViewTreeObserver().addOnWindowFocusChangeListener(windowFocus);
                    }

                    @Override
                    public void onViewDetachedFromWindow(View v) {
                        ViewTreeObserver observer = v.getViewTreeObserver();
                        if (observer.isAlive()) {
                            observer.removeOnWindowFocusChangeListener(windowFocus);
                        }
                        stop();
                    }
                });
        if (root.isAttachedToWindow()) {
            root.getViewTreeObserver().addOnWindowFocusChangeListener(windowFocus);
        }
    }

    /**
     * Only accept a direct HTTPS media URL from the subject's explicit trailer metadata.
     * Page links and external embedded players intentionally do not qualify.
     */
    static String readOfficialTrailerUrl(JSONObject subject) {
        if (subject == null) return "";
        JSONArray trailers = subject.optJSONArray("trailers");
        if (trailers != null) {
            for (int i = 0; i < trailers.length(); i++) {
                String url = directUrl(trailers.optJSONObject(i));
                if (!url.isEmpty()) return url;
            }
        }
        return directUrl(subject.optJSONObject("trailer"));
    }

    private static String directUrl(JSONObject entry) {
        if (entry == null) return "";
        return validDirectUrl(entry.optString("video_url", ""));
    }

    static String validDirectUrl(String value) {
        if (value == null || value.trim().isEmpty()) return "";
        String clean = value.trim();
        try {
            Uri uri = Uri.parse(clean);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || uri.getUserInfo() != null) return "";
            String path = uri.getPath();
            if (path == null) return "";
            String lower = path.toLowerCase(java.util.Locale.ROOT);
            if (!lower.endsWith(".mp4") && !lower.endsWith(".m3u8")
                    && !lower.endsWith(".webm")) return "";
            return clean;
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    void offer(String candidate) {
        String url = validDirectUrl(candidate);
        if (!enabled || finished || offered || url.isEmpty() || host.privateMode) return;
        offered = true;
        pendingStart =
                () -> {
                    pendingStart = null;
                    if (!canPlay()) {
                        stop();
                        return;
                    }
                    start(url);
                };
        root.postDelayed(pendingStart, START_DELAY_MS);
    }

    void onScroll(int scrollY) {
        if (scrollY > host.dp(24)) stop();
    }

    private boolean canPlay() {
        return enabled && !finished && !host.isFinishing() && !host.privateMode
                && root.isAttachedToWindow() && root.isShown() && root.hasWindowFocus()
                && root.getWindowVisibility() == View.VISIBLE
                && (host.current == null || !host.current.player);
    }

    private void start(String url) {
        try {
            texture = new TextureView(host);
            texture.setTag("detail-trailer");
            texture.setFocusable(false);
            texture.setClickable(false);
            texture.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            root.addView(texture, 0, new FrameLayout.LayoutParams(-1, -1));
            texture.addOnLayoutChangeListener(
                    (v, l, t, r, b, ol, ot, orr, ob) -> applyFraming());
            player = new ExoPlayer.Builder(host).build();
            final ExoPlayer playing = player;
            playing.setVideoTextureView(texture);
            playing.setAudioAttributes(
                    new AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                            .build(),
                    true);
            playing.setVolume(1f);
            playing.addListener(
                    new Player.Listener() {
                        @Override
                        public void onVideoSizeChanged(VideoSize size) {
                            if (player != playing) return;
                            videoSize = size;
                            applyFraming();
                        }

                        @Override
                        public void onRenderedFirstFrame() {
                            if (player != playing) return;
                            if (!canPlay()) {
                                stop();
                                return;
                            }
                            if (timeout != null) root.removeCallbacks(timeout);
                            timeout = null;
                            applyFraming();
                            backdrop.setTrailerVisible(true);
                            firstFrame = true;
                            notifyPlaybackState();
                        }

                        @Override
                        public void onIsPlayingChanged(boolean isPlaying) {
                            if (player == playing && firstFrame) notifyPlaybackState();
                        }

                        @Override
                        public void onPlaybackStateChanged(int state) {
                            if (player == playing && state == Player.STATE_ENDED) stop();
                        }

                        @Override
                        public void onPlayerError(PlaybackException error) {
                            if (player == playing) stop();
                        }
                    });
            timeout = this::stop;
            root.postDelayed(timeout, BUFFER_TIMEOUT_MS);
            playing.setMediaItem(MediaItem.fromUri(url));
            playing.prepare();
            playing.play();
        } catch (RuntimeException ignored) {
            stop();
        }
    }

    /** Match ImmersivePoster.Backdrop's widescreen, proportional cover framing. */
    private void applyFraming() {
        if (texture == null || videoSize == null) return;
        int w = texture.getWidth();
        int h = texture.getHeight();
        float vw = videoSize.width * Math.max(0.01f, videoSize.pixelWidthHeightRatio);
        float vh = videoSize.height;
        if (w <= 0 || h <= 0 || vw <= 0 || vh <= 0) return;
        float heroHeight = h * 0.88f;
        float scale = Math.max(w / vw, heroHeight / vh);
        float dw = vw * scale;
        float dh = vh * scale;
        Matrix matrix = new Matrix();
        matrix.setScale(dw / w, dh / h);
        matrix.postTranslate((w - dw) * 0.5f, (heroHeight - dh) * 0.22f);
        texture.setTransform(matrix);
    }

    void stop() {
        finished = true;
        if (pendingStart != null) root.removeCallbacks(pendingStart);
        if (timeout != null) root.removeCallbacks(timeout);
        pendingStart = null;
        timeout = null;
        backdrop.setTrailerVisible(false);
        ExoPlayer old = player;
        player = null;
        boolean hadFrame = firstFrame;
        firstFrame = false;
        if (hadFrame) notifyPlaybackState();
        if (old != null) {
            try {
                old.release();
            } catch (RuntimeException ignored) {
                // Static artwork remains the safe fallback.
            }
        }
        if (texture != null) root.removeView(texture);
        texture = null;
        videoSize = null;
    }
}
