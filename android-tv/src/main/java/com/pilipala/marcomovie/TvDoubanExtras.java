package com.pilipala.marcomovie;

import android.graphics.Rect;
import android.net.Uri;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Read-only Douban public web metadata, independent of the source/playback workbench. */
final class TvDoubanExtras {
    private static final String API = "https://m.douban.com/rexxar/api/v2/";
    private static final String WEB = "https://movie.douban.com/";
    private static final int PAGE = 20;
    static final int SHORT_PREVIEW = 3;
    static final int LONG_PREVIEW = 8;
    private static final ThreadPoolExecutor IO = new ThreadPoolExecutor(
            2, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8), r -> {
                Thread t = new Thread(r, "tv-douban-extras");
                t.setDaemon(true);
                return t;
            });

    private TvDoubanExtras() {}

    private static boolean idOk(String id) {
        return id != null && id.matches("[0-9]{5,12}");
    }

    private static String encode(String value) {
        try { return URLEncoder.encode(value, "UTF-8"); }
        catch (Exception ignored) { return ""; }
    }

    static String resolvePersonId(ImmersivePoster.CastMember member) {
        if (idOk(member.doubanId)) return member.doubanId;
        // Exact, unambiguous name match only. Never pick the first fuzzy suggestion.
        String raw = TvCuratedHome.httpGet(WEB + "j/subject_suggest?q=" + encode(member.name), WEB);
        if (raw == null) return "";
        Set<String> ids = new LinkedHashSet<>();
        try {
            JSONArray suggestions = new JSONArray(raw);
            for (int i = 0; i < suggestions.length(); i++) {
                JSONObject item = suggestions.optJSONObject(i);
                if (item == null || !"celebrity".equals(item.optString("type"))) continue;
                String name = item.optString("title", "").trim();
                String id = item.optString("id", "");
                if (idOk(id) && (member.name.equals(name) || member.name.equals(item.optString("name"))
                        || name.startsWith(member.name + " "))) ids.add(id);
            }
        } catch (Exception ignored) {
        }
        return ids.size() == 1 ? ids.iterator().next() : "";
    }

    static void openPerson(MainActivity a, ImmersivePoster.CastMember member) {
        if (a.privateMode || member == null || member.name.isEmpty()) return;
        openPersonPage(a, member, member.doubanId, "vote", 0, true);
    }

    private static void openPersonPage(MainActivity a, ImmersivePoster.CastMember member,
            String knownId, String sort, int page, boolean history) {
        PersonState state = new PersonState(member, knownId, sort);
        a.open(new MainActivity.Screen(() -> showPerson(a, state)), history);
    }

    private static final class PersonState {
        final ImmersivePoster.CastMember member;
        final String sort;
        String id;
        int nextPage;
        boolean end;
        final List<Cms.Video> retained = new ArrayList<>();
        PersonState(ImmersivePoster.CastMember member, String id, String sort) {
            this.member = member;
            this.id = id;
            this.sort = sort;
        }
    }

    private static void showPerson(MainActivity a, PersonState state) {
        a.renderPage(state.member.name + " · 作品", "豆瓣影人");
        long started = android.os.SystemClock.uptimeMillis();
        MainActivity.Screen screen = a.current;
        int ticket = a.generation;
        LinearLayout controls = a.row();
        Button vote = a.button("评价排序", "primary", () -> {
            if (!"vote".equals(state.sort)) openPersonPage(a, state.member, state.id, "vote", 0, false);
        });
        Button time = a.button("时间排序", "person-time", () -> {
            if (!"time".equals(state.sort)) openPersonPage(a, state.member, state.id, "time", 0, false);
        });
        TvGlassControls.apply(a, vote, "vote".equals(state.sort), false);
        TvGlassControls.apply(a, time, "time".equals(state.sort), false);
        TvFeaturedLists.addControl(a, controls, vote);
        TvFeaturedLists.addControl(a, controls, time);
        TvFeaturedLists.wireControls(a, controls, null, false);
        a.body.addView(controls);
        TextView status = a.text("正在获取影人作品…", 14, MainActivity.MUTED);
        a.body.addView(status);
        LinearLayout results = a.scroll instanceof TvScrollView
                ? new TvScrollView.ViewportLinearLayout(a, (TvScrollView) a.scroll) : a.vertical();
        a.body.addView(results);
        new PersonPager(a, state, screen, ticket, started, results, status, vote, time).start();
    }

    private static final class PersonPager {
        final MainActivity a;
        final PersonState state;
        final MainActivity.Screen screen;
        final int ticket;
        final long started;
        final LinearLayout results;
        final TextView status;
        final Button vote, time, next;
        final ScrollView viewport;
        final TvFeaturedLists.FilmGrid grid;
        final ViewTreeObserver.OnScrollChangedListener scrollListener = this::nearBottom;
        ViewTreeObserver observer;
        Future<?> job;
        boolean loading, failed;

        PersonPager(MainActivity a, PersonState state, MainActivity.Screen screen, int ticket,
                long started, LinearLayout results, TextView status, Button vote, Button time) {
            this.a = a;
            this.state = state;
            this.screen = screen;
            this.ticket = ticket;
            this.started = started;
            this.results = results;
            this.status = status;
            this.vote = vote;
            this.time = time;
            viewport = a.scroll;
            LinearLayout footer = a.row();
            next = a.button("加载更多", "person-next", this::request);
            TvGlassControls.apply(a, next, false, false);
            TvFeaturedLists.addControl(a, footer, next);
            grid = new TvFeaturedLists.FilmGrid(a, results, vote, footer);
            grid.nearEnd = this::maybeAuto;
            results.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) { observe(); }
                @Override public void onViewDetachedFromWindow(View v) {
                    if (observer != null && observer.isAlive())
                        observer.removeOnScrollChangedListener(scrollListener);
                    observer = null;
                    if (job != null) job.cancel(true);
                    IO.purge();
                }
            });
        }

        void start() {
            observe();
            grid.append(state.retained);
            refresh();
            if (state.nextPage == 0 && !state.end) request();
            else results.postOnAnimation(this::nearBottom);
        }

        private void observe() {
            if (observer != null || !results.isAttachedToWindow()) return;
            observer = viewport.getViewTreeObserver();
            if (observer.isAlive()) observer.addOnScrollChangedListener(scrollListener);
        }

        private boolean active() {
            return TvFeaturedLists.active(a, screen, ticket, results);
        }

        private void nearBottom() {
            if (!next.isShown() || !next.isLaidOut() || viewport.getHeight() <= 0) return;
            Rect area = new Rect();
            if (next.getGlobalVisibleRect(area)) maybeAuto();
        }

        private void maybeAuto() {
            if (!failed) request();
        }

        private void refresh() {
            if (state.end && next.hasFocus()) {
                View target = grid.cards.isEmpty() ? vote : grid.cards.get(grid.cards.size() - 1);
                target.requestFocus();
            }
            next.setVisibility(state.end ? View.GONE : View.VISIBLE);
            next.setText(loading ? "正在加载…" : failed ? "重试" : "加载更多");
            grid.rewire();
            time.setNextFocusDownId(vote.getNextFocusDownId());
            status.setText(loading ? "正在获取影人作品…"
                    : failed ? "暂时无法读取作品，请重试。"
                    : grid.cards.isEmpty() ? "暂无作品"
                    : "已加载 " + grid.cards.size() + " 部" + (state.end ? " · 已到底" : ""));
        }

        private void request() {
            if (!active() || loading || state.end) return;
            loading = true;
            failed = false;
            refresh();
            final int page = state.nextPage;
            final String known = state.id;
            try {
                job = IO.submit(() -> {
                    String id = idOk(known) ? known : resolvePersonId(state.member);
                    TvDoubanDiscovery.Result loaded = idOk(id)
                            ? TvDoubanDiscovery.parse(TvCuratedHome.httpGet(API + "celebrity/" + id
                                    + "/works?start=" + (page * PAGE) + "&count=" + PAGE + "&sort=" + state.sort,
                                    "https://m.douban.com/movie"), true)
                            : new TvDoubanDiscovery.Result(new ArrayList<>(), false, 0);
                    if (Thread.currentThread().isInterrupted()) return;
                    a.ui.post(() -> {
                        if (!active()) return;
                        loading = false;
                        if (!loaded.available) {
                            failed = true;
                            refresh();
                            if (!idOk(id)) status.setText("无法唯一确认该影人，未加载其他同名影人的作品。");
                            return;
                        }
                        state.id = id;
                        int old = grid.cards.size();
                        boolean waiting = next.hasFocus();
                        List<Cms.Video> added = grid.append(loaded.items);
                        state.retained.addAll(added);
                        state.nextPage++;
                        state.end = loaded.received < PAGE || added.isEmpty();
                        if (waiting && grid.cards.size() > old) grid.cards.get(old).requestFocus();
                        refresh();
                        TvFeaturedLists.restoreWhenReady(a, screen, results, started);
                        if (!state.end) results.postOnAnimation(this::nearBottom);
                    });
                });
            } catch (java.util.concurrent.RejectedExecutionException busy) {
                loading = false;
                failed = true;
                refresh();
            }
        }
    }

    static final class Review {
        final String id, author, title, text, avatarUrl;
        final double score;
        final int useful;
        Review(String id, String author, String title, String text, double score, int useful,
                String avatarUrl) {
            this.id = id;
            this.author = author;
            this.title = title;
            this.text = text;
            this.score = score;
            this.useful = useful;
            this.avatarUrl = avatarUrl;
        }
    }

    static List<Review> parseReviews(String raw, boolean longReview, int limit) {
        if (raw == null) return null;
        try {
            JSONObject root = new JSONObject(raw);
            JSONArray arr = root.optJSONArray(longReview ? "reviews" : "interests");
            if (arr == null && !longReview) arr = root.optJSONArray("comments");
            if (arr == null) arr = root.optJSONArray("items");
            if (arr == null) return null;
            List<Review> out = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (int i = 0; i < arr.length() && out.size() < limit; i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                JSONObject nested = item.optJSONObject(longReview ? "review" : "interest");
                if (nested != null) item = nested;
                JSONObject user = item.optJSONObject("user");
                if (user == null) user = item.optJSONObject("author");
                String author = user == null ? "" : user.optString("name", "");
                String avatarUrl = reviewAvatar(user);
                String title = item.optString("title", "").trim();
                String body = longReview ? item.optString("abstract", item.optString("summary", ""))
                        : item.optString("comment", item.optString("content", ""));
                body = org.jsoup.Jsoup.parse(body).text().trim();
                if (title.isEmpty() && body.isEmpty()) continue;
                String id = item.optString("id", "");
                if (!seen.add(id.isEmpty() ? author + title + body : id)) continue;
                JSONObject rating = item.optJSONObject("rating");
                double score = rating == null ? 0 : rating.optDouble("value", 0);
                int useful = Math.max(0, item.optInt("useful_count", item.optInt("vote_count", 0)));
                out.add(new Review(id, author, title, body, score, useful, avatarUrl));
            }
            return out;
        } catch (Exception ignored) {
            return null;
        }
    }

    static String reviewAvatar(JSONObject user) {
        if (user == null) return "";
        JSONObject avatar = user.optJSONObject("avatar");
        String url = avatar == null ? user.optString("avatar", "")
                : avatar.optString("normal", avatar.optString("small", avatar.optString("large", "")));
        if (url.isEmpty()) url = user.optString("avatar_url", "");
        try {
            Uri uri = Uri.parse(url);
            String host = uri.getHost();
            if ("https".equalsIgnoreCase(uri.getScheme()) && host != null) {
                host = host.toLowerCase(java.util.Locale.ROOT);
                if (host.equals("doubanio.com") || host.endsWith(".doubanio.com")
                        || host.equals("douban.com") || host.endsWith(".douban.com")) return url;
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static List<Review> readReviews(String id, String kind, boolean longReview, int page, int count) {
        if (!idOk(id)) return null;
        String route = API + kind + "/" + id + (longReview ? "/reviews" : "/interests")
                + "?start=" + (page * count) + "&count=" + count
                + (longReview ? "&order_by=hot" : "&order_by=hot&status=done");
        return parseReviews(TvCuratedHome.httpGet(route, WEB + "subject/" + id + "/"), longReview, count);
    }

    private static String description(Review item, int max) {
        String meta = item.author;
        if (item.score > 0 && item.score <= 5) {
            if (!meta.isEmpty()) meta += "  ·  ";
            meta += item.score + "/5";
        }
        if (item.useful > 0) meta += "  ·  " + item.useful + " 人觉得有用";
        String body = item.text.length() > max ? item.text.substring(0, max) + "…" : item.text;
        String text = item.title.isEmpty() ? body : item.title + (body.isEmpty() ? "" : "\n" + body);
        return meta.isEmpty() ? text : meta + "\n" + text;
    }

    private static TextView readableReview(MainActivity a, Review item, int max, int size, String tag) {
        TextView text = a.text(description(item, max), size, MainActivity.WHITE);
        text.setTag(tag);
        text.setFocusable(false);
        text.setLineSpacing(a.dp(3), 1f);
        return text;
    }

    private static android.graphics.drawable.GradientDrawable reviewBackground(
            MainActivity a, boolean focused) {
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(focused ? 0x24ffffff : 0x0cffffff);
        bg.setCornerRadius(a.dp(12));
        bg.setStroke(Math.max(1, a.dp(focused ? 1.5f : 0.7f)),
                focused ? 0xfff0f1f4 : 0x22ffffff);
        return bg;
    }

    private static void addReview(MainActivity a, LinearLayout target, Review item,
            TextView text, boolean longReview) {
        LinearLayout row = a.row();
        row.setGravity(android.view.Gravity.TOP);
        row.setId(View.generateViewId());
        row.setTag(text.getTag());
        text.setTag(null);
        row.setFocusable(true);
        row.setFocusableInTouchMode(true);
        row.setDescendantFocusability(android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        row.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10));
        row.setBackground(reviewBackground(a, false));
        row.setOnFocusChangeListener((v, focused) -> row.setBackground(reviewBackground(a, focused)));
        row.setOnClickListener(v -> showReviewDialog(a, item, longReview));
        if (!item.avatarUrl.isEmpty()) {
            android.widget.ImageView photo = new android.widget.ImageView(a);
            photo.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
            photo.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            photo.setBackground(a.bg(0x24ffffff, 18));
            photo.setClipToOutline(true);
            LinearLayout.LayoutParams photoLp = new LinearLayout.LayoutParams(a.dp(36), a.dp(36));
            photoLp.rightMargin = a.dp(10);
            row.addView(photo, photoLp);
            a.poster(item.avatarUrl, photo, false);
        }
        row.addView(text, new LinearLayout.LayoutParams(0, -2, 1f));
        target.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }

    static String parseFullReview(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        try {
            org.jsoup.nodes.Document doc = org.jsoup.Jsoup.parse(raw);
            org.jsoup.nodes.Element body = doc.selectFirst("#link-report .review-content, .review-content[property], [property=v:description]");
            if (body == null) body = doc.selectFirst("#link-report, .review-content");
            if (body == null) return "";
            body.select("script, style, .unfold, .fold, .report").remove();
            String value = body.wholeText().trim();
            return value.length() > 100000 ? value.substring(0, 100000) : value;
        } catch (Exception ignored) {
            return "";
        }
    }

    private static void showReviewDialog(MainActivity a, Review item, boolean longReview) {
        int ticket = a.generation;
        boolean loadFull = longReview && item.id.matches("[0-9]{5,12}") && !a.privateMode;
        String summary = description(item, Integer.MAX_VALUE);
        TextView body = a.text(summary + (loadFull ? "\n\n正在获取影评正文…" : ""), 17, MainActivity.WHITE);
        body.setLineSpacing(a.dp(5), 1.12f);
        AppDialog dialog = new AppDialog.Builder(a)
                .setTitle(longReview ? "豆瓣影评 · 可能包含剧透" : "豆瓣短评")
                .setWide(true)
                .setReadingView(body)
                .setPositiveButton("关闭", null)
                .show();
        if (!loadFull) return;
        try {
            IO.execute(() -> {
                String full = parseFullReview(TvCuratedHome.httpGet(WEB + "review/" + item.id + "/", WEB));
                a.ui.post(() -> {
                    if (a.generation != ticket || a.privateMode || !dialog.isShowing()) return;
                    if (full.isEmpty()) {
                        body.setText(summary + "\n\n暂时无法获取完整正文，以上为豆瓣返回的摘要。");
                    } else {
                        Review complete = new Review(item.id, item.author, item.title, full,
                                item.score, item.useful, item.avatarUrl);
                        body.setText(description(complete, Integer.MAX_VALUE));
                    }
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            body.setText(summary + "\n\n请求繁忙，关闭后可重新打开。");
        }
    }

    private static void showReviewPage(MainActivity a, String id, String kind, boolean longReview, int page) {
        a.renderPage(longReview ? "豆瓣影评" : "豆瓣短评", "公开评价 · 可能包含剧透");
        if (a.scroll instanceof TvScrollView) ((TvScrollView) a.scroll).readingMode = true;
        long started = android.os.SystemClock.uptimeMillis();
        MainActivity.Screen screen = a.current;
        int ticket = a.generation;
        TextView status = a.text("正在加载…", 14, MainActivity.MUTED);
        a.body.addView(status);
        LinearLayout results = a.vertical();
        a.body.addView(results);
        try {
            IO.execute(() -> {
                List<Review> items = readReviews(id, kind, longReview, page, PAGE);
                a.ui.post(() -> {
                    if (!TvFeaturedLists.active(a, screen, ticket, results)) return;
                    status.setText(items == null ? "暂时无法获取，请重试。"
                            : items.isEmpty() ? "暂无评价" : "第 " + (page + 1) + " 页");
                    if (items != null) for (Review item : items) {
                        TextView text = readableReview(a, item, 800, 15, "review-body:" + results.getChildCount());
                        addReview(a, results, item, text, longReview);
                        a.gap(results, 12);
                    }
                    LinearLayout footer = a.row();
                    if (page > 0) TvFeaturedLists.addControl(a, footer, a.button("上一页", "review-prev",
                            () -> openReviews(a, id, kind, longReview, page - 1, false)));
                    if (items == null) TvFeaturedLists.addControl(a, footer, a.button("重试", "primary",
                            () -> openReviews(a, id, kind, longReview, page, false)));
                    else if (items.size() >= PAGE) TvFeaturedLists.addControl(a, footer,
                            a.button("下一页", "primary",
                                    () -> openReviews(a, id, kind, longReview, page + 1, false)));
                    results.addView(footer);
                    List<List<View>> rows = new ArrayList<>();
                    TvOrderedFocus.tree(rows, results);
                    TvOrderedFocus.wire(rows);
                    TvFeaturedLists.restoreWhenReady(a, screen, results, started);
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            status.setText("请求繁忙，请返回重试。");
        }
    }

    private static void openReviews(MainActivity a, String id, String kind,
            boolean longReview, int page, boolean history) {
        if (!a.privateMode && idOk(id)) {
            a.open(new MainActivity.Screen(() -> showReviewPage(a, id, kind, longReview, page)), history);
        }
    }

    static final class ReviewPanel {
        final LinearLayout view, shortItems, longItems;
        private final MainActivity a;
        private final ScrollView viewport;
        private final Runnable rewire;
        private final Button shortMore, longMore;
        private String subject = "", kind = "movie";
        private Future<?> task;
        private ViewTreeObserver observer;
        private int revision;
        private boolean requested;
        private final ViewTreeObserver.OnScrollChangedListener scrollListener = this::maybeLoad;
        private final ViewTreeObserver.OnGlobalLayoutListener layoutListener = this::maybeLoad;

        ReviewPanel(MainActivity a, ScrollView viewport, Runnable rewire) {
            this.a = a;
            this.viewport = viewport;
            this.rewire = rewire;
            view = a.vertical();
            view.setVisibility(View.GONE);
            view.addView(a.text("豆瓣短评", 18, MainActivity.WHITE));
            shortItems = a.vertical();
            view.addView(shortItems);
            shortMore = a.button("更多短评", "detail-short-reviews",
                    () -> openReviews(a, subject, kind, false, 0, true));
            TvGlassControls.apply(a, shortMore, false, true);
            TvFeaturedLists.addControl(a, view, shortMore);
            a.gap(view, 16);
            view.addView(a.text("豆瓣影评", 18, MainActivity.WHITE));
            longItems = a.vertical();
            view.addView(longItems);
            longMore = a.button("更多影评", "detail-long-reviews",
                    () -> openReviews(a, subject, kind, true, 0, true));
            TvGlassControls.apply(a, longMore, false, true);
            TvFeaturedLists.addControl(a, view, longMore);
            view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) {
                    observer = viewport.getViewTreeObserver();
                    if (observer.isAlive()) {
                        observer.addOnScrollChangedListener(scrollListener);
                        observer.addOnGlobalLayoutListener(layoutListener);
                    }
                    v.post(ReviewPanel.this::maybeLoad);
                }
                @Override public void onViewDetachedFromWindow(View v) {
                    if (observer != null && observer.isAlive()) {
                        observer.removeOnScrollChangedListener(scrollListener);
                        observer.removeOnGlobalLayoutListener(layoutListener);
                    }
                    if (task != null) {
                        task.cancel(true);
                        IO.purge();
                        task = null;
                        requested = false;
                        revision++;
                    }
                }
            });
        }

        void setSubject(String id, String kind) {
            if (!idOk(id) || a.privateMode) return;
            String safeKind = "tv".equals(kind) ? "tv" : "movie";
            if (id.equals(subject) && safeKind.equals(this.kind)) return;
            if (task != null) task.cancel(true);
            task = null;
            revision++;
            subject = id;
            this.kind = safeKind;
            requested = false;
            shortItems.removeAllViews();
            longItems.removeAllViews();
            view.setVisibility(View.VISIBLE);
            // Constructor may still be assembling the workbench. Rewire after attachment.
            view.post(() -> {
                if (view.isAttachedToWindow()) {
                    rewire.run();
                    maybeLoad();
                }
            });
        }

        void appendFocusRows(List<List<View>> rows) {
            if (view.getVisibility() != View.VISIBLE) return;
            TvOrderedFocus.tree(rows, shortItems);
            TvOrderedFocus.row(rows, shortMore);
            TvOrderedFocus.tree(rows, longItems);
            TvOrderedFocus.row(rows, longMore);
        }

        private void maybeLoad() {
            if (requested || a.privateMode || !idOk(subject) || !view.isAttachedToWindow()) return;
            Rect visible = new Rect(), window = new Rect();
            if (!view.getGlobalVisibleRect(visible) || !viewport.getGlobalVisibleRect(window)
                    || !Rect.intersects(visible, window)) return;
            requested = true;
            final int token = revision, ticket = a.generation;
            final String id = subject, type = kind;
            try {
                task = IO.submit(() -> {
                    List<Review> shortList = readReviews(id, type, false, 0, SHORT_PREVIEW);
                    if (Thread.currentThread().isInterrupted()) return;
                    a.ui.post(() -> {
                        if (valid(token, ticket)) render(shortItems, shortList);
                    });
                    List<Review> longList = readReviews(id, type, true, 0, LONG_PREVIEW);
                    if (Thread.currentThread().isInterrupted()) return;
                    a.ui.post(() -> {
                        if (valid(token, ticket)) {
                            render(longItems, longList);
                            task = null;
                        }
                    });
                });
            } catch (java.util.concurrent.RejectedExecutionException e) {
                render(shortItems, null);
                render(longItems, null);
            }
        }

        private boolean valid(int token, int ticket) {
            return token == revision && ticket == a.generation && !a.privateMode
                    && !a.isFinishing() && view.isAttachedToWindow();
        }

        private void render(LinearLayout target, List<Review> items) {
            target.removeAllViews();
            if (items == null || items.isEmpty()) {
                target.addView(a.text(items == null ? "暂时不可用，可点击更多重试" : "暂无评价",
                        13, MainActivity.MUTED));
                rewire.run();
                return;
            }
            int limit = target == shortItems ? SHORT_PREVIEW : LONG_PREVIEW;
            for (int i = 0; i < Math.min(limit, items.size()); i++) {
                TextView text = readableReview(a, items.get(i), 160, 14,
                        (target == shortItems ? "detail-short:" : "detail-long:") + i);
                text.setMaxLines(5);
                text.setEllipsize(android.text.TextUtils.TruncateAt.END);
                addReview(a, target, items.get(i), text, target == longItems);
                a.gap(target, 8);
            }
            rewire.run();
        }
    }
}
