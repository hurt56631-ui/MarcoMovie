package com.pilipala.marcomovie;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** Non-executing import adapter for user-supplied Hiker movie rules. */
final class HikerRules {
    private static final String API_PREFIX = "csp_HikerRule_";
    private static final String MARKER = "_mm_hikerRule";
    private static final String[] INLINE_MARKERS = {"￥home_rule_v2￥", "￥home_rule￥"};
    private static final String[] URL_MARKERS = {"￥home_rule_url￥", "￥home_sub￥"};

    private HikerRules() {}

    private static String afterMarker(String input, String[] markers) {
        for (String marker : markers) {
            int index = input.indexOf(marker);
            if (index >= 0) return input.substring(index + marker.length()).trim();
        }
        return null;
    }

    static String unwrapSubscription(String input) throws IOException {
        if (input.startsWith("{") || input.startsWith("[")) return input;
        String payload = afterMarker(input, URL_MARKERS);
        if (payload == null) {
            // Only the documented, fetch-only cloud share form is allowed.
            // Never execute the import script, even when a source requests it.
            int marker = input.indexOf("@import=js:");
            if (marker < 0) return input;
            if (!input.substring(marker + "@import=js:".length()).trim().matches("fetch\\(input\\)\\s*;?")) {
                throw new IOException("不支持执行海阔云口令中的任意脚本");
            }
            String prefix = input.substring(0, marker);
            payload = prefix.substring(prefix.lastIndexOf('\n') + 1).trim();
        }
        if (!Cms.isHttp(payload) || payload.contains("@import=") || payload.contains("\n")
                || payload.contains("\r")) {
            throw new IOException("海阔订阅仅支持直接 HTTP(S) JSON 地址");
        }
        return payload;
    }

    static boolean isInlineInput(String input) {
        if (input == null) return false;
        String text = input.trim();
        if (text.startsWith("{") || text.startsWith("[")) {
            return text.contains("\"title\"")
                    && (text.contains("\"find_rule\"") || text.contains("\"searchFind\""))
                    && !text.contains("\"_mm_hikerRule\"");
        }
        return afterMarker(text, INLINE_MARKERS) != null || text.startsWith("base64://@");
    }

    static boolean isApi(String api) {
        return api != null && api.startsWith(API_PREFIX);
    }

    static boolean isSite(Cms.Site site) {
        return site != null
                && site.type == 3
                && isApi(site.api)
                && site.ext instanceof JSONObject
                && isRule(((JSONObject) site.ext).optJSONObject(MARKER))
                && !site.isExtTooLarge();
    }

    static JSONObject rule(Cms.Site site) {
        if (!isSite(site)) throw new IllegalArgumentException("Invalid Hiker source");
        return ((JSONObject) site.ext).optJSONObject(MARKER);
    }

    static String inlineOrigin(Cms.Config config) throws Exception {
        if (config == null || config.sites.isEmpty()) return "";
        java.util.List<String> keys = new java.util.ArrayList<>();
        for (Cms.Site site : config.sites) {
            if (!isSite(site)) return "";
            keys.add(site.key);
        }
        java.util.Collections.sort(keys);
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(keys.toString().getBytes(StandardCharsets.UTF_8));
        StringBuilder origin = new StringBuilder("hiker://import/");
        for (int i = 0; i < 12; i++) {
            origin.append(String.format(Locale.ROOT, "%02x", digest[i] & 255));
        }
        return origin.toString();
    }

    private static boolean isRule(JSONObject rule) {
        return rule != null && !rule.has("sites") && !rule.has("api")
                && !rule.optString("title", "").trim().isEmpty()
                && (rule.opt("find_rule") instanceof String || rule.opt("searchFind") instanceof String)
                && (rule.opt("url") instanceof String || rule.opt("search_url") instanceof String);
    }

    static String canonicalize(String input) throws Exception {
        if (!isInlineInput(input)) return null;
        String text = input.trim();
        boolean json = text.startsWith("{") || text.startsWith("[");
        String payload = json ? null : afterMarker(text, INLINE_MARKERS);
        boolean explicit = payload != null || text.startsWith("base64://@");
        if (payload != null) text = payload;
        if (text.startsWith("base64://")) {
            String encoded = text.substring("base64://".length()).trim();
            if (encoded.startsWith("@")) {
                int end = encoded.indexOf('@', 1);
                if (end < 0) throw new IOException("海阔分享口令格式不完整");
                encoded = encoded.substring(end + 1).trim();
            }
            if (encoded.isEmpty() || !encoded.matches("[A-Za-z0-9+/=_\\-\\s]+"))
                throw new IOException("海阔分享口令不是有效 Base64");
            byte[] bytes = encoded.getBytes(StandardCharsets.US_ASCII);
            text = Cms.decodeBase64Range(bytes, 0, bytes.length).trim();
        }
        if (!text.startsWith("{") && !text.startsWith("[")) {
            if (explicit) throw new IOException("仅支持未加密的海阔 JSON 规则");
            return null;
        }
        JSONArray rules;
        if (text.startsWith("[")) {
            rules = new JSONArray(text);
            if (rules.length() == 0 || !isRule(rules.optJSONObject(0))) {
                if (explicit) throw new IOException("海阔合集没有可识别规则");
                return null;
            }
        } else {
            JSONObject single = new JSONObject(text);
            if (!isRule(single)) {
                if (explicit) throw new IOException("海阔规则缺少影视解析字段");
                return null;
            }
            rules = new JSONArray().put(single);
        }
        if (rules.length() > 100) throw new IOException("单次最多导入 100 条海阔规则");
        JSONArray sites = new JSONArray();
        HashSet<String> seen = new HashSet<>();
        for (int i = 0; i < rules.length(); i++) {
            JSONObject rule = rules.optJSONObject(i);
            if (!isRule(rule)) throw new IOException("海阔合集第 " + (i + 1) + " 条规则格式不支持");
            JSONObject ext = new JSONObject().put(MARKER, rule);
            if (ext.toString().length() > Cms.Site.MAX_EXT_SIZE)
                throw new IOException("海阔规则过大：" + rule.optString("title"));
            String title = rule.optString("title").trim();
            String identity = title + "\n" + rule.optString("url") + "\n" + rule.optString("search_url");
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
            StringBuilder key = new StringBuilder("hiker_");
            for (int n = 0; n < 12; n++) key.append(String.format(Locale.ROOT, "%02x", digest[n] & 255));
            if (!seen.add(key.toString())) continue;
            sites.put(new JSONObject()
                    .put("key", key.toString())
                    .put("name", title)
                    .put("group", "海阔影视")
                    .put("type", 3)
                    .put("api", API_PREFIX + key.substring(6) + ".js")
                    .put("searchable", rule.optString("search_url").trim().isEmpty()
                            || rule.optString("searchFind").trim().isEmpty() ? 0 : 1)
                    .put("ext", ext));
        }
        String canonical = new JSONObject().put("sites", sites).toString();
        if (Cms.utf8ByteLength(canonical) > Cms.MAX_JSON)
            throw new IOException("海阔合集转换后超过配置大小限制");
        return canonical;
    }
}
