package com.pilipala.marcomovie;

import android.graphics.Matrix;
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
import java.net.URI;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.json.JSONArray;
import org.json.JSONObject;

/** Optional automatic trailer on the fixed home hero only; never owns a focusable control. */
final class TvHomeTrailer {
    static final long DWELL_MS = 2000L;
    private static final long FIRST_FRAME_TIMEOUT_MS = 18000L;
    private static final long MAX_PLAY_MS = 120000L;
    private static final ExecutorService IO =
            Executors.newSingleThreadExecutor(
                    task -> {
                        Thread t = new Thread(task, "home-trailer-metadata");
                        t.setDaemon(true);
                        return t;
                    });

    interface Eligibility {
        boolean allowed();
    }

    interface FrameListener {
        void onVisible(boolean visible, Cms.Video item);
    }

    private final MainActivity host;
    private final FrameLayout stage;
    private final View still;
    private final Eligibility eligibility;
    private final FrameListener frames;
    private Cms.Video item;
    private int generation;
    private boolean disposed;
    private boolean attempted;
    private boolean firstFrameVisible;
    private Runnable pending;
    private Runnable timeout;
    private Future<?> lookup;
    private TextureView texture;
    private ExoPlayer player;
    private VideoSize videoSize;

    private final ViewTreeObserver.OnWindowFocusChangeListener windowFocus =
            focused -> {
                if (!focused) stop();
            };

    private final View.OnAttachStateChangeListener attachment =
            new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                    watchWindow();
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    unwatchWindow();
                    stop();
                }
            };

    TvHomeTrailer(MainActivity host, FrameLayout stage, View still,
            Eligibility eligibility, FrameListener frames) {
        this.host = host;
        this.stage = stage;
        this.still = still;
        this.eligibility = eligibility;
        this.frames = frames;
        stage.addOnAttachStateChangeListener(attachment);
        if (stage.isAttachedToWindow()) watchWindow();
    }

    private void watchWindow() {
        ViewTreeObserver observer = stage.getViewTreeObserver();
        if (observer.isAlive()) {
            observer.removeOnWindowFocusChangeListener(windowFocus);
            observer.addOnWindowFocusChangeListener(windowFocus);
        }
    }

    private void unwatchWindow() {
        ViewTreeObserver observer = stage.getViewTreeObserver();
        if (observer.isAlive()) observer.removeOnWindowFocusChangeListener(windowFocus);
    }

    boolean busy() {
        return pending != null || lookup != null || player != null;
    }

    static boolean sameSelection(String current, String next) {
        return current != null && !current.isEmpty() && current.equals(next);
    }

    void offer(Cms.Video next) {
        String previousId = ImmersivePoster.extractDirectDoubanId(item);
        String nextId = ImmersivePoster.extractDirectDoubanId(next);
        if (sameSelection(previousId, nextId)) {
            item = next;
            resume();
            return;
        }
        stop();
        item = next;
        attempted = false;
        resume();
    }

    void onNavigationInput() {
        // Includes suppressed hardware key repeats: the delay is always trailing-edge.
        if (busy()) stop();
        resume();
    }

    void resume() {
        if (disposed || busy() || attempted || item == null || host.privateMode || host.reduced
                || !host.prefs.getBoolean(Prefs.TV_HOME_TRAILER, true)) return;
        final String id = ImmersivePoster.extractDirectDoubanId(item);
        if (id.isEmpty()) return;
        final int token = ++generation;
        pending =
                () -> {
                    pending = null;
                    if (!canPlay(token)) return;
                    if (host.isRecentlyInteracting(DWELL_MS)) {
                        resume();
                        return;
                    }
                    beginLookup(id, token);
                };
        host.ui.postDelayed(pending, DWELL_MS);
    }

    private boolean canPlay(int token) {
        return !disposed
                && token == generation
                && !host.isFinishing()
                && !host.isDestroyed()
                && !host.privateMode
                && !host.reduced
                && host.prefs.getBoolean(Prefs.TV_HOME_TRAILER, true)
                && host.player == null
                && stage.isAttachedToWindow()
                && stage.isShown()
                && stage.hasWindowFocus()
                && stage.getWindowVisibility() == View.VISIBLE
                && eligibility.allowed();
    }

    private void beginLookup(String id, int token) {
        attempted = true;
        timeout = this::stop;
        host.ui.postDelayed(timeout, FIRST_FRAME_TIMEOUT_MS);
        try {
            lookup =
                    RequestScope.submit(
                            IO,
                            () -> {
                                String url = "";
                                for (String kind : new String[] {"movie", "tv"}) {
                                    try {
                                        RequestScope.checkCurrent();
                                        String json =
                                                ImmersivePoster.fetchDoubanRexxarJson(
                                                        kind, id, 3000);
                                        if (json == null) continue;
                                        JSONObject subject = new JSONObject(json);
                                        url = readTrailerUrl(subject, id);
                                        if (!url.isEmpty()) break;
                                        if (id.equals(subject.optString("id", ""))) break;
                                    } catch (Exception ignored) {
                                        if (Thread.currentThread().isInterrupted()) break;
                                    }
                                }
                                final String resolved = url;
                                host.ui.post(
                                        () -> {
                                            if (token != generation) return;
                                            lookup = null;
                                            if (!canPlay(token) || resolved.isEmpty()) {
                                                stop();
                                                return;
                                            }
                                            start(resolved, token);
                                        });
                            });
        } catch (RuntimeException ignored) {
            stop();
        }
    }

    static String readTrailerUrl(JSONObject subject, String id) {
        if (subject == null || id == null || !id.equals(subject.optString("id", ""))) return "";
        JSONArray entries = subject.optJSONArray("trailers");
        if (entries != null) {
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.optJSONObject(i);
                String url = entry == null ? "" : validDirectUrl(entry.optString("video_url", ""));
                if (!url.isEmpty()) return url;
            }
        }
        JSONObject single = subject.optJSONObject("trailer");
        return single == null ? "" : validDirectUrl(single.optString("video_url", ""));
    }

    static String validDirectUrl(String value) {
        if (value == null || value.trim().isEmpty()) return "";
        try {
            URI uri = URI.create(value.trim());
            String name = uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme())
                    || name == null
                    || uri.getUserInfo() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443)
                    || uri.getPath() == null) return "";
            String domain = name.toLowerCase(Locale.ROOT);
            if (!domain.endsWith(".doubanio.com") && !domain.endsWith(".douban.com")) return "";
            String path = uri.getPath().toLowerCase(Locale.ROOT);
            if (!path.endsWith(".mp4") && !path.endsWith(".m3u8") && !path.endsWith(".webm"))
                return "";
            return value.trim();
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    private void start(String url, int token) {
        if (!canPlay(token)) {
            stop();
            return;
        }
        try {
            TextureView video = new TextureView(host);
            texture = video;
            video.setTag("home-hero-trailer");
            video.setFocusable(false);
            video.setClickable(false);
            video.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            video.setAlpha(0f);
            stage.addView(
                    video,
                    Math.max(0, stage.indexOfChild(still) + 1),
                    new FrameLayout.LayoutParams(-1, -1));
            video.addOnLayoutChangeListener(
                    (v, l, t, r, b, ol, ot, or, ob) -> applyFraming());
            ExoPlayer playing = new ExoPlayer.Builder(host).build();
            player = playing;
            playing.setVideoTextureView(video);
            playing.setRepeatMode(Player.REPEAT_MODE_OFF);
            final boolean sound = host.prefs.getBoolean(Prefs.TV_HOME_TRAILER_SOUND, true);
            playing.setAudioAttributes(
                    new AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                            .build(),
                    sound);
            // Do not play sound before the first frame is visible.
            playing.setVolume(0f);
            playing.setTrackSelectionParameters(
                    playing.getTrackSelectionParameters()
                            .buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !sound)
                            .setMaxVideoSize(1280, 720)
                            .build());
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
                            if (player != playing || firstFrameVisible) return;
                            if (!canPlay(token)) {
                                stop();
                                return;
                            }
                            applyFraming();
                            video.setAlpha(1f);
                            firstFrameVisible = true;
                            frames.onVisible(true, item);
                            // Give the revealed TextureView a render opportunity before audio.
                            video.postOnAnimation(
                                    () -> video.postOnAnimation(
                                            () -> {
                                                if (player != playing || token != generation) return;
                                                if (!canPlay(token)) {
                                                    stop();
                                                    return;
                                                }
                                                playing.setVolume(sound ? 1f : 0f);
                                            }));
                            if (timeout != null) host.ui.removeCallbacks(timeout);
                            timeout = TvHomeTrailer.this::stop;
                            host.ui.postDelayed(timeout, MAX_PLAY_MS);
                        }

                        @Override
                        public void onPlaybackStateChanged(int state) {
                            if (player == playing && state == Player.STATE_ENDED) stop();
                        }

                        @Override
                        public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                            if (player == playing && !playWhenReady
                                    && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) {
                                stop();
                            }
                        }

                        @Override
                        public void onPlayerError(PlaybackException error) {
                            if (player == playing) stop();
                        }
                    });
            playing.setMediaItem(MediaItem.fromUri(url));
            playing.prepare();
            playing.play();
        } catch (RuntimeException ignored) {
            stop();
        }
    }

    private void applyFraming() {
        if (texture == null || videoSize == null) return;
        int w = texture.getWidth();
        int h = texture.getHeight();
        float vw = videoSize.width * Math.max(0.01f, videoSize.pixelWidthHeightRatio);
        float vh = videoSize.height;
        if (w <= 0 || h <= 0 || vw <= 0 || vh <= 0) return;
        float scale = Math.max(w / vw, h / vh);
        float dw = vw * scale;
        float dh = vh * scale;
        Matrix matrix = new Matrix();
        matrix.setScale(dw / w, dh / h);
        matrix.postTranslate((w - dw) * 0.5f, (h - dh) * 0.5f);
        texture.setTransform(matrix);
    }

    void stop() {
        generation++;
        if (pending != null) host.ui.removeCallbacks(pending);
        if (timeout != null) host.ui.removeCallbacks(timeout);
        if (lookup != null) lookup.cancel(true);
        pending = null;
        timeout = null;
        lookup = null;
        ExoPlayer old = player;
        player = null;
        if (firstFrameVisible) {
            firstFrameVisible = false;
            frames.onVisible(false, item);
        }
        if (texture != null) {
            texture.setAlpha(0f);
        }
        if (old != null) {
            try {
                old.setVolume(0f);
                old.release();
            } catch (RuntimeException ignored) {
                // The static artwork is always available underneath.
            }
        }
        if (texture != null) stage.removeView(texture);
        texture = null;
        videoSize = null;
    }

    void dispose() {
        disposed = true;
        stage.removeOnAttachStateChangeListener(attachment);
        unwatchWindow();
        stop();
        item = null;
    }
}
