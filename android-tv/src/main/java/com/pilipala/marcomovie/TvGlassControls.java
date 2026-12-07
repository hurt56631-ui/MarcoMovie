package com.pilipala.marcomovie;

import android.graphics.drawable.GradientDrawable;
import android.widget.Button;

/** Lightweight frosted-glass appearance without GPU blur on first-generation TVs. */
final class TvGlassControls {
    private TvGlassControls() {}

    static void apply(MainActivity a, Button button, boolean selected, boolean transparent) {
        button.setOnFocusChangeListener((v, focused) -> paint(a, button, focused, selected, transparent));
        paint(a, button, button.hasFocus(), selected, transparent);
    }

    private static void paint(MainActivity a, Button b, boolean focused, boolean selected, boolean transparent) {
        int left = b.getPaddingLeft(), top = b.getPaddingTop(), right = b.getPaddingRight(), bottom = b.getPaddingBottom();
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(a.dp(20));
        bg.setColor(focused ? 0x66ffffff : transparent ? 0x00000000
                : selected ? 0x556e98ce : 0x28ffffff);
        bg.setStroke(a.dp(focused ? 2 : 1), focused ? 0xd9ffffff
                : transparent ? 0x00000000 : 0x30ffffff);
        b.setBackground(bg);
        b.setTextColor(MainActivity.WHITE);
        b.setPadding(left, top, right, bottom);
    }
}
