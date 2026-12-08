package com.pilipala.marcomovie;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Local-only, current-player subtitle upload. QR links do not grant remote playback control. */
final class SubtitlePush {
    static final String LABEL_PREFIX = "手机推送字幕（临时）";
    private static final ScheduledThreadPoolExecutor IO =
            new ScheduledThreadPoolExecutor(1, task -> {
                Thread t = new Thread(task, "temporary-subtitles");
                t.setDaemon(true);
                return t;
            });
    private static boolean startupCleaned;
    private final MainActivity a;
    private Receiver active;
    private int serial;
    private boolean starting;

    SubtitlePush(MainActivity activity) {
        a = activity;
    }

    static boolean isTemporaryLabel(String label) {
        return label != null && label.contains(LABEL_PREFIX);
    }

    private File root() {
        return new File(a.getApplicationContext().getCacheDir(), "cast-subtitles");
    }

    private static void cleanOnce(File root) {
        // Only the single IO executor calls this. Never clean a later activity's live sessions.
        if (startupCleaned) return;
        startupCleaned = true;
        try {
            TemporarySubtitleSession.cleanAfterCrash(root);
        } catch (IOException error) {
            AppLog.w("SubtitlePush", "Temporary subtitle cleanup failed", error);
        }
    }

    void cleanOnStartup() {
        IO.execute(() -> cleanOnce(root()));
    }

    private boolean isCurrent(MoviePlayer player, int id) {
        return a.player == player && a.playbackSessionId == id && a.prepared
                && !a.privateMode && !a.isFinishing() && !a.isDestroyed() && !a.isLive();
    }

    void open(PlaybackControls owner) {
        if (!a.isTvDevice() || a.privateMode) {
            a.toast("当前模式不支持局域网字幕推送");
            return;
        }
        if (a.player == null || !a.prepared || a.isLive()) {
            a.toast("请先播放一部影片");
            return;
        }
        CastService service = a.castService;
        if (service == null || service.closed || service.webCastUrl().isEmpty()) {
            a.syncCastService();
            a.toast("请确认电视和手机在同一局域网，并在设置开启投屏接收后重试");
            return;
        }
        if (active != null && active.valid && isCurrent(active.player, active.id)) {
            active.bind(service);
            showQr(owner, active);
            return;
        }
        if (starting) {
            a.toast("正在准备字幕接收…");
            return;
        }
        if (active != null) retire();
        starting = true;
        int request = ++serial;
        int id = a.playbackSessionId;
        MoviePlayer player = a.player;
        IO.execute(() -> {
            try {
                File root = root();
                cleanOnce(root);
                Receiver receiver = new Receiver(a, player, id, new TemporarySubtitleSession(root));
                boolean posted = a.ui.post(() -> {
                    if (request != serial) {
                        receiver.closeUnused();
                        return;
                    }
                    starting = false;
                    if (!isCurrent(player, id) || a.castService != service || service.closed
                            || a.playbackControls != owner) {
                        receiver.closeUnused();
                        return;
                    }
                    active = receiver;
                    receiver.bind(service);
                    showQr(owner, receiver);
                });
                if (!posted) receiver.closeUnused();
            } catch (Exception error) {
                AppLog.w("SubtitlePush", "Unable to prepare subtitle receiver", error);
                a.ui.post(() -> {
                    if (request == serial) {
                        starting = false;
                        if (isCurrent(player, id)) a.toast("无法启动字幕接收");
                    }
                });
            }
        });
    }

    private void showQr(PlaybackControls owner, Receiver receiver) {
        if (a.playbackControls != owner || !isCurrent(receiver.player, receiver.id)) return;
        CastService service = receiver.service;
        if (service == null || service.closed) return;
        String castUrl = service.webCastUrl();
        if (castUrl.isEmpty()) return;
        String url = castUrl.substring(0, castUrl.length() - service.webCastPath.length()) + receiver.path;
        LinearLayout box = a.vertical();
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        try {
            int size = Math.min(512, Math.max(180, a.dp(176)));
            BitMatrix matrix = new QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, size, size);
            int[] pixels = new int[size * size];
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) {
                    pixels[y * size + x] = matrix.get(x, y) ? Color.BLACK : Color.WHITE;
                }
            }
            ImageView image = new ImageView(a);
            image.setContentDescription("手机推送字幕二维码");
            image.setImageBitmap(Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888));
            image.setPadding(a.dp(6), a.dp(6), a.dp(6), a.dp(6));
            image.setBackgroundColor(Color.WHITE);
            box.addView(image, new LinearLayout.LayoutParams(size + a.dp(12), size + a.dp(12)));
            a.gap(box, 12);
        } catch (Exception error) {
            box.addView(a.text("无法生成二维码，请在手机浏览器输入下面的地址。", 14, MainActivity.WHITE));
        }
        TextView help = a.text("同一 Wi-Fi：扫码上传 UTF-8 字幕或粘贴完整 SRT 文本。\n"
                + "退出影片或换集后自动清理，最多 8 次，每次 2 MiB。"
                + (receiver.player instanceof SystemPlayer ? "\n当前系统内核只支持 SRT。" : ""),
                14, MainActivity.WHITE);
        help.setGravity(Gravity.CENTER);
        box.addView(help);
        TextView address = a.text(url, 10, MainActivity.MUTED);
        address.setGravity(Gravity.CENTER);
        box.addView(address);
        if (owner.activeDialog != null) owner.activeDialog.dismiss();
        AppDialog dialog = new AppDialog.Builder(a)
                .setTitle("手机推送字幕")
                .setView(box)
                .setPositiveButton("关闭", null)
                .show();
        owner.activeDialog = dialog;
        owner.dialogOpen = true;
        dialog.setOnDismissListener(d -> {
            if (owner.activeDialog == dialog) {
                owner.activeDialog = null;
                owner.dialogOpen = false;
                a.scheduleHide();
            }
        });
    }

    /** Main thread: reject future requests without waiting for upload disk I/O. */
    Receiver retire() {
        serial++;
        starting = false;
        Receiver previous = active;
        active = null;
        if (a.playbackControls != null) a.playbackControls.clearPushedSubtitle();
        if (previous != null) previous.detach();
        return previous;
    }

    static final class Receiver {
        final MainActivity activity;
        final MoviePlayer player;
        final int id;
        final TemporarySubtitleSession session;
        final String token;
        final String path;
        volatile boolean valid = true;
        volatile CastService service;

        Receiver(MainActivity activity, MoviePlayer player, int id, TemporarySubtitleSession session) {
            this.activity = activity;
            this.player = player;
            this.id = id;
            this.session = session;
            token = session.uploadToken();
            path = "/subtitle/" + token;
        }

        void bind(CastService next) {
            CastService old = service;
            if (old != null && old != next && old.subtitleReceiver == this) old.subtitleReceiver = null;
            service = next;
            next.subtitleReceiver = this;
        }

        boolean accepts(CastService source, String request) {
            return valid && !source.closed && service == source && source.subtitleReceiver == this
                    && (path.equals(request) || (path + "/upload").equals(request));
        }

        void receive(CastService source, byte[] body) throws IOException {
            if (!accepts(source, path)) throw new SecurityException("Subtitle session expired");
            File file;
            try {
                file = session.receive(token, body);
            } catch (IllegalStateException closed) {
                throw new SecurityException("Subtitle session expired");
            }
            if (!accepts(source, path)) throw new SecurityException("Subtitle session expired");
            if (player instanceof SystemPlayer && !file.getName().endsWith(".srt")) {
                throw new IOException("System player supports SRT only");
            }
            String label = LABEL_PREFIX + " " + file.getName().substring(6, 14);
            if (!activity.ui.post(() -> attach(source, file, label))) {
                throw new IOException("Player unavailable");
            }
        }

        private void attach(CastService source, File file, String label) {
            if (!accepts(source, path) || activity.subtitlePush.active != this
                    || !activity.subtitlePush.isCurrent(player, id)
                    || activity.playbackControls == null) return;
            PlaybackControls controls = activity.playbackControls;
            controls.preparePushedSubtitle(label);
            try {
                player.addExternalSubtitle(
                        Uri.fromFile(file), label, MediaOptions.subtitleMime(file.getName(), ""));
                activity.toast("字幕已接收，正在加载；如未自动显示，请在字幕菜单选择");
            } catch (Exception error) {
                controls.clearPushedSubtitle();
                AppLog.w("SubtitlePush", "Unable to attach temporary subtitle", error);
                activity.toast("字幕加载失败，请检查播放器与字幕格式");
            }
        }

        void detach() {
            valid = false;
            CastService old = service;
            service = null;
            if (old != null && old.subtitleReceiver == this) old.subtitleReceiver = null;
        }

        void closeUnused() {
            detach();
            IO.execute(() -> closeWhenReleased(null, 0));
        }

        void cleanupAfterRelease() {
            Future<?> future = player instanceof MpvPlayer
                    ? ((MpvPlayer) player).temporarySubtitleReleaseFuture() : null;
            IO.execute(() -> closeWhenReleased(future, 0));
        }

        private void closeWhenReleased(Future<?> future, int attempts) {
            if (future != null && !future.isDone()) {
                // A hung native destroy must not retain a worker or race a subtitle read.
                // After 60 seconds defer the private leftovers to the next process startup.
                if (attempts < 60) {
                    IO.schedule(() -> closeWhenReleased(future, attempts + 1), 1, TimeUnit.SECONDS);
                }
                return;
            }
            try {
                session.close();
            } catch (IOException error) {
                AppLog.w("SubtitlePush", "Unable to remove temporary subtitle files", error);
            }
        }
    }

    static String phonePage() {
        return "<!doctype html><html lang='zh'><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<title>手机推送字幕</title><style>"
                + "body{font:16px system-ui,sans-serif;background:#14161b;color:#eee;margin:0;padding:24px}"
                + "main{max-width:560px;margin:auto}label,p{display:block;line-height:1.6}"
                + "input,textarea,button{box-sizing:border-box;width:100%;font:inherit;margin:8px 0 16px}"
                + "textarea{min-height:180px;padding:12px;border:1px solid #666;border-radius:10px;"
                + "background:#242830;color:#fff}button{padding:14px;border:0;border-radius:10px;"
                + "background:#e9edf4;color:#14161b;font-weight:600}button:disabled{opacity:.6}"
                + "#status{white-space:pre-wrap}</style></head><body><main>"
                + "<h1>推送字幕 / Subtitle</h1><p>选择 UTF-8 的 SRT、VTT 或 ASS 文件，"
                + "或者粘贴 AI 翻译后的完整字幕（保留时间轴）。仅发到当前电视，不会上传云端。</p>"
                + "<label>选择字幕文件<input id='file' type='file' accept='.srt,.vtt,.ass,.ssa,text/*'></label>"
                + "<button id='sendFile'>发送文件 / Send file</button>"
                + "<label>或粘贴完整字幕文本<textarea id='text' placeholder='1&#10;"
                + "00:00:01,000 --&gt; 00:00:03,000&#10;မင်္ဂလာပါ'></textarea></label>"
                + "<button id='sendText'>发送文本 / Send text</button>"
                + "<p id='status' role='status'></p><p>上限 2 MiB。换集或退出影片后链接失效。</p>"
                + "<script>const file=document.getElementById('file'),txt=document.getElementById('text'),"
                + "status=document.getElementById('status'),a=document.getElementById('sendFile'),"
                + "b=document.getElementById('sendText');async function send(data){"
                + "if(!data||!data.size||data.size>2097152){status.textContent='请选择非空且不超过 2 MiB 的字幕';return;}"
                + "a.disabled=b.disabled=true;status.textContent='正在发送…';try{"
                + "const r=await fetch(location.pathname+'/upload',{method:'POST',"
                + "headers:{'Content-Type':'application/octet-stream'},body:data});"
                + "status.textContent=await r.text();}catch(e){status.textContent='连接失败，请重新扫码';}"
                + "finally{a.disabled=b.disabled=false;}}"
                + "a.onclick=()=>send(file.files[0]);b.onclick=()=>send(new Blob([txt.value],"
                + "{type:'application/octet-stream'}));</script></main></body></html>";
    }
}
