package com.dt.toggle;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Hand-rolled Material 3 expressive styling shared by both screens: pill
 * buttons, rounded tonal cards, circular steppers, the baseline M3 dark
 * palette. Everything is built in code - this project has no layout/style
 * resource pipeline and no support libraries (see CLAUDE.md).
 *
 * No anonymous classes anywhere in this file - CLAUDE.md invariant 2.
 */
public final class Ui {

    // Material 3 baseline dark scheme on AMOLED black.
    public static final int BG             = 0xFF000000;
    public static final int ON_BG          = 0xFFE6E0E9;
    public static final int MUTED          = 0xFF938F99;
    public static final int SURFACE        = 0xFF1D1B20; // cards
    public static final int SURFACE_HIGH   = 0xFF36343B; // tonal buttons
    public static final int PRIMARY        = 0xFFD0BCFF;
    public static final int ON_PRIMARY     = 0xFF381E72;
    public static final int PRIMARY_DIM    = 0xFF4F378B; // primary container
    public static final int ON_PRIMARY_DIM = 0xFFEADDFF;
    public static final int ERROR          = 0xFFF2B8B5;
    public static final int WARN           = 0xFFFFB77C;

    private static final int RIPPLE = 0x33FFFFFF;

    private Ui() {
    }

    public static int dp(Context c, int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics());
    }

    public static Typeface medium() {
        return Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    /** Plain rounded rectangle, for card backgrounds. */
    public static GradientDrawable roundBg(Context c, int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    /** Stadium-shaped background with a ripple, for pill buttons. */
    public static RippleDrawable pillBg(Context c, int color) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(c, 26));
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(dp(c, 26));
        return new RippleDrawable(ColorStateList.valueOf(RIPPLE), shape, mask);
    }

    /** Circular background with a ripple, for the +/- stepper buttons. */
    public static RippleDrawable circleBg(Context c, int color) {
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.OVAL);
        shape.setColor(color);
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(0xFFFFFFFF);
        return new RippleDrawable(ColorStateList.valueOf(RIPPLE), shape, mask);
    }

    /** Full-width pill button; caller sets tag, listener and colors. */
    public static TextView pill(Context c, String text) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(14);
        t.setTypeface(medium());
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(c, 48));
        t.setPadding(dp(c, 16), dp(c, 10), dp(c, 16), dp(c, 10));
        t.setClickable(true);
        t.setFocusable(true);
        return t;
    }

    /** Recolour a pill, e.g. when its state (SHRINK/RESTORE, ON/OFF) flips. */
    public static void stylePill(TextView t, int bg, int fg) {
        t.setBackground(pillBg(t.getContext(), bg));
        t.setTextColor(fg);
    }

    /** Round +/- button; caller sets tag, listeners and layout size. */
    public static TextView circleButton(Context c, String text) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(18);
        t.setTypeface(medium());
        t.setTextColor(ON_BG);
        t.setGravity(Gravity.CENTER);
        t.setBackground(circleBg(c, SURFACE_HIGH));
        t.setClickable(true);
        t.setFocusable(true);
        return t;
    }

    /** Centered text of a given size and colour. */
    public static TextView label(Context c, String text, int sp, int color) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    /** Rounded tonal card holding a labelled control group. */
    public static LinearLayout card(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER_HORIZONTAL);
        l.setBackground(roundBg(c, SURFACE, 22));
        int p = dp(c, 12);
        l.setPadding(p, p, p, p);
        return l;
    }
}
