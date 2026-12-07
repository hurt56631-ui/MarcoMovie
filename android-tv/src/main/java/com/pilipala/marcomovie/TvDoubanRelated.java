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
        private String id = "", kind = "movie";
        private final LinearLayout host;
        private final Runnable rewire;
        Panel(MainActivity a, LinearLayout host, Runnable rewire) {
            this.host = host;
            this.rewire = rewire;
            host.setVisibility(View.GONE);
            host.addView(a.text("相关影片", 18, MainActivity.WHITE));
            LinearLayout row = a.row();
            Button series = a.button("系列影片", "detail-related-series",
                    () -> open(a, id, kind, true, null, 0, true));
            Button similar = a.button("类似影片", "detail-related-similar",
                    () -> open(a, id, kind, false, null, 0, true));
            TvFeaturedLists.addControl(a, row, series);
            TvFeaturedLists.addControl(a, row, similar);
            host.addView(row);
        }

        void setSubject(String id, String kind) {
            if (!validId(id)) return;
            this.id = id;
            this.kind = "tv".equals(kind) ? "tv" : "movie";
            host.setVisibility(View.VISIBLE);
            host.post(() -> { if (host.isAttachedToWindow()) rewire.run(); });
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
