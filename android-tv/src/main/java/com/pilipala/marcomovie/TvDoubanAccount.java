package com.pilipala.marcomovie;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * Read-only Douban account tools. API routes informed by ForwardWidgets (Apache-2.0):
 * https://github.com/huangxd-/ForwardWidgets/blob/main/widgets/douban.js
 *
 * Read-only account access uses the viewer's explicit consent in a Douban-owned webpage
 * or an optional local session import. This is not an OAuth integration.
 * No session is exported to the plugin engine, cloud-sync preferences or logs.
 */
final class TvDoubanAccount {
    private static final String BASE = "https://m.douban.com/rexxar/api/v2/";
    private static final String REFERER = "https://m.douban.com/movie";
    private static final String PREF_FILE = "douban_local_account";
    private static final String ACCOUNT = "account_encrypted";
    private static final String REVISION = "account_revision";
    private static final int PAGE = 20;
    private static final int MAX_BODY = 1024 * 1024;
    private static final ThreadPoolExecutor IO = new ThreadPoolExecutor(
            1, 1, 20, TimeUnit.SECONDS, new ArrayBlockingQueue<>(5), task -> {
                Thread thread = new Thread(task, "tv-douban-account");
                thread.setDaemon(true);
                return thread;
            });

    private TvDoubanAccount() {}

    private static SharedPreferences store(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE);
    }

    // Non-secret revision, changed atomically with the encrypted account. Home uses it
    // to invalidate even retained poster trees after a switch or logout.
    static long revision(Context context) {
        return store(context).getLong(REVISION, 0L);
    }

    static void watchRevision(Context context, SharedPreferences.OnSharedPreferenceChangeListener listener) {
        store(context).registerOnSharedPreferenceChangeListener(listener);
    }

    static void unwatchRevision(Context context, SharedPreferences.OnSharedPreferenceChangeListener listener) {
        store(context).unregisterOnSharedPreferenceChangeListener(listener);
    }

    static final class Suggestions {
        final List<Cms.Video> items;
        final boolean withSession;
        Suggestions(List<Cms.Video> items, boolean withSession) {
            this.items = items;
            this.withSession = withSession;
        }
    }

    /** Read on a worker, with a fixed host. Public fallback never carries account data. */
    static Suggestions homeSuggestions(Context context, boolean movie, int count) {
        String route = (movie ? "movie" : "tv") + "/suggestion?start=0&count="
                + Math.max(1, Math.min(20, count)) + "&new_struct=1&with_review=1";
        try {
            Account account = load(context);
            if (!account.session.isEmpty() && validSession(account.session)) {
                String token = ck(account.session);
                String privateRoute = route + (token.isEmpty() ? "" : "&ck=" + encode(token));
                TvDoubanDiscovery.Result result = TvDoubanDiscovery.parse(
                        read(privateRoute, account.session), movie);
                if (result.available && !result.items.isEmpty())
                    return new Suggestions(result.items, true);
            }
        } catch (Exception ignored) {
            // A missing/invalidated local key must not block the anonymous home feed.
        }
        if (Thread.currentThread().isInterrupted())
            return new Suggestions(new ArrayList<>(), false);
        TvDoubanDiscovery.Result publicResult = TvDoubanDiscovery.parse(
                TvCuratedHome.httpGet(BASE + route, REFERER), movie);
        return new Suggestions(publicResult.items, false);
    }

    private static final class Account {
        final String userId, session;
        Account(String userId, String session) {
            this.userId = userId;
            this.session = session;
        }
    }

    private static Account load(Context context) throws Exception {
        String encrypted = store(context).getString(ACCOUNT, "");
        if (encrypted == null || encrypted.isEmpty()) return new Account("", "");
        JSONObject data = new JSONObject(SecureStorage.decrypt(encrypted));
        return new Account(data.optString("user_id", ""), data.optString("session", ""));
    }

    private static boolean validUser(String id) {
        return id != null && id.matches("[A-Za-z0-9_.-]{1,80}")
                && !".".equals(id) && !"..".equals(id);
    }

    private static boolean validSession(String session) {
        if (session == null || session.length() > 8192) return false;
        if (session.isEmpty()) return true;
        // Reject CR/LF, control characters and arbitrary header syntax.
        for (int i = 0; i < session.length(); i++) {
            char ch = session.charAt(i);
            if (ch < 32 || ch > 126) return false;
        }
        for (String field : session.split(";", -1)) {
            String pair = field.trim();
            if (pair.isEmpty()) continue;
            int equal = pair.indexOf('=');
            if (equal <= 0 || !pair.substring(0, equal).matches("[A-Za-z0-9_.-]+"))
                return false;
        }
        return session.contains("=");
    }

    private static String ck(String session) {
        for (String field : session.split(";")) {
            String pair = field.trim();
            if (pair.startsWith("ck=")) return pair.substring(3).trim();
        }
        return "";
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    static void open(MainActivity a) {
        if (!a.privateMode) a.open(new MainActivity.Screen(() -> show(a)), true);
    }

    private static void show(MainActivity a) {
        if (a.privateMode) return;
        a.renderPage("豆瓣账户", "只读 · 本地配置");
        a.paragraph(store(a).contains(ACCOUNT)
                ? "已保存本机配置。会话是否有效由豆瓣决定，未进行登录身份验证。"
                : "未配置账户。可以在豆瓣官方网页登录，也可填写用户 ID 浏览公开片单。");
        LinearLayout settings = a.row();
        TvFeaturedLists.addControl(a, settings, a.button("豆瓣网页登录", "primary", () -> TvDoubanWebLogin.open(a)));
        TvFeaturedLists.addControl(a, settings, a.button("手动配置", "douban-manual", () -> configure(a)));
        TvFeaturedLists.addControl(a, settings, a.button("清除本机配置", "douban-clear", () ->
                new AppDialog.Builder(a).setTitle("清除豆瓣本机配置？")
                        .setMessage("清除应用保存的用户 ID 与会话。网页登录状态请在豆瓣网页内退出，不修改网站账户。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("清除", (d, w) -> clear(a)).show()));
        a.body.addView(settings);
        a.gap(a.body, 14);
        a.body.addView(a.text("豆瓣我看", 18, MainActivity.WHITE));
        LinearLayout interests = a.row();
        TvFeaturedLists.addControl(a, interests, a.button("想看", "douban-mark", () -> openList(a, "mark", 0, true)));
        TvFeaturedLists.addControl(a, interests, a.button("在看", "douban-doing", () -> openList(a, "doing", 0, true)));
        TvFeaturedLists.addControl(a, interests, a.button("看过", "douban-done", () -> openList(a, "done", 0, true)));
        a.body.addView(interests);
        a.gap(a.body, 14);
        a.paragraph("电影和剧集推荐已移至首页。配置本人有效会话后，首页将请求猜你喜欢；无法读取时回退到普通推荐。");
        List<List<View>> rows = new ArrayList<>();
        TvOrderedFocus.tree(rows, settings);
        TvOrderedFocus.tree(rows, interests);
        TvOrderedFocus.wire(rows);
    }

    private static void configure(MainActivity a) {
        if (a.privateMode) return;
        LinearLayout form = a.vertical();
        form.setPadding(a.dp(14), a.dp(8), a.dp(14), a.dp(8));
        form.addView(a.text("仅填写本人账户信息。不要输入豆瓣密码。留空保留已保存值。", 14, MainActivity.MUTED));
        EditText user = new EditText(a);
        user.setSingleLine(true);
        user.setHint("用户 ID（可选）");
        user.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        user.setSaveEnabled(false);
        form.addView(user);
        EditText session = new EditText(a);
        session.setSingleLine(true);
        session.setHint("本人已有的会话 Cookie（可选）");
        session.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        session.setSaveEnabled(false);
        if (Build.VERSION.SDK_INT >= 26) {
            user.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            session.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        }
        form.addView(session);
        form.addView(a.text("会话仅加密保存在本机；不上传，不同步。修改用户 ID 时会清除未重新导入的旧会话。", 13, MainActivity.MUTED));
        AppDialog dialog = new AppDialog.Builder(a).setTitle("豆瓣本机配置")
                .setView(form).setNegativeButton("取消", (d, w) -> session.setText(""))
                .setPositiveButton("保存", (d, w) -> {
                    String id = user.getText().toString().trim();
                    String cookie = session.getText().toString().trim();
                    session.setText("");
                    if ((!id.isEmpty() && !validUser(id)) || !validSession(cookie)) {
                        a.toast("用户 ID 或会话格式无效，请重新配置");
                        return;
                    }
                    save(a, id, cookie);
                }).create();
        if (dialog.getWindow() != null)
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
    }

    private static void saved(MainActivity a, MainActivity.Screen screen, String message) {
        a.ui.post(() -> {
            if (!a.isFinishing() && !a.privateMode && a.current == screen) {
                a.toast(message);
                a.refresh();
            }
        });
    }

    /** Save only the session the user explicitly approved in our Douban WebView. */
    static void acceptWebLogin(MainActivity a, String session) {
        if (a.privateMode || !validSession(session) || session.isEmpty()) return;
        MainActivity.Screen screen = a.current;
        Context context = a.getApplicationContext();
        try {
            IO.execute(() -> {
                try {
                    // Do not carry the previous account's manual user ID into a new login.
                    JSONObject data = new JSONObject();
                    data.put("user_id", "");
                    data.put("session", session);
                    String encrypted = SecureStorage.encrypt(data.toString());
                    if (encrypted.isEmpty()) throw new IllegalStateException("Encryption unavailable");
                    store(context).edit().putString(ACCOUNT, encrypted)
                            .putLong(REVISION, revision(context) + 1L).apply();
                    saved(a, screen, "已保存网页登录会话，请在首页查看推荐");
                } catch (Exception ignored) {
                    saved(a, screen, "安全存储不可用，请重新登录或手动配置");
                }
            });
        } catch (RejectedExecutionException busy) {
            a.toast("请求繁忙，请稍后重试");
        }
    }

    private static void save(MainActivity a, String user, String session) {
        if (a.privateMode) return;
        MainActivity.Screen screen = a.current;
        Context context = a.getApplicationContext();
        try {
            IO.execute(() -> {
                try {
                    Account old = load(context);
                    String id = user.isEmpty() ? old.userId : user;
                    String value = session.isEmpty()
                            ? (id.equals(old.userId) ? old.session : "") : session;
                    if (id.isEmpty() && value.isEmpty()) {
                        saved(a, screen, "没有需要保存的配置");
                        return;
                    }
                    JSONObject data = new JSONObject();
                    data.put("user_id", id);
                    data.put("session", value);
                    // No plaintext fallback, even on devices without a working keystore.
                    String encrypted = SecureStorage.encrypt(data.toString());
                    if (encrypted.isEmpty())
                        throw new IllegalStateException("Unable to encrypt account");
                    // Publish the session and revision in one preference transaction; Android
                    // updates its in-memory snapshot immediately and persists asynchronously.
                    store(context).edit().putString(ACCOUNT, encrypted)
                            .putLong(REVISION, revision(context) + 1L).apply();
                    saved(a, screen, "本机配置已更新，尚未验证会话");
                } catch (Exception e) {
                    saved(a, screen, "安全存储不可用或旧密钥失效，请清除本机配置后重试");
                }
            });
        } catch (RejectedExecutionException busy) {
            a.toast("请求繁忙，请稍后重试");
        }
    }

    private static void clear(MainActivity a) {
        if (a.privateMode) return;
        MainActivity.Screen screen = a.current;
        Context context = a.getApplicationContext();
        try {
            IO.execute(() -> {
                store(context).edit().remove(ACCOUNT)
                        .putLong(REVISION, revision(context) + 1L).apply();
                saved(a, screen, "本机豆瓣配置已清除");
            });
        } catch (RejectedExecutionException busy) {
            a.toast("请求繁忙，请稍后重试");
        }
    }

    private static String title(String mode) {
        switch (mode) {
            case "mark": return "豆瓣想看";
            case "doing": return "豆瓣在看";
            case "done": return "豆瓣看过";
            case "tv": return "豆瓣剧集推荐";
            default: return "豆瓣电影推荐";
        }
    }

    private static boolean recommendation(String mode) {
        return "movie".equals(mode) || "tv".equals(mode);
    }

    private static String read(String route, String session) {
        HttpURLConnection conn = null;
        try {
            // Never forward a user session to a redirect target or a configurable third party.
            conn = (HttpURLConnection) new URL(BASE + route).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(3500);
            conn.setReadTimeout(3500);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Referer", REFERER);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 Chrome/91.0.4472.124 Safari/537.36");
            if (!session.isEmpty()) conn.setRequestProperty("Cookie", session);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (Thread.currentThread().isInterrupted() || out.size() + n > MAX_BODY) return null;
                    out.write(buf, 0, n);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void openList(MainActivity a, String mode, int page, boolean history) {
        if (a.privateMode) return;
        a.open(new MainActivity.Screen(() -> showList(a, mode, page)), history);
    }

    private static void showList(MainActivity a, String mode, int page) {
        a.renderPage(title(mode), "豆瓣 · 只读");
        final MainActivity.Screen screen = a.current;
        final int ticket = a.generation;
        final long started = SystemClock.uptimeMillis();
        TextView status = a.text("正在获取豆瓣数据…", 14, MainActivity.MUTED);
        a.body.addView(status);
        LinearLayout results = a.vertical();
        a.body.addView(results);
        Context context = a.getApplicationContext();
        try {
            Future<?> job = IO.submit(() -> {
                TvDoubanDiscovery.Result response = new TvDoubanDiscovery.Result(new ArrayList<>(), false, 0);
                String explanation = "";
                try {
                    Account account = load(context);
                    if (recommendation(mode)) {
                        String route = mode + "/suggestion?start=" + (page * PAGE)
                                + "&count=" + PAGE + "&new_struct=1&with_review=1";
                        String ck = ck(account.session);
                        if (!ck.isEmpty()) route += "&ck=" + encode(ck);
                        String raw = account.session.isEmpty()
                                ? TvCuratedHome.httpGet(BASE + route, REFERER)
                                : read(route, account.session);
                        response = TvDoubanDiscovery.parse(raw, !"tv".equals(mode));
                        explanation = account.session.isEmpty() ? "普通推荐"
                                : "已使用本机会话请求推荐（登录状态未经验证）";
                    } else if (validUser(account.userId)) {
                        String route = "user/" + encode(account.userId) + "/interests?status=" + mode
                                + "&start=" + (page * PAGE) + "&count=" + PAGE;
                        // The reference widget uses user ID only. Do not send a session to this route.
                        response = TvDoubanDiscovery.parse(TvCuratedHome.httpGet(BASE + route,
                                "https://m.douban.com/mine/movie"), true);
                        explanation = "公开片单";
                    } else {
                        explanation = "请返回账户页填写用户 ID";
                    }
                } catch (Exception ignored) {
                    explanation = "本机配置无法解密，请返回账户页清除或重新配置";
                }
                if (Thread.currentThread().isInterrupted()) return;
                final TvDoubanDiscovery.Result data = response;
                final String prefix = explanation;
                a.ui.post(() -> {
                    if (!TvFeaturedLists.active(a, screen, ticket, results)) return;
                    status.setText(prefix + " · " + (!data.available ? "暂未获取到数据"
                            : data.items.isEmpty() ? (data.received == 0 ? "暂无影片" : "接口返回缺少影片详情")
                            : "第 " + (page + 1) + " 页"));
                    LinearLayout footer = a.row();
                    if (page > 0) TvFeaturedLists.addControl(a, footer, a.button("上一页", "douban-account-prev",
                            () -> openList(a, mode, page - 1, false)));
                    if (!data.items.isEmpty() && data.received >= PAGE)
                        TvFeaturedLists.addControl(a, footer, a.button("下一页", "douban-account-next",
                                () -> openList(a, mode, page + 1, false)));
                    if (!data.available) TvFeaturedLists.addControl(a, footer, a.button("重试", "primary",
                            () -> openList(a, mode, page, false)));
                    TvFeaturedLists.addControl(a, footer, a.button("返回账户", "douban-account-back", a::onBackPressed));
                    TvFeaturedLists.renderFilms(a, results, data.items, null, footer);
                    TvFeaturedLists.restoreWhenReady(a, screen, results, started);
                });
            });
            results.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) {}
                @Override public void onViewDetachedFromWindow(View v) {
                    job.cancel(true);
                    IO.purge();
                }
            });
        } catch (RejectedExecutionException busy) {
            status.setText("请求繁忙，请返回重试");
            TvFeaturedLists.addControl(a, results, a.button("返回账户", "primary", a::onBackPressed));
        }
    }
}
