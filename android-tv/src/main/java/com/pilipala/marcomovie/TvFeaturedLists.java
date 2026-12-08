package com.pilipala.marcomovie;

import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Public film-list UI. Network and metadata parsing are never run on the UI thread. */
final class TvFeaturedLists {
    private static final long DAY = 24 * 60 * 60 * 1000L;
     private static final int MAX_PAGE_CACHE = 32;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tv-user-list-io");
        t.setDaemon(true);
        return t;
    });
    private static final Map<String, List<Cms.Video>> PAGES =
            new LinkedHashMap<String, List<Cms.Video>>(32, .75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, List<Cms.Video>> e) {
                    return size() > MAX_PAGE_CACHE;
                }
            };
    private static long cacheDay = -1;
    private static long suggestionRevision = Long.MIN_VALUE;
    private static final long[] SUGGESTION_TIMES = new long[2];
    private static final TvDoubanAccount.Suggestions[] SUGGESTIONS =
            new TvDoubanAccount.Suggestions[2];
    private static final Map<String, List<TvUserListData.ListInfo>> DISCOVERY = new LinkedHashMap<>();
    private static final String[] HOME_CATEGORIES = {
        "all", "selected", "high_score", "classical", "dark_horse", "prize",
        "mystery", "science_fiction", "series", "director", "actor", "action",
        "western", "chinese", "japanese", "korea", "comedy", "cure", "topic"
    };

    private TvFeaturedLists() {}

    // Called only on the single IO executor.
    private static void rollover() {
        long day = System.currentTimeMillis() / DAY;
        if (day != cacheDay) {
            cacheDay = day;
            PAGES.clear();
            DISCOVERY.clear();
        }
    }

    private static List<TvUserListData.ListInfo> discover(String category, int page) {
        rollover();
        String key = category + ":" + page;
        List<TvUserListData.ListInfo> hit = DISCOVERY.get(key);
        if (hit != null) return hit;
        List<TvUserListData.ListInfo> lists = TvUserListData.discover(category, "", page * 20, 20);
        if (!lists.isEmpty() && DISCOVERY.size() < 80) DISCOVERY.put(key, lists);
        return lists;
    }

    private static List<Cms.Video> films(String id, int page) {
        rollover();
        String key = id + ":" + page;
        List<Cms.Video> hit = PAGES.get(key);
        if (hit != null) return hit;
        List<Cms.Video> result = TvUserListData.loadPage(id, page * 25);
        if (!result.isEmpty()) PAGES.put(key, result);
        return result;
    }

    // IO-thread confined, memory-only, one entry per type and account revision.
    // No user credentials or personalized response are written into the public cache.
    private static TvDoubanAccount.Suggestions suggestions(
            android.content.Context context, int type, long revision) {
        if (suggestionRevision != revision) {
            suggestionRevision = revision;
            java.util.Arrays.fill(SUGGESTION_TIMES, 0L);
            java.util.Arrays.fill(SUGGESTIONS, null);
        }
        long now = android.os.SystemClock.elapsedRealtime();
        TvDoubanAccount.Suggestions hit = SUGGESTIONS[type];
        if (hit != null && now - SUGGESTION_TIMES[type] < 15 * 60 * 1000L) return hit;
        TvDoubanAccount.Suggestions result = TvDoubanAccount.homeSuggestions(context, type == 0, 12);
        List<Cms.Video> limited = new ArrayList<>(
                result.items.subList(0, Math.min(12, result.items.size())));
        result = new TvDoubanAccount.Suggestions(limited, result.withSession);
        if (TvDoubanAccount.revision(context) == revision && !limited.isEmpty()) {
            SUGGESTIONS[type] = result;
            SUGGESTION_TIMES[type] = now;
        }
        return result;
    }

    /** Build one shelf only when the viewer approaches the existing end of the home feed.
     * The original HomeScreen poster renderer handles focus, artwork and viewport visibility. */
    static final class HomeFeed {
        final MainActivity a;
        final HomeScreen home;
        final LinearLayout parent;
        final Button more, all;
        final LinearLayout footer;
        final List<List<View>> rows = new ArrayList<>();
        final List<TvUserListData.ListInfo> pool = new ArrayList<>();
        final java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        final List<String> categories = new ArrayList<>();
        final long day = System.currentTimeMillis() / DAY;
        int categoryIndex, failures;
        boolean loading, exhausted;
        final List<LinearLayout> suggestionHosts = new ArrayList<>();
        final List<List<View>> suggestionRows = new ArrayList<>();
        final java.util.Set<String> suggestedIds = new java.util.HashSet<>();
        long accountRevision = Long.MIN_VALUE;
        int suggestionIndex;
        final android.content.SharedPreferences.OnSharedPreferenceChangeListener accountListener;
        boolean observingAccount;
        long retryAfter;
        int nextPage;
        String currentCategory;

        HomeFeed(MainActivity a, HomeScreen home, LinearLayout parent) {
            this.a = a;
            this.home = home;
            this.parent = parent;
            Collections.addAll(categories, HOME_CATEGORIES);
            categories.remove("all");
            Collections.shuffle(categories, new Random(day));
            categories.add(0, "all");
            footer = a.row();
            footer.setGravity(Gravity.CENTER);
            more = a.button("加载更多精选片单", "home-user-lists-more", () -> {
                if (loading) return;
                syncAccount();
                if (exhausted && suggestionIndex >= 2) {
                    a.open(new MainActivity.Screen(() -> show(a)), true);
                    return;
                }
                retryAfter = 0;
                maybeLoad(true);
            });
            more.setId(View.generateViewId());
            all = a.button("全部片单", "home-user-lists-all", () -> a.open(new MainActivity.Screen(() -> show(a)), true));
            all.setId(View.generateViewId());
            a.addButton(footer, more);
            a.addButton(footer, all);
            parent.addView(footer, new LinearLayout.LayoutParams(-1, a.dp(58)));
            accountListener = (prefs, key) -> {
                // Both account and revision are published by one apply(); a late account
                // save after returning home must invalidate the old visible shelf too.
                if (valid() && accountRevision != TvDoubanAccount.revision(a)) {
                    syncAccount();
                    maybeLoad();
                }
            };
            parent.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) { observeAccount(); }
                @Override public void onViewDetachedFromWindow(View v) {
                    if (observingAccount) TvDoubanAccount.unwatchRevision(a, accountListener);
                    observingAccount = false;
                }
            });
            if (parent.isAttachedToWindow()) observeAccount();
        }

        private void observeAccount() {
            if (!observingAccount) {
                observingAccount = true;
                TvDoubanAccount.watchRevision(a, accountListener);
            }
        }

        View first() {
            for (List<View> row : rows) if (!row.isEmpty()) return row.get(0);
            return more;
        }

        // Also runs when the original home tree is reattached after account configuration.
        private void syncAccount() {
            long current = TvDoubanAccount.revision(a);
            if (current == accountRevision) return;
            accountRevision = current;
            suggestionIndex = 0;
            suggestedIds.clear();
            boolean removedFocus = false;
            for (LinearLayout shelf : suggestionHosts) {
                removedFocus |= shelf.hasFocus();
                parent.removeView(shelf);
            }
            rows.removeAll(suggestionRows);
            suggestionHosts.clear();
            suggestionRows.clear();
            home.wireNavigation();
            if (removedFocus) first().requestFocus();
        }

        private List<Cms.Video> filterSuggestions(List<Cms.Video> items) {
            java.util.Set<String> excluded = new java.util.HashSet<>(suggestedIds);
            if (home.curatedCatalog != null) {
                for (Cms.Video v : home.curatedCatalog.hotMovies) excluded.add(v.doubanId);
                for (Cms.Video v : home.curatedCatalog.hotDramas) excluded.add(v.doubanId);
            }
            List<Cms.Video> fresh = new ArrayList<>();
            for (Cms.Video item : items) {
                if (item != null && excluded.add(item.doubanId)) fresh.add(item);
            }
            return fresh;
        }

        private void appendSuggestion(int type, TvDoubanAccount.Suggestions recommendation, boolean forced) {
            List<Cms.Video> fresh = filterSuggestions(recommendation.items);
            if (fresh.isEmpty()) return;
            for (Cms.Video item : fresh) suggestedIds.add(item.doubanId);
            LinearLayout shelf = a.vertical();
            shelf.setClipChildren(false);
            shelf.setClipToPadding(false);
            // Movie recommendations, then TV recommendations, then selected public lists.
            int index = suggestionRows.size();
            parent.addView(shelf, index, new LinearLayout.LayoutParams(-1, -2));
            List<View> cards = new ArrayList<>();
            String kind = type == 0 ? "电影" : "剧集";
            String title = (recommendation.withSession ? "猜你喜欢 · " : "豆瓣推荐 · ") + kind;
            home.buildCuratedShelf(shelf, title, "home-douban-suggestion:" + type,
                    fresh, cards, false);
            home.appendCuratedShelfGap(shelf, 18);
            if (cards.isEmpty()) {
                parent.removeView(shelf);
                return;
            }
            suggestionHosts.add(shelf);
            suggestionRows.add(cards);
            rows.add(index, cards);
            home.wireNavigation();
            if (forced && more.hasFocus()) cards.get(0).requestFocus();
        }

        boolean valid() {
            return home.active() && !a.privateMode && a.current != null
                    && a.current.retainedHome == home && parent.isAttachedToWindow();
        }

        void maybeLoad() {
            // Post until layout has real coordinates; no startup work while the footer is off-screen.
            if (valid() && a.scroll != null) {
                syncAccount();
                if (a.scroll.getHeight() <= 0 || footer.getHeight() <= 0) {
                    footer.postDelayed(() -> maybeLoad(false), 240);
                } else maybeLoad(false);
            }
        }

        private void maybeLoad(boolean forced) {
            if (!valid() || a.scroll == null) return;
            syncAccount();
            boolean wantSuggestion = suggestionIndex < 2;
            if (loading || (!wantSuggestion && exhausted)
                    || (!forced && (home.isNavigating()
                        || (!wantSuggestion && android.os.SystemClock.uptimeMillis() < retryAfter)))) return;
            if (!forced) {
                int[] f = new int[2], v = new int[2];
                // Fetch at the insertion boundary, not the end of already loaded public lists.
                View boundary = wantSuggestion && suggestionRows.size() < parent.getChildCount()
                        ? parent.getChildAt(suggestionRows.size()) : footer;
                boundary.getLocationOnScreen(f);
                a.scroll.getLocationOnScreen(v);
                if (boundary.getHeight() <= 0 || f[1] > v[1] + a.scroll.getHeight() + a.dp(220)) return;
            }
            loading = true;
            if (wantSuggestion) {
                final int type = suggestionIndex;
                final long revision = accountRevision;
                more.setText("正在加载豆瓣推荐…");
                IO.execute(() -> {
                    TvDoubanAccount.Suggestions recommended = suggestions(a.getApplicationContext(), type, revision);
                    a.ui.post(() -> {
                        loading = false;
                        if (!valid()) return;
                        syncAccount();
                        if (revision != accountRevision) {
                            more.setText("加载更多精选片单");
                            maybeLoad(false);
                            return;
                        }
                        suggestionIndex = type + 1;
                        appendSuggestion(type, recommended, forced);
                        more.setText("加载更多精选片单");
                        // Preserve focus while the next request is gated by its own visible boundary.
                        parent.post(() -> maybeLoad(false));
                    });
                });
                return;
            }
            more.setText("正在加载精选片单…");
            IO.execute(() -> {
                TvUserListData.ListInfo selected = null;
                List<Cms.Video> items = Collections.emptyList();
                try {
                    // At most one discovery request and one film-list request for each step.
                    if (pool.isEmpty()) {
                        if (currentCategory == null && categoryIndex < categories.size()) {
                            currentCategory = categories.get(categoryIndex++);
                            nextPage = 0;
                        }
                        if (currentCategory != null) {
                            List<TvUserListData.ListInfo> next = new ArrayList<>(discover(currentCategory, nextPage));
                            Collections.shuffle(next, new Random(day ^ currentCategory.hashCode() ^ nextPage));
                            for (TvUserListData.ListInfo list : next) if (seen.add(list.id)) pool.add(list);
                            nextPage++;
                            // Empty or repeated pages end this category, not the entire home feed.
                            if (next.size() < 20 || pool.isEmpty()) currentCategory = null;
                        }
                    }
                    if (!pool.isEmpty()) {
                        selected = pool.remove(0);
                        items = films(selected.id, 0);
                    }
                } catch (Exception ignored) {}
                final TvUserListData.ListInfo result = selected;
                final List<Cms.Video> videos = items;
                final boolean done = pool.isEmpty() && currentCategory == null
                        && categoryIndex >= categories.size();
                a.ui.post(() -> {
                    loading = false;
                    if (!valid()) {
                        if (result != null) pool.add(0, result);
                        more.setText("加载更多精选片单");
                        return;
                    }
                    if (result != null && !videos.isEmpty()) {
                        failures = 0;
                        LinearLayout shelf = a.vertical();
                        shelf.setClipChildren(false);
                        shelf.setClipToPadding(false);
                        parent.addView(shelf, parent.indexOfChild(footer), new LinearLayout.LayoutParams(-1, -2));
                        List<View> cards = new ArrayList<>();
                        rows.add(cards);
                        home.buildCuratedShelf(shelf, result.title, "home-user-list:" + result.id,
                                videos, cards, false);
                        home.appendCuratedShelfGap(shelf, 18);
                        exhausted = done;
                        if (more.hasFocus() && !cards.isEmpty()) {
                            cards.get(0).requestFocus();
                        }
                        home.wireNavigation();
                    } else {
                        failures++;
                        retryAfter = android.os.SystemClock.uptimeMillis() + 2000;
                        // Stop automatic retries after repeated provider failures. Manual request remains possible.
                        if (failures >= 3) retryAfter = Long.MAX_VALUE;
                        exhausted = done;
                    }
                    more.setText(exhausted ? "浏览全部片单" : failures > 0 ? "继续加载片单" : "加载更多精选片单");
                    if (!exhausted) {
                        if (failures == 0) footer.post(() -> maybeLoad(false));
                        else if (failures < 3) footer.postDelayed(() -> maybeLoad(false), 2100);
                    }
                });
            });
        }

        void wire(int above, boolean leftDock, View.OnKeyListener reveal) {
            List<List<View>> visualRows = new ArrayList<>();
            for (List<View> cards : rows) {
                if (cards.isEmpty()) continue;
                if (home.doubleCuratedShelves()) {
                    List<View> top = HomeScreen.curatedVisualRow(cards, false);
                    List<View> bottom = HomeScreen.curatedVisualRow(cards, true);
                    if (!top.isEmpty()) visualRows.add(top);
                    if (!bottom.isEmpty()) visualRows.add(bottom);
                } else visualRows.add(cards);
            }
            List<View> footerRow = new ArrayList<>();
            footerRow.add(more);
            footerRow.add(all);
            visualRows.add(footerRow);
            TvOrderedFocus.wire(visualRows);
            List<View> firstRow = visualRows.get(0);
            for (View view : firstRow) {
                view.setNextFocusUpId(above == View.NO_ID ? view.getId() : above);
                if (above == View.NO_ID) view.setOnKeyListener(reveal);
            }
            if (leftDock) for (List<View> row : visualRows)
                a.homeDock.leftEdge(row.get(0), false);
        }
    }

    static void show(MainActivity a) {
        if (a.privateMode) return;
        final MainActivity.Screen screen = a.current;
        a.renderPage("热门用户片单", "豆瓣精选");
        final String category = screen.tvListCategory;
        final int page = screen.tvListPage;
        LinearLayout controls = a.row();
        Button filter = a.button(TvUserListData.CATEGORIES.get(category), "primary", () -> {
            List<String> keys = new ArrayList<>(TvUserListData.CATEGORIES.keySet());
            String[] names = new String[keys.size()];
            for (int i = 0; i < keys.size(); i++) names[i] = TvUserListData.CATEGORIES.get(keys.get(i));
            new AppDialog.Builder(a).setTitle("片单分类").setItems(names, (dialog, which) -> {
                screen.tvListCategory = keys.get(which);
                screen.tvListPage = 0;
                screen.scroll = 0;
                screen.focus = "primary";
                screen.render.run();
                a.restore(screen);
            }).show();
        });
        Button add = a.button("添加豆列", "user-list-import", () -> {
            EditText input = new EditText(a);
            input.setSingleLine(true);
            input.setHint("豆列链接或数字 ID");
            new AppDialog.Builder(a).setTitle("自定义片单").setView(input)
                    .setNegativeButton("取消", null)
                    .setPositiveButton("打开", (dialog, which) -> {
                        String id = TvUserListData.listId(input.getText().toString());
                        if (id.isEmpty()) a.toast("请输入有效的豆瓣豆列");
                        else openCollection(a, new TvUserListData.ListInfo(id, "自定义片单", "", 0), 0, true);
                    }).show();
        });
        addControl(a, controls, filter);
        addControl(a, controls, add);
        a.body.addView(controls);
        a.gap(a.body, 14);
        TextView status = a.text("正在加载片单…", 14, MainActivity.MUTED);
        a.body.addView(status);
        LinearLayout results = a.vertical();
        a.body.addView(results);
        final int ticket = a.generation;
        IO.execute(() -> {
            List<TvUserListData.ListInfo> found = discover(category, page);
            a.ui.post(() -> {
                if (!active(a, screen, ticket, results)) return;
                status.setText(found.isEmpty() ? "暂时没有可获取的片单，可切换分类或添加豆列。" : "第 " + (page + 1) + " 页");
                List<View> cards = new ArrayList<>();
                for (TvUserListData.ListInfo list : found) {
                    Button b = a.button(list.title + (list.count > 0 ? "  ·  " + list.count + "部" : ""),
                            "user-list:" + list.id, () -> openCollection(a, list, 0, true));
                    b.setSingleLine(true);
                    b.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    b.setId(View.generateViewId());
                    cards.add(b);
                }
                appendRows(a, results, cards, 3);
                LinearLayout pages = a.row();
                if (page > 0) addControl(a, pages, a.button("上一页", "list-prev", () -> changeListPage(a, screen, page - 1)));
                if (found.size() >= 20) addControl(a, pages, a.button("下一页", "list-next", () -> changeListPage(a, screen, page + 1)));
                if (found.isEmpty()) addControl(a, pages, a.button("重试", "list-retry", a::refresh));
                results.addView(pages);
                wireGrid(a, cards, 3, filter, pages);
                wireControls(a, controls, cards.isEmpty() ? (pages.getChildCount() == 0 ? null : pages.getChildAt(0)) : cards.get(0), false);
                View focused = a.getCurrentFocus();
                if (focused == null || !focused.isShown()) a.restore(screen);
            });
        });
        wireControls(a, controls, null, true);
    }

    private static void changeListPage(MainActivity a, MainActivity.Screen s, int page) {
        s.tvListPage = Math.max(0, page);
        s.scroll = 0;
        s.focus = "primary";
        s.render.run();
        a.restore(s);
    }

    static void openCollection(MainActivity a, TvUserListData.ListInfo list, int page, boolean history) {
        a.open(new MainActivity.Screen(() -> showCollection(a, list, page)), history);
    }

    private static void showCollection(MainActivity a, TvUserListData.ListInfo list, int page) {
        a.renderPage(list.title, "豆瓣用户片单");
        long started = android.os.SystemClock.uptimeMillis();
        MainActivity.Screen screen = a.current;
        int ticket = a.generation;
        TextView status = a.text("正在加载影片…", 14, MainActivity.MUTED);
        a.body.addView(status);
        LinearLayout results = a.vertical();
        a.body.addView(results);
        IO.execute(() -> {
            List<Cms.Video> items = films(list.id, page);
            a.ui.post(() -> {
                if (!active(a, screen, ticket, results)) return;
                status.setText(items.isEmpty() ? "豆瓣暂时没有返回影片。" : "第 " + (page + 1) + " 页 · 点击影片查看详情");
                LinearLayout pages = a.row();
                if (page > 0) addControl(a, pages, a.button("上一页", "list-prev", () -> openCollection(a, list, page - 1, false)));
                if (items.size() >= 25) addControl(a, pages, a.button("下一页", "list-next", () -> openCollection(a, list, page + 1, false)));
                if (items.isEmpty()) addControl(a, pages, a.button("重试", "primary", a::refresh));
                renderFilms(a, results, items, null, pages);
                restoreWhenReady(a, screen, results, started);
            });
        });
    }

    // An asynchronous grid may restore a saved film after returning from its detail.
    // Never reset focus if the viewer has pressed a key since the page began loading.
    static void restoreWhenReady(MainActivity a, MainActivity.Screen screen, View results, long started) {
        if (!a.isTvDevice() || a.current != screen || !results.isAttachedToWindow()) return;
        View focused = a.getCurrentFocus();
        if (focused == null || !focused.isShown()
                || (focused == a.autoFocus && a.lastUserInteractionUptimeMs <= started
                    && screen.focus != null && results.findViewWithTag(screen.focus) != null)) {
            a.restore(screen);
        }
    }

    static boolean active(MainActivity a, MainActivity.Screen screen, int ticket, View target) {
        return !a.privateMode && !a.isFinishing() && a.current == screen
                && a.generation == ticket && target.isAttachedToWindow();
    }

    static void addControl(MainActivity a, LinearLayout parent, Button b) {
        b.setId(View.generateViewId());
        a.addButton(parent, b);
    }

    static void renderFilms(MainActivity a, LinearLayout parent, List<Cms.Video> items,
            View above, LinearLayout pages) {
        FilmGrid grid = new FilmGrid(a, parent, above, pages);
        grid.append(items);
    }

    /** Appends only new cards, never detaching a previously focused card. */
    static final class FilmGrid {
        final MainActivity a;
        final LinearLayout parent, pages;
        final View above;
        final int cols, w, h;
        final List<View> cards = new ArrayList<>();
        final List<LinearLayout> rows = new ArrayList<>();
        final java.util.Set<String> ids = new java.util.LinkedHashSet<>();
        final List<ImageView> artwork = new ArrayList<>();
        final List<String> artworkUrls = new ArrayList<>();
        final List<Long> artworkRequestedAt = new ArrayList<>();
        final java.util.Set<Integer> boundArtwork = new java.util.HashSet<>();
        final android.widget.ScrollView viewport;
        android.view.ViewTreeObserver observer;
        Runnable nearEnd;
        final Runnable updateArt = this::updateArtwork;
        final android.view.ViewTreeObserver.OnScrollChangedListener onScroll = this::scheduleArtwork;
        final android.view.ViewTreeObserver.OnGlobalLayoutListener onLayout = this::scheduleArtwork;

        FilmGrid(MainActivity a, LinearLayout parent, View above, LinearLayout pages) {
            this.a = a;
            this.parent = parent;
            this.above = above;
            this.pages = pages;
            float density = a.getResources().getDisplayMetrics().density;
            cols = Math.max(4, Math.min(8, (int)(a.windowWidth() / density / 132)));
            w = Math.max(a.dp(64), (a.windowWidth() - parent.getPaddingLeft()
                    - parent.getPaddingRight() - a.dp(120)) / cols - a.dp(12));
            h = Math.max(a.dp(92), Math.min(a.dp(190), Math.round(w * 1.46f)));
            parent.addView(pages);
            viewport = a.scroll;
            parent.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) { observeArtwork(); }
                @Override public void onViewDetachedFromWindow(View v) {
                    if (observer != null && observer.isAlive()) {
                        observer.removeOnScrollChangedListener(onScroll);
                        observer.removeOnGlobalLayoutListener(onLayout);
                    }
                    observer = null;
                    parent.removeCallbacks(updateArt);
                    for (int index : boundArtwork) ImageLoader.unbind(artwork.get(index));
                    boundArtwork.clear();
                }
            });
            observeArtwork();
        }

        private void observeArtwork() {
            if (viewport == null || observer != null || !parent.isAttachedToWindow()) return;
            observer = viewport.getViewTreeObserver();
            if (observer.isAlive()) {
                observer.addOnScrollChangedListener(onScroll);
                observer.addOnGlobalLayoutListener(onLayout);
            }
            scheduleArtwork();
        }

        private void scheduleArtwork() {
            parent.removeCallbacks(updateArt);
            parent.postDelayed(updateArt, 70L);
        }

        private void bindArtwork(int index) {
            if (index < 0 || index >= artwork.size() || !parent.isAttachedToWindow()) return;
            String url = artworkUrls.get(index);
            if (url.isEmpty()) return;
            ImageView image = artwork.get(index);
            long now = android.os.SystemClock.uptimeMillis();
            if (!boundArtwork.add(index)) {
                // Retry a failed poster on a later viewport/focus visit, not on every scroll.
                if (image.getDrawable() != null || now - artworkRequestedAt.get(index) < 15000L)
                    return;
                ImageLoader.unbind(image);
            }
            artworkRequestedAt.set(index, now);
            a.poster(url, image);
        }

        private void updateArtwork() {
            if (viewport == null || viewport.getHeight() <= 0 || !parent.isAttachedToWindow()
                    || rows.isEmpty() || !parent.isLaidOut()) return;
            int[] parentPosition = new int[2], viewportPosition = new int[2];
            parent.getLocationOnScreen(parentPosition);
            viewport.getLocationOnScreen(viewportPosition);
            // Overscan one viewport in either direction. Never discard the focused card.
            int top = viewportPosition[1] - parentPosition[1] - viewport.getHeight();
            int bottom = top + 3 * viewport.getHeight();
            int lo = 0, hi = rows.size();
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (rows.get(mid).getBottom() < top) lo = mid + 1;
                else hi = mid;
            }
            int first = lo;
            hi = rows.size();
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (rows.get(mid).getTop() <= bottom) lo = mid + 1;
                else hi = mid;
            }
            int start = first * cols, end = Math.min(cards.size(), lo * cols);
            java.util.Iterator<Integer> iterator = boundArtwork.iterator();
            while (iterator.hasNext()) {
                int index = iterator.next();
                if ((index < start || index >= end) && !cards.get(index).hasFocus()) {
                    ImageLoader.unbind(artwork.get(index));
                    iterator.remove();
                }
            }
            for (int index = start; index < end; index++) bindArtwork(index);
        }

        List<Cms.Video> append(List<Cms.Video> items) {
            List<Cms.Video> added = new ArrayList<>();
            for (Cms.Video item : items) {
                if (item == null) continue;
                String key = item.doubanId == null || item.doubanId.isEmpty()
                        ? item.id : item.doubanId;
                if (key == null || key.isEmpty() || !ids.add(key)) continue;
                int index = cards.size(), col = index % cols;
                if (col == 0) {
                    LinearLayout row = a.row();
                    row.setClipChildren(false);
                    row.setClipToPadding(false);
                    for (int i = 0; i < cols; i++) row.addView(new View(a), cell());
                    parent.addView(row, parent.indexOfChild(pages));
                    parent.addView(new View(a), parent.indexOfChild(pages),
                            new LinearLayout.LayoutParams(-1, a.dp(10)));
                    rows.add(row);
                }
                LinearLayout row = rows.get(index / cols);
                View card = createCard(item, index);
                cards.add(card);
                if (index == 0 && above == null) a.tvInitialFocus = card;
                row.removeViewAt(col);
                row.addView(card, col, cell());
                added.add(item);
            }
            rewire();
            scheduleArtwork();
            return added;
        }

        private LinearLayout.LayoutParams cell() {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            lp.rightMargin = a.dp(8);
            return lp;
        }

        private View createCard(Cms.Video item, int index) {
            LinearLayout card = a.vertical();
            card.setId(View.generateViewId());
            card.setTag("user-video:" + (item.doubanId == null || item.doubanId.isEmpty()
                    ? item.id : item.doubanId));
            card.setFocusable(true);
            card.setFocusableInTouchMode(true);
            card.setClickable(true);
            card.setContentDescription(item.title);
            card.setClipChildren(false);
            card.setClipToPadding(false);
            TvV17PosterCard.padHomePoster(a, card, w, h);
            FrameLayout wrap = new FrameLayout(a);
            ImageView art = new ImageView(a);
            TvV17PosterCard.artwork(a, art);
            wrap.addView(art, new FrameLayout.LayoutParams(-1, -1));
            TvV17PosterCard.attachDoubanBadge(a, wrap, item);
            card.addView(wrap, new LinearLayout.LayoutParams(-1, h));
            TextView title = a.text(item.title, 13, MainActivity.WHITE);
            title.setSingleLine(true);
            title.setEllipsize(android.text.TextUtils.TruncateAt.END);
            title.setPadding(a.dp(2), a.dp(6), a.dp(2), 0);
            card.addView(title);
            TvV17PosterCard.focus(a, card, title, false);
            card.setOnFocusChangeListener((v, focused) -> {
                TvV17PosterCard.focus(a, card, title, focused);
                if (focused) {
                    bindArtwork(index);
                    if (nearEnd != null && index >= Math.max(0, cards.size() - 2 * cols))
                        parent.post(nearEnd);
                }
            });
            card.setOnClickListener(v -> TvEpisodeFirstPaint.fromClick(() -> TvDetailHost.openCurated(a, item)));
            artwork.add(art);
            artworkUrls.add(item.poster == null ? "" : item.poster.trim());
            artworkRequestedAt.add(0L);
            return card;
        }

        void rewire() {
            wireGrid(a, cards, cols, above, pages);
        }
    }

    private static void appendRows(MainActivity a, LinearLayout parent, List<View> cards, int cols) {
        for (int start = 0; start < cards.size(); start += cols) {
            LinearLayout row = a.row();
            row.setClipChildren(false);
            row.setClipToPadding(false);
            for (int i = 0; i < cols; i++) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
                lp.rightMargin = a.dp(8);
                int index = start + i;
                row.addView(index < cards.size() ? cards.get(index) : new View(a), lp);
            }
            parent.addView(row);
            a.gap(parent, 10);
        }
    }

    static void wireControls(MainActivity a, LinearLayout controls, View down, boolean dock) {
        for (int i = 0; i < controls.getChildCount(); i++) {
            View b = controls.getChildAt(i);
            if (b.getId() == View.NO_ID) b.setId(View.generateViewId());
        }
        for (int i = 0; i < controls.getChildCount(); i++) {
            View b = controls.getChildAt(i);
            b.setNextFocusLeftId(controls.getChildAt(Math.max(0, i - 1)).getId());
            b.setNextFocusRightId(controls.getChildAt(Math.min(controls.getChildCount() - 1, i + 1)).getId());
            b.setNextFocusDownId(down != null && down.getId() != View.NO_ID
                    ? down.getId() : b.getId());
            if (dock && a.homeDock != null) {
                if (i == 0 && a.homeDock.tvLeft) a.homeDock.leftEdge(b, false);
                if (a.homeDock.tvTopLabeled) b.setNextFocusUpId(a.homeDock.items[a.homeDock.selectedIndex].getId());
            }
        }
    }

    private static void wireGrid(MainActivity a, List<View> cards, int cols, View above, LinearLayout footer) {
        List<View> controls = new ArrayList<>();
        for (int i = 0; i < footer.getChildCount(); i++) {
            View control = footer.getChildAt(i);
            if (TvOrderedFocus.eligible(control)) controls.add(control);
        }
        for (int i = 0; i < cards.size(); i++) {
            View v = cards.get(i);
            int col = i % cols, end = Math.min(cards.size() - 1, i - col + cols - 1);
            v.setNextFocusLeftId(cards.get(col == 0 ? i : i - 1).getId());
            v.setNextFocusRightId(cards.get(i == end ? i : i + 1).getId());
            if (i >= cols) v.setNextFocusUpId(cards.get(i - cols).getId());
            else v.setNextFocusUpId(above != null ? above.getId() : v.getId());
            int nextRow = i - col + cols;
            if (nextRow < cards.size()) {
                // Even from a rightmost column, visit the partial last row before pagination.
                v.setNextFocusDownId(cards.get(Math.min(nextRow + col, cards.size() - 1)).getId());
            } else if (!controls.isEmpty()) {
                v.setNextFocusDownId(controls.get(Math.min(col, controls.size() - 1)).getId());
            } else v.setNextFocusDownId(v.getId());
            if (a.homeDock != null && a.homeDock.tvLeft && col == 0) a.homeDock.leftEdge(v, false);
        }
        if (above != null && !cards.isEmpty()) above.setNextFocusDownId(cards.get(0).getId());
        else if (above != null && !controls.isEmpty()) above.setNextFocusDownId(controls.get(0).getId());
        else if (above != null) above.setNextFocusDownId(above.getId());
        for (int i = 0; i < controls.size(); i++) {
            View item = controls.get(i);
            item.setNextFocusLeftId(controls.get(Math.max(0, i - 1)).getId());
            item.setNextFocusRightId(controls.get(Math.min(i + 1, controls.size() - 1)).getId());
            item.setNextFocusDownId(item.getId());
            if (!cards.isEmpty()) {
                int lastRow = ((cards.size() - 1) / cols) * cols;
                item.setNextFocusUpId(cards.get(Math.min(lastRow + i, cards.size() - 1)).getId());
            } else item.setNextFocusUpId(above != null ? above.getId() : item.getId());
        }
    }
}
