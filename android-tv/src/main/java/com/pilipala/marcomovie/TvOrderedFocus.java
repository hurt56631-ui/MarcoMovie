package com.pilipala.marcomovie;

import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Explicit TV focus graph: one directional press crosses at most one visible row. */
final class TvOrderedFocus {
    private TvOrderedFocus() {}

    static boolean eligible(View view) {
        if (view == null || !view.isFocusable() || !view.isEnabled()) return false;
        for (View node = view; node != null; ) {
            if (node.getVisibility() != View.VISIBLE) return false;
            if (node != view && node instanceof ViewGroup
                    && ((ViewGroup) node).getDescendantFocusability()
                            == ViewGroup.FOCUS_BLOCK_DESCENDANTS) return false;
            node = node.getParent() instanceof View ? (View) node.getParent() : null;
        }
        return true;
    }

    static void row(List<List<View>> rows, View... candidates) {
        row(rows, Arrays.asList(candidates));
    }

    static void row(List<List<View>> rows, List<? extends View> candidates) {
        List<View> available = new ArrayList<>();
        for (View item : candidates) {
            if (!eligible(item)) continue;
            if (item.getId() == View.NO_ID) item.setId(View.generateViewId());
            available.add(item);
        }
        if (!available.isEmpty()) rows.add(available);
    }

    private static void collect(View node, List<View> items) {
        if (node == null || node.getVisibility() != View.VISIBLE) return;
        if (eligible(node) && (!(node instanceof ViewGroup) || node.isClickable())) {
            items.add(node);
            return;
        }
        if (node instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) node;
            for (int i = 0; i < group.getChildCount(); i++) collect(group.getChildAt(i), items);
        }
    }

    static void tree(List<List<View>> rows, View node) {
        if (node == null || node.getVisibility() != View.VISIBLE) return;
        if (eligible(node) && (!(node instanceof ViewGroup) || node.isClickable())) {
            row(rows, node);
        } else if (node instanceof LinearLayout
                && ((LinearLayout) node).getOrientation() == LinearLayout.HORIZONTAL) {
            List<View> items = new ArrayList<>();
            collect(node, items);
            row(rows, items);
        } else if (node instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) node;
            for (int i = 0; i < group.getChildCount(); i++) tree(rows, group.getChildAt(i));
        }
    }

    static int column(int index, int size) {
        return Math.max(0, Math.min(index, size - 1));
    }

    static void wire(List<List<View>> rows) {
        for (int r = 0; r < rows.size(); r++) {
            List<View> current = rows.get(r);
            for (int c = 0; c < current.size(); c++) {
                View view = current.get(c);
                view.setNextFocusLeftId(current.get(column(c - 1, current.size())).getId());
                view.setNextFocusRightId(current.get(column(c + 1, current.size())).getId());
                List<View> above = r == 0 ? null : rows.get(r - 1);
                List<View> below = r + 1 == rows.size() ? null : rows.get(r + 1);
                view.setNextFocusUpId(above == null ? view.getId() : above.get(column(c, above.size())).getId());
                view.setNextFocusDownId(below == null ? view.getId() : below.get(column(c, below.size())).getId());
            }
        }
    }
}
