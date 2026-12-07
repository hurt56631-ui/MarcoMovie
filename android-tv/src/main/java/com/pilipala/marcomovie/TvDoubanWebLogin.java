package com.pilipala.marcomovie;

import android.net.Uri;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;

/** The actual Douban HTTPS page owns all password, SMS and verification-code input. */
final class TvDoubanWebLogin {
    private static final String LOGIN =
            "https://accounts.douban.com/passport/login?redir=https%3A%2F%2Fm.douban.com%2Fmovie%2F";
    private static final String MOVIE = "https://m.douban.com/movie/";
    private static final String API = "https://m.douban.com/rexxar/api/v2/movie/suggestion";

    private TvDoubanWebLogin() {}

    static boolean officialPage(String url) {
        if (url == null) return false;
        try {
            Uri uri = Uri.parse(url);
            String host = uri.getHost();
            return "https".equalsIgnoreCase(uri.getScheme())
                    && uri.getUserInfo() == null && (uri.getPort() == -1 || uri.getPort() == 443)
                    && ("accounts.douban.com".equalsIgnoreCase(host)
                            || "www.douban.com".equalsIgnoreCase(host)
                            || "m.douban.com".equalsIgnoreCase(host)
                            || "movie.douban.com".equalsIgnoreCase(host));
        } catch (RuntimeException invalid) { return false; }
    }

    private static boolean signedIn(String session) {
        if (session == null) return false;
        for (String field : session.split(";")) {
            String pair = field.trim();
            if (pair.startsWith("dbcl2=") && pair.length() > 6
                    && !pair.equals("dbcl2=\"\"")) return true;
        }
        return false;
    }

    static void open(MainActivity a) {
        if (a.privateMode || a.isFinishing()) return;
        final WebView web;
        try {
            web = new WebView(a);
        } catch (Throwable unavailable) {
            a.toast("系统 WebView 不可用，可在手动配置中导入本人会话");
            return;
        }
        final Button[] done = new Button[1];
        TvRemoteDialog dialog = new TvRemoteDialog(a) {
            @Override public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_MENU) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN && done[0] != null)
                        done[0].requestFocus();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        };
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout root = a.vertical();
        root.setPadding(a.dp(12), a.dp(8), a.dp(12), a.dp(8));
        root.addView(a.text("豆瓣官方网页 · 登录后选择「使用当前登录」", 16, MainActivity.WHITE));
        root.addView(a.text("仅在豆瓣网页输入验证码或密码。遥控器菜单键返回上方按钮。", 13, MainActivity.MUTED));
        LinearLayout controls = a.row();
        done[0] = a.button("使用当前登录", "douban-web-use", () -> {
            if (a.privateMode || !officialPage(web.getUrl())) return;
            // Only the current app-owned WebView session for the exact destination URL.
            // No access to other apps' browsers, no JavaScript cookie or password scraping.
            String session = CookieManager.getInstance().getCookie(API);
            if (!signedIn(session)) {
                a.toast("尚未检测到豆瓣登录，请先在网页完成登录");
                web.loadUrl(MOVIE);
                return;
            }
            TvDoubanAccount.acceptWebLogin(a, session);
            dialog.dismiss();
        });
        Button retry = a.button("重新打开登录", "douban-web-retry", () -> web.loadUrl(LOGIN));
        Button close = a.button("关闭", "douban-web-close", dialog::dismiss);
        for (Button b : new Button[] {done[0], retry, close}) {
            TvGlassControls.apply(a, b, false, false);
            TvFeaturedLists.addControl(a, controls, b);
        }
        root.addView(controls);
        web.setId(View.generateViewId());
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setSaveFormData(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return !officialPage(url);
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return request.isForMainFrame() && !officialPage(request.getUrl().toString());
            }
            @Override public void onReceivedSslError(WebView view, android.webkit.SslErrorHandler handler,
                    android.net.http.SslError error) {
                handler.cancel();
            }
        });
        root.addView(web, new LinearLayout.LayoutParams(-1, 0, 1f));
        TvFeaturedLists.wireControls(a, controls, web, false);
        web.setNextFocusUpId(done[0].getId());
        dialog.setContentView(root);
        dialog.setOnDismissListener(d -> {
            web.stopLoading();
            root.removeView(web);
            web.destroy();
        });
        Window window = dialog.getWindow();
        if (window != null) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        if (window != null) window.setLayout(-1, -1);
        web.loadUrl(LOGIN);
        web.requestFocus();
    }
}
