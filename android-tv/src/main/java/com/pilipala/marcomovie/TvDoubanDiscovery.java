package com.pilipala.marcomovie;

import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.HorizontalScrollView;
import android.view.Gravity;
import android.widget.TextView;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.json.JSONArray;
import org.json.JSONObject;

/** Public Douban discovery is separate from plugin and Emby catalogue filters.
 * Only clicking a movie enters TvDetailHost and resolves playable sources. */
final class TvDoubanDiscovery {
    private static final int PAGE_SIZE = 20;
    // This layout is not a RecyclerView. Keep at most 60 poster cards attached.
    private static final int MAX_AUTO_PAGES = 3;
    private static final long CACHE_TTL = 15 * 60 * 1000L;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tv-douban-discovery");
        t.setDaemon(true);
        return t;
    });

    private static final String[][] TYPES = {
        {"电影", "电影"}, {"剧集", "电视剧"}, {"综艺", "综艺"}, {"动画", "动漫"}, {"纪录片", "纪录片"}
    };
    private static final String[][] GENRES = {
        {"全部类型", ""}, {"剧情", "剧情"}, {"喜剧", "喜剧"}, {"动作", "动作"}, {"爱情", "爱情"},
        {"科幻", "科幻"}, {"悬疑", "悬疑"}, {"惊悚", "惊悚"}, {"犯罪", "犯罪"}, {"恐怖", "恐怖"},
        {"奇幻", "奇幻"}, {"冒险", "冒险"}, {"历史", "历史"}, {"战争", "战争"}, {"动画", "动画"}
    };
    private static final String[][] AREAS = {
        {"全部地区", ""}, {"中国大陆", "中国大陆"}, {"中国香港", "中国香港"}, {"中国台湾", "中国台湾"},
        {"美国", "美国"}, {"英国", "英国"}, {"日本", "日本"}, {"韩国", "韩国"}, {"法国", "法国"},
        {"德国", "德国"}, {"印度", "印度"}, {"泰国", "泰国"}
    };
    private static final String[][] YEARS = {
        {"全部年代", ""}, {"2020年代", "2020,2029"}, {"2010年代", "2010,2019"},
        {"2000年代", "2000,2009"}, {"90年代", "1990,1999"}, {"80年代", "1980,1989"},
        {"更早", "1900,1979"}
    };
    private static final String[][] SCORES = {
        {"全部评分", "0,10"}, {"6分以上", "6,10"}, {"7分以上", "7,10"},
        {"8分以上", "8,10"}, {"9分以上", "9,10"}
    };

    private static final String[][] SORTS = {
        {"近期热门", "U"}, {"综合推荐", "T"}, {"最新上映", "R"}, {"评分最高", "S"}
    };

    static final class Query {
        int type, genre, area, year, score, sort, page;
        boolean expanded;
        Future<?> request;
        int loadedPages;
        boolean end;
        final List<Cms.Video> retained = new ArrayList<>();

        void resetPages(int firstPage) {
            page = Math.max(0, firstPage);
            loadedPages = 0;
            end = false;
            retained.clear();
        }

        String url() { return url(page); }
        String url(int requestedPage) {
            // Mobile-web recommendation contract: category object + tags + server-side sort.
            // Keep all selected conditions, and request a fixed-size page.
            String form = type == 0 ? "" : type == 2 ? "综艺" : "电视剧";
            String genreValue = GENRES[genre][1];
            String specialGenre = type == 3 ? "动画" : type == 4 ? "纪录片" : "";
            String region = AREAS[area][1];
            JSONObject categories = new JSONObject();
            List<String> tags = new ArrayList<>();
            try {
                categories.put("类型", specialGenre.isEmpty() ? genreValue : specialGenre);
                categories.put("地区", region);
                categories.put("形式", form);
            } catch (Exception ignored) {
            }
            if (!specialGenre.isEmpty()) tags.add(specialGenre);
            if (!genreValue.isEmpty() && !tags.contains(genreValue)) tags.add(genreValue);
            if (!form.isEmpty() && genreValue.isEmpty() && specialGenre.isEmpty()) tags.add(form);
            if (!region.isEmpty()) tags.add(region);
            if (year != 0) tags.add(YEARS[year][0]);
            StringBuilder joined = new StringBuilder();
            for (String tag : tags) {
                if (joined.length() > 0) joined.append(',');
                joined.append(tag);
            }
            return "https://m.douban.com/rexxar/api/v2/" + (type == 0 ? "movie" : "tv")
                    + "/recommend?refresh=0&start=" + (Math.max(0, requestedPage) * PAGE_SIZE)
                    + "&count=" + PAGE_SIZE + "&selected_categories=" + encode(categories.toString())
                    + "&uncollect=false&score_range=" + encode(SCORES[score][1])
                    + "&tags=" + encode(joined.toString()) + "&sort=" + SORTS[sort][1];
        }
        String webSimpleUrl() { return webSimpleUrl(page); }
        String webSimpleUrl(int requestedPage) {
            if (area != 0 || year != 0 || score != 0 || type > 1 || sort == 1) return "";
            return "https://movie.douban.com/j/search_subjects?type=" + (type == 0 ? "movie" : "tv")
                    + "&tag=" + encode(genre == 0 ? "热门" : GENRES[genre][1])
                    + "&sort=" + (sort == 2 ? "time" : sort == 3 ? "rank" : "recommend")
                    + "&page_limit=" + PAGE_SIZE + "&page_start=" + (requestedPage * PAGE_SIZE);
        }
    }

    static final class Result {
        final List<Cms.Video> items;
        final boolean available;
        final int received;
        final long time = android.os.SystemClock.elapsedRealtime();
        Result(List<Cms.Video> items, boolean available, int received) {
            this.items = items;
            this.available = available;
            this.received = received;
        }
    }

    // IO-thread confined, bounded and expires; never store account credentials.
    private static final Map<String, Result> CACHE =
            new LinkedHashMap<String, Result>(24, .75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Result> entry) {
                    return size() > 24;
                }
            };

    private TvDoubanDiscovery() {}

    static void open(MainActivity a) {
        if (a.privateMode) return;
        if (a.current == null || !a.current.home) return;
        MainActivity.Screen previous = a.current;
        if ("library".equals(previous.tvHomeSection) && previous.tvLibraryDouban) return;
        MainActivity.Screen next = new MainActivity.Screen(a::home);
        next.tvHomeSection = "library";
        next.tvLibraryDouban = true;
        next.tvDoubanQuery = previous.tvDoubanQuery;
        next.tvHomeReturn = "library".equals(previous.tvHomeSection)
                ? previous.tvHomeReturn : previous;
        next.focus = "source-switcher";
        a.open(next, false);
    }

    static void showLibrary(MainActivity a) {
        if (a.current == null || a.privateMode) return;
        if (a.current.tvDoubanQuery == null) a.current.tvDoubanQuery = new Query();
        show(a, a.current.tvDoubanQuery);
    }

    private static String encode(String value) {
        try { return URLEncoder.encode(value, "UTF-8"); }
        catch (Exception ignored) { return ""; }
    }

    static Result parse(String raw, boolean movie) {
        List<Cms.Video> out = new ArrayList<>();
        if (raw == null) return new Result(out, false, 0);
        try {
            String json = raw.trim();
            JSONArray arr;
            if (json.startsWith("[")) {
                arr = new JSONArray(json);
            } else {
                JSONObject root = new JSONObject(json);
                arr = root.optJSONArray("data");
                if (arr == null) arr = root.optJSONArray("subjects");
                if (arr == null) arr = root.optJSONArray("items");
                if (arr == null) arr = root.optJSONArray("works");
                if (arr == null) arr = root.optJSONArray("interests");
                if (arr == null) arr = root.optJSONArray("recommendations");
                if (arr == null) arr = root.optJSONArray("suggestions");
                JSONObject data = root.optJSONObject("data");
                if (arr == null && data != null) {
                    arr = data.optJSONArray("items");
                    if (arr == null) arr = data.optJSONArray("subjects");
                    if (arr == null) arr = data.optJSONArray("suggestions");
                    if (arr == null) arr = data.optJSONArray("interests");
                }
            }
            if (arr == null) return new Result(out, false, 0);
            Map<String, Cms.Video> unique = new LinkedHashMap<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj == null) continue;
                JSONObject nested = obj.optJSONObject("work");
                if (nested == null) nested = obj.optJSONObject("subject");
                if (nested == null) nested = obj.optJSONObject("target");
                if (nested == null) nested = obj.optJSONObject("movie");
                if (nested != null) obj = nested;
                String id = obj.optString("id", "").trim(), title = obj.optString("title", "").trim();
                if (!id.matches("[0-9]{5,12}") || title.isEmpty() || unique.containsKey(id)) continue;
                Cms.Video video = new Cms.Video();
                video.id = "curated:" + id;
                video.doubanId = id;
                video.title = title;
                JSONObject pic = obj.optJSONObject("pic");
                JSONObject cover = obj.optJSONObject("cover");
                String image = pic == null ? "" : pic.optString("normal", pic.optString("large", ""));
                if (image.isEmpty()) image = cover != null ? cover.optString("url", "")
                        : obj.optString("cover", obj.optString("cover_url", ""));
                video.poster = TvCuratedHome.normalizeDoubanImageUrl(image, false);
                JSONObject score = obj.optJSONObject("rating");
                double rating = score == null ? obj.optDouble("rate", 0) : score.optDouble("value", 0);
                if (rating >= 0.5 && rating <= 10.0)
                    video.doubanScore = String.format(java.util.Locale.US, "%.1f", rating);
                String year = obj.optString("year", "").trim();
                if (!year.matches("[0-9]{4}")) {
                    String subtitle = obj.optString("card_subtitle", "");
                    if (subtitle.length() >= 4 && subtitle.substring(0, 4).matches("[0-9]{4}"))
                        year = subtitle.substring(0, 4);
                }
                if (year.matches("[0-9]{4}")) video.year = year;
                String kind = obj.optString("type", "");
                if (kind.isEmpty()) kind = obj.optString("subject_type", "");
                video.tag = "tv".equals(kind) ? "剧集" : "movie".equals(kind) ? "电影"
                        : movie ? "电影" : "剧集";
                unique.put(id, video);
            }
            out.addAll(unique.values());
            return new Result(out, true, arr.length());
        } catch (Exception ignored) { return new Result(out, false, 0); }
    }

    private static Result load(String url, String fallback, boolean movie) {
        Result cached = CACHE.get(url);
        if (cached != null && android.os.SystemClock.elapsedRealtime() - cached.time < CACHE_TTL)
            return cached;
        Result result = parse(TvCuratedHome.httpGet(url, "https://movie.douban.com/explore"), movie);
        if (!result.available && !fallback.isEmpty() && !Thread.currentThread().isInterrupted())
            result = parse(TvCuratedHome.httpGet(fallback, "https://movie.douban.com/explore"), movie);
        if (result.available && !Thread.currentThread().isInterrupted()) CACHE.put(url, result);
        return !result.available && cached != null ? cached : result;
    }

    private interface Pick { void apply(int value); }

    private static LinearLayout chips(MainActivity a, LinearLayout parent, String key,
            String label, String[][] choices, int selected, Pick apply) {
        LinearLayout line = a.row();
        line.setGravity(Gravity.CENTER_VERTICAL);
        if (!label.isEmpty()) {
            TextView title = a.text(label, 13, MainActivity.MUTED);
            line.addView(title, new LinearLayout.LayoutParams(a.dp(54), -2));
        }
        HorizontalScrollView scroll = new HorizontalScrollView(a);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setFocusable(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout row = a.row();
        scroll.addView(row, new HorizontalScrollView.LayoutParams(-2, -2));
        line.addView(scroll, new LinearLayout.LayoutParams(0, -2, 1f));
        for (int i = 0; i < choices.length; i++) {
            final int value = i;
            Button button = a.button((i == selected ? "✓ " : "") + choices[i][0],
                    key + ":" + i, () -> { if (value != selected) apply.apply(value); });
            button.setTextSize(13f);
            TvGlassControls.apply(a, button, i == selected, false);
            TvFeaturedLists.addControl(a, row, button);
        }
        parent.addView(line);
        return row;
    }

    private static void wireRows(MainActivity a, List<LinearLayout> rows) {
        for (int r = 0; r < rows.size(); r++) {
            LinearLayout row = rows.get(r);
            LinearLayout above = r == 0 ? null : rows.get(r - 1);
            LinearLayout below = r + 1 < rows.size() ? rows.get(r + 1) : null;
            TvFeaturedLists.wireControls(a, row,
                    below == null ? null : below.getChildAt(0), r == 0);
            for (int i = 0; i < row.getChildCount(); i++) {
                View item = row.getChildAt(i);
                if (above != null)
                    item.setNextFocusUpId(above.getChildAt(Math.min(i, above.getChildCount() - 1)).getId());
                if (below != null)
                    item.setNextFocusDownId(below.getChildAt(Math.min(i, below.getChildCount() - 1)).getId());
                else item.setNextFocusDownId(item.getId());
            }
        }
    }

    private static void reload(MainActivity a, MainActivity.Screen screen, Query query, int page, String focus) {
        if (a.current != screen) return;
        query.resetPages(page);
        screen.scroll = 0;
        screen.focus = focus;
        screen.render.run();
        a.restore(screen);
    }

    private static void show(MainActivity a, Query query) {
        a.renderPage("", "", true);
        MainActivity.Screen screen = a.current;
        final int ticket = a.generation;
        final int page = query.page;
        if (query.request != null) query.request.cancel(true);

        List<LinearLayout> rows = new ArrayList<>();
        LinearLayout header = a.row();
        TextView title = a.text("片库", 22, MainActivity.WHITE);
        header.setGravity(Gravity.CENTER_VERTICAL);
        // The label itself is deliberately not a focus target.
        a.body.addView(title);
        TvFeaturedLists.addControl(a, header, a.button("豆瓣  ▾", "source-switcher", a::chooseSources));
        int selectedCount = (query.type == 0 ? 0 : 1) + (query.genre == 0 ? 0 : 1)
                + (query.area == 0 ? 0 : 1) + (query.year == 0 ? 0 : 1)
                + (query.score == 0 ? 0 : 1);
        TvFeaturedLists.addControl(a, header, a.button(
                (query.expanded ? "收起筛选" : "筛选") + (selectedCount == 0 ? "" : " · " + selectedCount),
                "db-filter-toggle", () -> {
                    query.expanded = !query.expanded;
                    // Opening the filter panel does not discard loaded results.
                    screen.focus = "db-filter-toggle";
                    screen.scroll = a.scroll.getScrollY();
                    screen.render.run();
                    a.restore(screen);
                }));
        for (int i = 0; i < header.getChildCount(); i++)
            if (header.getChildAt(i) instanceof Button)
                TvGlassControls.apply(a, (Button) header.getChildAt(i), false, false);
        a.body.addView(header);
        rows.add(header);
        if (query.expanded) {
            rows.add(chips(a, a.body, "db-type", "形式", TYPES, query.type, i -> {
                query.type = i; reload(a, screen, query, 0, "db-type:" + i);
            }));
            rows.add(chips(a, a.body, "db-sort", "排序", SORTS, query.sort, i -> {
                query.sort = i; reload(a, screen, query, 0, "db-sort:" + i);
            }));
            rows.add(chips(a, a.body, "db-genre", "类型", GENRES, query.genre, i -> {
                query.genre = i; reload(a, screen, query, 0, "db-genre:" + i);
            }));
            rows.add(chips(a, a.body, "db-area", "地区", AREAS, query.area, i -> {
                query.area = i; reload(a, screen, query, 0, "db-area:" + i);
            }));
            rows.add(chips(a, a.body, "db-year", "年代", YEARS, query.year, i -> {
                query.year = i; reload(a, screen, query, 0, "db-year:" + i);
            }));
            LinearLayout scoreRow = chips(a, a.body, "db-score", "评分", SCORES, query.score, i -> {
                query.score = i; reload(a, screen, query, 0, "db-score:" + i);
            });
            TvFeaturedLists.addControl(a, scoreRow, a.button("清空筛选", "db-reset", () -> {
                query.type = query.genre = query.area = query.year = query.score = query.sort = 0;
                reload(a, screen, query, 0, "db-reset");
            }));
            rows.add(scoreRow);
        }
        wireRows(a, rows);
        final LinearLayout last = rows.get(rows.size() - 1);
        if (screen.focus == null) screen.focus = "source-switcher";
        a.gap(a.body, 10);
        TextView status = a.text("正在获取豆瓣影视…", 14, MainActivity.MUTED);
        a.body.addView(status);
        LinearLayout results = a.vertical();
        a.body.addView(results);
        new DiscoveryPager(a, screen, ticket, query, last, status, results).start();
    }

    /** Per-screen paging controller. Focus changes append a bounded batch without a page rebuild. */
    private static final class DiscoveryPager {
        final MainActivity a;
        final MainActivity.Screen screen;
        final int ticket;
        final Query query;
        final LinearLayout last, results;
        final TextView status;
        final Button previous, next;
        final TvFeaturedLists.FilmGrid grid;
        final android.widget.ScrollView viewport;
        final long startedAt = android.os.SystemClock.uptimeMillis();
        android.view.ViewTreeObserver observer;
        Future<?> job;
        boolean loading, failed;
        final android.view.ViewTreeObserver.OnScrollChangedListener scrollListener = this::nearBottom;

        DiscoveryPager(MainActivity a, MainActivity.Screen screen, int ticket, Query query,
                LinearLayout last, TextView status, LinearLayout results) {
            this.a = a;
            this.screen = screen;
            this.ticket = ticket;
            this.query = query;
            this.last = last;
            this.status = status;
            this.results = results;
            this.viewport = a.scroll;
            LinearLayout footer = a.row();
            previous = a.button("上一组", "db-prev",
                    () -> reload(a, screen, query, Math.max(0, query.page - MAX_AUTO_PAGES), "source-switcher"));
            next = a.button("加载更多", "db-next", this::activateNext);
            TvFeaturedLists.addControl(a, footer, previous);
            TvFeaturedLists.addControl(a, footer, next);
            previous.setVisibility(query.page > 0 ? View.VISIBLE : View.GONE);
            grid = new TvFeaturedLists.FilmGrid(a, results, last.getChildAt(0), footer);
            grid.nearEnd = this::maybeAuto;
            results.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) { observe(); }
                @Override public void onViewDetachedFromWindow(View v) {
                    if (observer != null && observer.isAlive())
                        observer.removeOnScrollChangedListener(scrollListener);
                    observer = null;
                    if (job != null) job.cancel(true);
                    if (query.request == job) query.request = null;
                }
            });
        }

        void start() {
            observe();
            if (query.loadedPages > 0) {
                grid.append(query.retained);
                refresh();
            } else requestNext();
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
            if (viewport.getScrollY() <= 0 || !next.isShown()) return;
            android.graphics.Rect visible = new android.graphics.Rect();
            if (next.getGlobalVisibleRect(visible)) maybeAuto();
        }

        private void maybeAuto() {
            if (!active() || loading || failed || query.end || query.loadedPages >= MAX_AUTO_PAGES) return;
            requestNext();
        }

        private void activateNext() {
            if (loading || query.end) return;
            if (query.loadedPages >= MAX_AUTO_PAGES) {
                reload(a, screen, query, query.page + query.loadedPages, "source-switcher");
            } else requestNext();
        }

        private void refresh() {
            boolean finished = query.end;
            if (finished && next.hasFocus()) {
                View fallback = !grid.cards.isEmpty() ? grid.cards.get(grid.cards.size() - 1)
                        : previous.isShown() ? previous : last.getChildAt(0);
                fallback.requestFocus();
            }
            next.setVisibility(finished ? View.GONE : View.VISIBLE);
            next.setText(loading ? "正在加载…" : failed ? "重试"
                    : query.loadedPages >= MAX_AUTO_PAGES ? "下一组" : "加载更多");
            grid.rewire();
            View anchor = last.getChildAt(0);
            for (int i = 1; i < last.getChildCount(); i++)
                last.getChildAt(i).setNextFocusDownId(anchor.getNextFocusDownId());
            status.setText(loading ? (grid.cards.isEmpty() ? "正在获取豆瓣影视…" : "正在加载更多影片…")
                    : failed ? "豆瓣暂时不可访问，可重试。"
                    : grid.cards.isEmpty() ? "没有符合条件的影片，请调整筛选。"
                    : "已加载 " + grid.cards.size() + " 部" + (finished ? " · 已到底" : ""));
        }

        private void requestNext() {
            if (loading || query.end || query.loadedPages >= MAX_AUTO_PAGES) return;
            loading = true;
            failed = false;
            refresh();
            final int requestedPage = query.page + query.loadedPages;
            final boolean movie = query.type == 0;
            final String url = query.url(requestedPage), fallback = query.webSimpleUrl(requestedPage);
            job = IO.submit(() -> {
                if (Thread.currentThread().isInterrupted()) return;
                Result result = load(url, fallback, movie);
                if (Thread.currentThread().isInterrupted()) return;
                a.ui.post(() -> {
                    if (!active()) return;
                    loading = false;
                    if (!result.available) {
                        failed = true;
                        refresh();
                        return;
                    }
                    int oldCount = grid.cards.size();
                    boolean atFooter = next.hasFocus();
                    List<Cms.Video> added = grid.append(result.items);
                    query.retained.addAll(added);
                    query.loadedPages++;
                    // Stop repeated pages, short pages and empty pages.
                    query.end = result.received < PAGE_SIZE || added.isEmpty();
                    if (atFooter && grid.cards.size() > oldCount) {
                        // Transfer once, to the first new card before hiding a terminal footer.
                        grid.cards.get(oldCount).requestFocus();
                    }
                    refresh();
                    TvFeaturedLists.restoreWhenReady(a, screen, results, startedAt);
                });
            });
            query.request = job;
        }
    }
}
