package com.pilipala.marcomovie;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

/** Data adapters for public user-authored film lists. No embedded mobile-app credentials.
 * All network work must be invoked off the UI thread. */
final class TvUserListData {
    private static final String WEB = "https://movie.douban.com/explore";
    private static final String MOBILE = "https://m.douban.com/rexxar/api/v2/";
    private static final Pattern NUMERIC = Pattern.compile("[0-9]{1,18}");
    private static final Pattern DOULIST_PATH = Pattern.compile("^/doulist/([0-9]{1,18})/?$");
    private static final Pattern SUBJECT_PATH = Pattern.compile("^/subject/([0-9]{1,18})/?$");
    private static final String[][] CATEGORY_ROWS = {
        {"all", "全部"}, {"selected", "精选"}, {"classical", "经典"},
        {"high_score", "高分"}, {"dark_horse", "冷门佳片"}, {"prize", "获奖"},
        {"topic", "主题"}, {"director", "导演"}, {"actor", "演员"}, {"series", "系列"},
        {"chinese", "华语"}, {"western", "欧美"}, {"japanese", "日本"}, {"korea", "韩国"},
        {"mystery", "悬疑"}, {"science_fiction", "科幻"}, {"action", "动作"}, {"comedy", "喜剧"},
        {"love", "爱情"}, {"cartoon", "动画"}, {"criminal", "犯罪"}, {"panic", "惊悚"},
        {"horrible", "恐怖"}, {"war", "战争"}, {"fantasy", "奇幻"}, {"documentary", "纪录片"},
        {"music", "音乐"}, {"cure", "治愈"}, {"art", "艺术"}, {"dark_humor", "黑色幽默"},
        {"youth", "青春"}, {"female", "女性"}, {"real_event", "真实事件改编"},
        {"black_white", "黑白"}, {"food", "美食"}, {"travel", "旅行"}, {"child", "儿童"},
        {"humanity", "人性"}, {"family", "家庭"}, {"literary_art", "文艺"},
        {"novel", "小说改编"}, {"moving", "感人"}, {"inspiration", "励志"}
    };

    static final Map<String, String> CATEGORIES;
    static {
        Map<String, String> values = new LinkedHashMap<>();
        for (String[] row : CATEGORY_ROWS) values.put(row[0], row[1]);
        CATEGORIES = Collections.unmodifiableMap(values);
    }

    static final class ListInfo {
        final String id, title, cover;
        final int count;
        ListInfo(String id, String title, String cover, int count) {
            this.id = id;
            this.title = title;
            this.cover = cover;
            this.count = count;
        }
        String url() { return "https://www.douban.com/doulist/" + id + "/"; }
    }

    private TvUserListData() {}

    static String listId(String value) {
        if (value == null) return "";
        String s = value.trim();
        if (NUMERIC.matcher(s).matches()) return s;
        return pathId(s, DOULIST_PATH, "www.douban.com", "m.douban.com", "movie.douban.com", "douban.com");
    }

    private static String pathId(String value, Pattern pattern, String... hosts) {
        try {
            URI uri = URI.create(value);
            if (!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme())) return "";
            boolean accepted = false;
            for (String h : hosts) if (h.equalsIgnoreCase(uri.getHost())) accepted = true;
            if (!accepted || uri.getUserInfo() != null) return "";
            Matcher m = pattern.matcher(uri.getPath() == null ? "" : uri.getPath());
            return m.matches() ? m.group(1) : "";
        } catch (RuntimeException e) { return ""; }
    }

    private static JSONObject json(String raw) {
        if (raw == null) return null;
        try { return new JSONObject(raw); } catch (Exception e) { return null; }
    }

    private static JSONArray array(JSONObject obj, String key) {
        return obj == null ? null : obj.optJSONArray(key);
    }

    private static String field(JSONObject obj, String key) {
        if (obj == null || obj.isNull(key)) return "";
        return obj.optString(key, "").trim();
    }

    private static String first(String... values) {
        for (String s : values) if (s != null && !s.trim().isEmpty()) return s.trim();
        return "";
    }

    private static String art(JSONObject obj) {
        if (obj == null) return "";
        JSONObject pic = obj.optJSONObject("pic");
        JSONObject cover = obj.optJSONObject("cover");
        return TvCuratedHome.normalizeDoubanImageUrl(first(field(obj, "cover_url"),
                field(pic, "normal"), field(pic, "large"), field(cover, "url"),
                cover == null ? field(obj, "cover") : ""), false);
    }

    /** Accept the discovery response shape; official collections/charts are deliberately excluded. */
    static List<ListInfo> parseDiscovery(String raw) {
        JSONObject root = json(raw);
        Map<String, ListInfo> seen = new LinkedHashMap<>();
        if (root == null) return new ArrayList<>();
        appendDiscovery(array(root, "items"), seen);
        JSONArray groups = array(root, "data");
        if (groups != null) for (int i = 0; i < groups.length(); i++)
            appendDiscovery(array(groups.optJSONObject(i), "items"), seen);
        return new ArrayList<>(seen.values());
    }

    private static void appendDiscovery(JSONArray items, Map<String, ListInfo> seen) {
        if (items == null) return;
        for (int i = 0; i < items.length(); i++) {
            JSONObject obj = items.optJSONObject(i);
            if (obj == null) continue;
            String type = first(field(obj, "type"), field(obj, "target_type"));
            // Do not turn official rankings or film subjects into user-authored lists.
            if (!"playlist".equals(type) && !"doulist".equals(type)) continue;
            String id = listId(field(obj, "id"));
            String title = field(obj, "title");
            if (id.isEmpty() || title.isEmpty() || seen.containsKey(id)) continue;
            seen.put(id, new ListInfo(id, title, art(obj), Math.max(0, obj.optInt("items_count", 0))));
        }
    }

    static List<ListInfo> parsePopularHtml(String html) {
        Map<String, ListInfo> seen = new LinkedHashMap<>();
        if (html == null || html.trim().isEmpty()) return new ArrayList<>();
        Document doc = Jsoup.parse(html, WEB);
        Element section = null;
        for (Element h : doc.select("h2,h3,h4")) {
            if (!h.text().contains("热门片单")) continue;
            for (Element p = h.parent(); p != null; p = p.parent()) {
                if (p.tagName().equals("body")) break;
                if (!p.select("a[href*=/doulist/]").isEmpty()) { section = p; break; }
            }
            if (section != null) break;
        }
        if (section == null) return new ArrayList<>();
        for (Element a : section.select("a[href*=/doulist/]")) {
            String id = listId(a.absUrl("href"));
            String title = first(a.text(), a.attr("title"));
            if (!id.isEmpty() && !title.isEmpty() && !seen.containsKey(id))
                seen.put(id, new ListInfo(id, title, "", 0));
        }
        return new ArrayList<>(seen.values());
    }

    /** Probe the unsigned mobile web route; a private Frodo endpoint is not a guaranteed API.
     * A failed category is empty, never silently replaced with unrelated official lists. */
    static List<ListInfo> discover(String category, String subjectType, int start, int count) {
        if (!CATEGORIES.containsKey(category)) return Collections.emptyList();
        if (!"movie".equals(subjectType) && !"tv".equals(subjectType)) subjectType = "";
        int offset = Math.max(0, start), limit = Math.max(1, Math.min(50, count));
        String url = MOBILE + "skynet/new_playlists?category=" + category + "&subject_type="
                + subjectType + "&start=" + offset + "&count=" + limit;
        List<ListInfo> found = parseDiscovery(TvCuratedHome.httpGet(url, WEB));
        if (!found.isEmpty() || !"all".equals(category) || !subjectType.isEmpty() || offset != 0) return found;
        return parsePopularHtml(TvCuratedHome.httpGet(WEB, "https://movie.douban.com/"));
    }

    /** Normalize both flat mobile-web items and nested content.subject posts.
     * Never use the post creation timestamp as the movie's release year. */
    static List<Cms.Video> parseVideos(String raw) {
        JSONObject root = json(raw);
        JSONArray items = array(root, "items");
        Map<String, Cms.Video> seen = new LinkedHashMap<>();
        if (items == null) return new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            JSONObject content = item.optJSONObject("content");
            JSONObject subject = content == null ? null : content.optJSONObject("subject");
            if (subject == null) subject = item.optJSONObject("subject");
            if (subject == null) subject = item.optJSONObject("target");
            boolean nested = subject != null;
            if (!nested) subject = item;
            String type = first(field(subject, "type"), field(subject, "subtype"), field(item, "target_type"), field(item, "type"));
            if (!"movie".equals(type) && !"tv".equals(type)) continue;
            String id = nested ? field(subject, "id") : first(field(item, "target_id"), field(subject, "id"));
            if (!NUMERIC.matcher(id).matches() || field(subject, "title").isEmpty() || seen.containsKey(id)) continue;
            try {
                JSONObject normalized = new JSONObject(subject.toString());
                normalized.put("id", id);
                String image = art(subject);
                if (!image.isEmpty()) normalized.put("cover", image);
                JSONObject payload = new JSONObject().put("items", new JSONArray().put(normalized));
                List<Cms.Video> one = TvCuratedHome.parseCollectionVideos(payload.toString(), "movie".equals(type));
                if (one.isEmpty()) continue;
                Cms.Video v = one.get(0);
                v.doubanId = id;
                if (v.doubanScore == null || v.doubanScore.isEmpty()) v.remarks = "movie".equals(type) ? "电影" : "剧集";
                seen.put(id, v);
            } catch (Exception ignored) {}
        }
        return new ArrayList<>(seen.values());
    }

    static List<Cms.Video> parseFilmHtml(String html, String url) {
        Map<String, Cms.Video> seen = new LinkedHashMap<>();
        if (html == null || html.trim().isEmpty()) return new ArrayList<>();
        Document doc = Jsoup.parse(html, url);
        for (Element anchor : doc.select("a[href*=movie.douban.com/subject/]")) {
            String id = pathId(anchor.absUrl("href"), SUBJECT_PATH, "movie.douban.com");
            String title = anchor.text().trim();
            if (id.isEmpty() || title.isEmpty() || seen.containsKey(id)) continue;
            Element item = anchor.closest(".doulist-item");
            if (item == null) continue;
            Cms.Video v = new Cms.Video();
            v.id = "curated:" + id;
            v.doubanId = id;
            v.title = title;
            Element img = item.selectFirst("img");
            if (img != null) v.poster = TvCuratedHome.normalizeDoubanImageUrl(
                    first(img.absUrl("data-src"), img.absUrl("src")), false);
            Element rating = item.selectFirst(".rating_nums");
            if (rating != null) v.doubanScore = rating.text().trim();
            seen.put(id, v);
        }
        return new ArrayList<>(seen.values());
    }

    static List<Cms.Video> loadPage(String id, int start) {
        id = listId(id);
        if (id.isEmpty()) return Collections.emptyList();
        int offset = Math.max(0, start);
        String endpoint = MOBILE + "doulist/" + id + "/items?start=" + offset + "&count=25&items_only=1&for_mobile=1";
        List<Cms.Video> videos = parseVideos(TvCuratedHome.httpGet(endpoint, WEB));
        if (!videos.isEmpty()) return videos;
        String url = "https://www.douban.com/doulist/" + id + "/?start=" + offset;
        return parseFilmHtml(TvCuratedHome.httpGet(url, WEB), url);
    }
}
