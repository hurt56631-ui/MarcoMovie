package com.pilipala.marcomovie;

import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Public, read-only related works; requests are made only after the corresponding action is opened. */
final class TvDoubanRelated {
    private static final String MOBILE = "https://m.douban.com/rexxar/api/v2/";
    private static final String FRODO = "https://frodo.douban.com/api/v2/";
    private static final String REFERER = "https://m.douban.com/movie";
    private static final int PAGE = 20;
    private static final ThreadPoolExecutor IO = new ThreadPoolExecutor(
            1, 1, 20, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4), r -> {
                Thread t = new Thread(r, "tv-douban-related");
                t.setDaemon(true);
                return t;
            });

    private TvDoubanRelated() {}

    private static boolean validId(String id) {
        return id != null && id.matches("[0-9]{5,12}");
    }

    private static String encode(String text) {
        try { return URLEncoder.encode(text, "UTF-8"); }
        catch (Exception ignored) { return ""; }
    }

    static final class CollectionRef {
        final String id, title;
        CollectionRef(String id, String title) {
            this.id = id;
            this.title = title;
        }
    }

    static CollectionRef collection(String raw) {
        if (raw == null) return null;
        try {
            JSONArray modules = new JSONObject(raw).optJSONArray("modules");
            if (modules == null) return null;
            for (int i = 0; i < modules.length(); i++) {
                JSONObject module = modules.optJSONObject(i);
                if (module == null || !"work_collections".equals(module.optString("type"))) continue;
                JSONObject payload = module.optJSONObject("payload");
                if (payload == null) continue;
                String id = payload.optString("id", "");
                // Collection IDs are distinct from subject IDs. Do not substitute the film ID.
                if (!id.matches("[A-Za-z0-9_-]{1,80}")) continue;
                JSONArray choices = payload.optJSONArray("collections");
                if (choices == null) continue;
                for (int j = 0; j < choices.length(); j++) {
                    JSONObject choice = choices.optJSONObject(j);
                    String title = choice == null ? "" : choice.optString("title", "").trim();
                    if (!title.isEmpty()) return new CollectionRef(id, title);
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    static TvDoubanDiscovery.Result seasons(String raw, boolean movie) {
        if (raw == null) return new TvDoubanDiscovery.Result(new ArrayList<>(), false, 0);
        try {
            JSONObject root = new JSONObject(raw);
            JSONArray array = root.optJSONArray("related_seasons");
            if (array == null || array.length() == 0) array = root.optJSONArray("seasons");
            if (array != null) return TvDoubanDiscovery.parse(array.toString(), movie);
            if (validId(root.optString("id", "")))
                return new TvDoubanDiscovery.Result(new ArrayList<>(), true, 0);
        } catch (Exception ignored) {}
        return new TvDoubanDiscovery.Result(new ArrayList<>(), false, 0);
    }

    private static final class PageData {
        final List<Cms.Video> items;
        final boolean available, more;
        final CollectionRef collection;
        PageData(List<Cms.Video> items, boolean available, boolean more, CollectionRef collection) {
            this.items = items;
            this.available = available;
            this.more = more;
            this.collection = collection;
        }
    }

    private static PageData pageOf(TvDoubanDiscovery.Result result, String excludeId, int page) {
        List<Cms.Video> filtered = new ArrayList<>();
        for (Cms.Video item : result.items)
            if (!excludeId.equals(item.doubanId)) filtered.add(item);
        int start = Math.min(filtered.size(), Math.max(0, page) * PAGE);
        int end = Math.min(filtered.size(), start + PAGE);
        return new PageData(new ArrayList<>(filtered.subList(start, end)), result.available,
                end < filtered.size(), null);
    }

    private static PageData similar(String id, String kind, int page) {
        String route = kind + "/" + id + "/recommendations";
        boolean movie = "movie".equals(kind);
        TvDoubanDiscovery.Result result = TvDoubanDiscovery.parse(
                TvCuratedHome.httpGet(MOBILE + route, REFERER), movie);
        if (!result.available && !Thread.currentThread().isInterrupted())
            result = TvDoubanDiscovery.parse(TvCuratedHome.httpGet(FRODO + route, REFERER), movie);
        return pageOf(result, id, page);
    }

    private static PageData series(String id, String kind, CollectionRef known, int page) {
        boolean movie = "movie".equals(kind);
        CollectionRef selected = known;
        if (selected == null) {
            String route = kind + "/" + id;
            String raw = TvCuratedHome.httpGet(MOBILE + route, REFERER);
            if (Thread.currentThread().isInterrupted())
                return new PageData(new ArrayList<>(), false, false, null);
            selected = collection(raw);
            TvDoubanDiscovery.Result direct = seasons(raw, movie);
            if (selected == null && direct.items.isEmpty()) {
                String fallback = TvCuratedHome.httpGet(FRODO + route, REFERER);
                selected = collection(fallback);
                TvDoubanDiscovery.Result other = seasons(fallback, movie);
                if (other.available) direct = other;
            }
            if (selected == null) return pageOf(direct, id, page);
        }
        if (Thread.currentThread().isInterrupted())
            return new PageData(new ArrayList<>(), false, false, selected);
        String route = "elessar/work_collections/" + encode(selected.id)
                + "/works?start=" + (Math.max(0, page) * PAGE) + "&count=" + PAGE
                + "&collection_title=" + encode(selected.title);
        String raw = TvCuratedHome.httpGet(FRODO + route, REFERER);
        if (raw == null && !Thread.currentThread().isInterrupted())
            raw = TvCuratedHome.httpGet(MOBILE + route, REFERER);
        TvDoubanDiscovery.Result result = TvDoubanDiscovery.parse(raw, movie);
        int total = -1;
        if (raw != null) try { total = new JSONObject(raw).optInt("total", -1); }
        catch (Exception ignored) {}
        boolean more = result.available && (total >= 0
                ? (page * PAGE + result.received) < total && result.received > 0
                : result.received >= PAGE);
        return new PageData(result.items, result.available, more, selected);
    }

    static final class Panel {
        private final MainActivity a;
        private final LinearLayout host;
        private final android.widget.ScrollView viewport;
        private final Runnable rewire;
        private final LinearLayout seriesHost, similarHost;
        private String id = "", kind = "movie";
        private int revision;
        private boolean started, finished;
        private Future<?> job;
        private android.view.ViewTreeObserver observer;
        private final android.view.ViewTreeObserver.OnScrollChangedListener scrollListener = this::maybeLoad;
        private final android.view.ViewTreeObserver.OnGlobalLayoutListener layoutListener = this::maybeLoad;

        Panel(MainActivity a, LinearLayout host, android.widget.ScrollView viewport, Runnable rewire) {
            this.a = a;
            this.host = host;
            this.viewport = viewport;
            this.rewire = rewire;
            host.setVisibility(View.GONE);
            seriesHost = a.vertical();
            similarHost = a.vertical();
            host.addView(seriesHost);
            host.addView(similarHost);
            host.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) {
                    observer = viewport.getViewTreeObserver();
                    if (observer.isAlive()) {
                        observer.addOnScrollChangedListener(scrollListener);
                        observer.addOnGlobalLayoutListener(layoutListener);
                    }
                    host.post(Panel.this::maybeLoad);
                }
                @Override public void onViewDetachedFromWindow(View v) {
                    if (observer != null && observer.isAlive()) {
                        observer.removeOnScrollChangedListener(scrollListener);
                        observer.removeOnGlobalLayoutListener(layoutListener);
                    }
                    observer = null;
                    if (job != null) job.cancel(true);
                    IO.purge();
                    if (!finished) { started = false; revision++; }
                }
            });
        }

        void setSubject(String id, String kind) {
            if (!validId(id) || a.privateMode) return;
            String safeKind = "tv".equals(kind) ? "tv" : "movie";
            if (id.equals(this.id) && safeKind.equals(this.kind)) return;
            if (job != null) job.cancel(true);
            revision++;
            started = false;
            finished = false;
            this.id = id;
            this.kind = safeKind;
            seriesHost.removeAllViews();
            similarHost.removeAllViews();
            seriesHost.setVisibility(View.VISIBLE);
            similarHost.setVisibility(View.VISIBLE);
            seriesHost.addView(a.text("相关影片", 18, MainActivity.WHITE));
            seriesHost.addView(a.text("正在等待加载…", 13, MainActivity.MUTED));
            host.setVisibility(View.VISIBLE);
            host.post(this::maybeLoad);
        }

        private void maybeLoad() {
            if (started || finished || a.privateMode || !validId(id) || !host.isAttachedToWindow()) return;
            if (!host.isLaidOut() || viewport.getHeight() <= 0) return;
            int[] area = new int[2], window = new int[2];
            host.getLocationOnScreen(area);
            viewport.getLocationOnScreen(window);
            // Prefetch just before the next focusable row reaches the viewport.
            if (area[1] > window[1] + viewport.getHeight() + a.dp(160)
                    || area[1] + host.getHeight() < window[1] - a.dp(160)) return;
            started = true;
            final int token = revision, ticket = a.generation;
            final String subject = id, type = kind;
            try {
                job = IO.submit(() -> {
                    PageData collection = series(subject, type, null, 0);
                    if (Thread.currentThread().isInterrupted()) return;
                    a.ui.post(() -> {
                        if (valid(token, ticket)) render(seriesHost, "系列影片", collection, subject, true);
                    });
                    PageData recommendations = similar(subject, type, 0);
                    if (Thread.currentThread().isInterrupted()) return;
                    a.ui.post(() -> {
                        if (!valid(token, ticket)) return;
                        render(similarHost, "类似影片", recommendations, subject, false);
                        finished = true;
                        job = null;
                        if (seriesHost.getVisibility() == View.GONE && similarHost.getVisibility() == View.GONE)
                            host.setVisibility(View.GONE);
                        rewire.run();
                    });
                });
            } catch (RejectedExecutionException busy) {
                started = false;
                host.postDelayed(this::maybeLoad, 1000L);
            }
        }

        private boolean valid(int token, int ticket) {
            return token == revision && ticket == a.generation && !a.privateMode && host.isAttachedToWindow();
        }

        private void render(LinearLayout section, String title, PageData data, String subject, boolean isSeries) {
            section.removeAllViews();
            List<Cms.Video> items = new ArrayList<>();
            for (Cms.Video video : data.items) {
                if (!subject.equals(video.doubanId)) items.add(video);
                if (items.size() >= PAGE) break;
            }
            if (!data.available) {
                section.setVisibility(View.VISIBLE);
                section.addView(a.text(title, 18, MainActivity.WHITE));
                Button retry = a.button("暂时无法加载 · 重试", "detail-related-retry:" + title,
                        () -> open(a, subject, kind, isSeries, data.collection, 0, true));
                TvGlassControls.apply(a, retry, false, true);
                TvFeaturedLists.addControl(a, section, retry);
                rewire.run();
                return;
            }
            if (items.isEmpty()) {
                section.setVisibility(View.GONE);
                rewire.run();
                return;
            }
            section.setVisibility(View.VISIBLE);
            section.addView(a.text(title, 18, MainActivity.WHITE));
            a.gap(section, 8);
            android.widget.HorizontalScrollView rail = new android.widget.HorizontalScrollView(a);
            rail.setFocusable(false);
            rail.setHorizontalScrollBarEnabled(false);
            rail.setOverScrollMode(View.OVER_SCROLL_NEVER);
            LinearLayout row = a.row();
            row.setClipChildren(false);
            rail.addView(row, new android.widget.HorizontalScrollView.LayoutParams(-2, -2));
            final int w = a.dp(98), h = a.dp(147);
            for (Cms.Video video : items) {
                LinearLayout card = a.vertical();
                card.setId(View.generateViewId());
                card.setTag("detail-related-poster:" + (isSeries ? "series:" : "similar:") + video.doubanId);
                card.setFocusable(true);
                card.setFocusableInTouchMode(true);
                card.setClickable(true);
                card.setContentDescription(video.title);
                android.widget.FrameLayout art = new android.widget.FrameLayout(a);
                android.widget.ImageView image = new android.widget.ImageView(a);
                TvV17PosterCard.artwork(a, image);
                art.addView(image, new android.widget.FrameLayout.LayoutParams(-1, -1));
                TvV17PosterCard.attachDoubanBadge(a, art, video);
                card.addView(art, new LinearLayout.LayoutParams(-1, h));
                TextView name = a.text(video.title, 13, MainActivity.WHITE);
                name.setSingleLine(true);
                name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                card.addView(name);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, -2);
                lp.rightMargin = a.dp(12);
                row.addView(card, lp);
                TvV17PosterCard.focus(a, card, name, false);
                card.setOnFocusChangeListener((v, focused) -> {
                    TvV17PosterCard.focus(a, card, name, focused);
                    if (focused) rail.smoothScrollTo(Math.max(0, card.getLeft() - a.dp(12)), 0);
                });
                card.setOnClickListener(v -> TvEpisodeFirstPaint.fromClick(() -> TvDetailHost.openCurated(a, video)));
                if (video.poster != null && !video.poster.isEmpty()) a.poster(video.poster, image);
            }
            // The cards form one true horizontal focus row, not one vertical row per poster.
            section.addView(rail);
            a.gap(section, 20);
            rewire.run();
        }
    }

    private static void open(MainActivity a, String id, String kind, boolean isSeries,
            CollectionRef collection, int page, boolean history) {
        if (a.privateMode || !validId(id)) return;
        a.open(new MainActivity.Screen(() -> show(a, id, kind, isSeries, collection, page)), history);
    }

    private static void show(MainActivity a, String id, String kind, boolean isSeries,
            CollectionRef collection, int page) {
        a.renderPage(isSeries ? "系列影片" : "类似影片", "豆瓣 · 点击影片查看详情");
        long started = android.os.SystemClock.uptimeMillis();
        MainActivity.Screen screen = a.current;
        int ticket = a.generation;
        TextView status = a.text("正在获取相关影片…", 14, MainActivity.MUTED);
        a.body.addView(status);
        LinearLayout results = a.vertical();
        a.body.addView(results);
        try {
            Future<?> job = IO.submit(() -> {
                PageData data = isSeries ? series(id, kind, collection, page) : similar(id, kind, page);
                if (Thread.currentThread().isInterrupted()) return;
                a.ui.post(() -> {
                    if (!TvFeaturedLists.active(a, screen, ticket, results)) return;
                    status.setText(!data.available ? "豆瓣暂时不可访问，请重试。"
                            : data.items.isEmpty() ? "豆瓣暂无相关影片。"
                            : (data.collection == null ? "" : data.collection.title + " · ")
                                    + "第 " + (page + 1) + " 页");
                    LinearLayout footer = a.row();
                    if (page > 0) TvFeaturedLists.addControl(a, footer,
                            a.button("上一页", "related-prev",
                                    () -> open(a, id, kind, isSeries, data.collection, page - 1, false)));
                    if (data.more) TvFeaturedLists.addControl(a, footer,
                            a.button("下一页", "related-next",
                                    () -> open(a, id, kind, isSeries, data.collection, page + 1, false)));
                    if (!data.available || data.items.isEmpty()) TvFeaturedLists.addControl(a, footer,
                            a.button("重试", "primary",
                                    () -> open(a, id, kind, isSeries, data.collection, page, false)));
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
        } catch (RejectedExecutionException e) {
            status.setText("请求繁忙，请返回重试。");
            TvFeaturedLists.addControl(a, results, a.button("重试", "primary",
                    () -> open(a, id, kind, isSeries, collection, page, false)));
        }
    }
}
