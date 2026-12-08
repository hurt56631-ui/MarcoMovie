package com.pilipala.marcomovie;

import android.view.KeyEvent;
import android.view.View;
import android.view.ViewParent;

/** Bounded diagnostics via AppLog. No titles, media addresses, user IDs or input content. */
final class TvRemoteTrace {
    private TvRemoteTrace() {}
    static boolean direction(int key) {
        return key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN
                || key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT;
    }

    static boolean strictTarget(View view) {
        if (view == null) return false;
        String tag = String.valueOf(view.getTag());
        return tag.startsWith("home-video:") || tag.startsWith("home-curated-")
                && !tag.equals("home-curated-hero-play")
                || tag.startsWith("home-user-list:") || tag.startsWith("home-douban-suggestion:")
                || tag.startsWith("user-video:") || tag.startsWith("detail-related-poster:");
    }

    static boolean navigationAllowed(MainActivity a, KeyEvent event) {
        return a != null && event != null && a.isTvDevice()
                && a.current != null && !a.current.player && !a.isOwnModalDialogShowing()
                && direction(event.getKeyCode());
    }

    static int nextId(View focus, int key) {
        if (focus == null) return View.NO_ID;
        switch (key) {
            case KeyEvent.KEYCODE_DPAD_UP: return focus.getNextFocusUpId();
            case KeyEvent.KEYCODE_DPAD_DOWN: return focus.getNextFocusDownId();
            case KeyEvent.KEYCODE_DPAD_LEFT: return focus.getNextFocusLeftId();
            case KeyEvent.KEYCODE_DPAD_RIGHT: return focus.getNextFocusRightId();
            default: return View.NO_ID;
        }
    }

    // Restrict this to the explicit poster graph, never take over player, IME or reading mode.
    static boolean moveExplicit(MainActivity a, KeyEvent event) {
        if (!navigationAllowed(a, event)) return false;
        View from = a.getCurrentFocus();
        if (!strictTarget(from)) return false;
        ViewParent parent = from.getParent();
        while (parent != null && parent != a.scroll) parent = parent.getParent();
        if (parent != a.scroll) return false;
        if (event.getAction() != KeyEvent.ACTION_DOWN) return true;
        int id = nextId(from, event.getKeyCode());
        View target = id == View.NO_ID ? null : a.root.findViewById(id);
        if (!TvOrderedFocus.eligible(target) || !target.isAttachedToWindow()) {
            note(a, "blocked missing link", from, target);
            return true;
        }
        if (target != from) target.requestFocus();
        note(a, "explicit grid link", from, target);
        return true;
    }

    private static boolean enabled(MainActivity a) {
        return a != null && a.isTvDevice() && !a.privateMode && a.current != null
                && !a.current.player && !a.isOwnModalDialogShowing();
    }

    private static String describe(View v) {
        if (v == null) return "-";
        String tag = String.valueOf(v.getTag());
        // Keep only safe structural labels, not data-bearing suffixes. Stable ID ties records together.
        int colon = tag.indexOf(':');
        String type = colon >= 0 ? tag.substring(0, colon) : tag;
        if (!type.matches("(home|nav|detail|db|person|user-video|source-switcher|primary)[a-zA-Z0-9_-]{0,48}"))
            type = v.getClass().getSimpleName();
        String position = "";
        // Public UI position only: do not log database IDs or provider identifiers.
        if (tag.startsWith("home-video:") || tag.startsWith("home-curated-")
                || tag.startsWith("home-douban-suggestion:") || tag.startsWith("home-user-list:")) {
            int last = tag.lastIndexOf(':');
            String tail = last < 0 ? "" : tag.substring(last + 1);
            if (tail.matches("[0-9]{1,5}")) position = "[" + tail + "]";
        }
        return type + position + "#" + v.getId();
    }

    static void key(MainActivity a, KeyEvent event, View before, int expected, View after, boolean handled) {
        if (!enabled(a)) return;
        AppLog.i("TvRemote", KeyEvent.keyCodeToString(event.getKeyCode()) + " action="
                + event.getAction() + " repeat=" + event.getRepeatCount()
                + " device=" + event.getDeviceId() + " down=" + event.getDownTime()
                + " t=" + event.getEventTime() + " from=" + describe(before)
                + " expected=" + expected + " actual=" + describe(after) + " handled=" + handled);
    }

    static void note(MainActivity a, String reason, View from, View to) {
        if (enabled(a)) AppLog.i("TvRemote", reason + " " + describe(from) + " -> " + describe(to));
    }

    static void focus(MainActivity a, View focused) {
        if (enabled(a) && strictTarget(focused)) AppLog.i("TvRemote", "focus " + describe(focused));
    }

    static void scroll(MainActivity a, View focused, int row, int target, int previous) {
        if (enabled(a)) AppLog.i("TvRemote", "row " + describe(focused)
                + " top=" + row + " cardH=" + focused.getHeight() + " target=" + target
                + " oldGoal=" + previous + " delta=" + (target - previous));
    }
}
