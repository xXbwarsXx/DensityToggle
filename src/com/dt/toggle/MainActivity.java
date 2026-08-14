package com.dt.toggle;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Main watch screen, Material 3 expressive style (see Ui.java).
 *
 * v5.9: the manual shrink workflow is gone - the app is auto-first. The only
 * manual control left is a "Restore to stock" pill that appears while the
 * screen is actually shrunk, as the escape hatch that doesn't need adb.
 * Keyboard (full-size typing) behaviour is configured per app in the picker.
 *
 * No anonymous inner classes anywhere in this project - R8 8.2.2 (build-tools
 * 34.0.0) crashes dexing them. The activity is its own OnClickListener /
 * OnLongClickListener and dispatches on the view's tag.
 */
public class MainActivity extends Activity
        implements View.OnClickListener, View.OnLongClickListener {

    private static final String TAG_AUTO = "auto";
    private static final String TAG_PICK = "pick";
    private static final String TAG_REACH = "reach";
    private static final String TAG_RESTORE = "restore";
    /** Step buttons are tagged "step:<delta>" - only the auto default now. */
    private static final String TAG_STEP = "step:";
    /** Reach transparency steppers are tagged "ralpha:<delta-percent>". */
    private static final String TAG_RALPHA = "ralpha:";

    /** Long-pressing a step button multiplies its delta by this. */
    private static final int HOLD_MULTIPLIER = 5;

    private TextView bigValue;
    private TextView stateLine;
    private TextView autoBtn;
    private TextView pickBtn;
    private TextView reachBtn;
    private TextView restoreBtn;
    private TextView autoValue;
    private TextView reachAlphaValue;
    private LinearLayout reachAlphaCard;
    private TextView diag;

    private int stock = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(Ui.dp(this, 20), Ui.dp(this, 30),
                Ui.dp(this, 20), Ui.dp(this, 40));

        // ---- header: current density, big ----------------------------------
        root.addView(Ui.label(this, "Density Toggle", 11, Ui.MUTED));

        bigValue = Ui.label(this, "", 32, Ui.ON_BG);
        bigValue.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        root.addView(bigValue, rowLp(2));

        stateLine = Ui.label(this, "", 11, Ui.MUTED);
        root.addView(stateLine);

        // ---- auto -----------------------------------------------------------
        autoBtn = Ui.pill(this, "Auto");
        autoBtn.setTag(TAG_AUTO);
        autoBtn.setOnClickListener(this);
        root.addView(autoBtn, rowLp(16));

        LinearLayout autoCard = Ui.card(this);
        autoCard.addView(Ui.label(this, "Auto size · default", 11, Ui.MUTED));
        autoValue = new TextView(this);
        autoCard.addView(stepperRow(autoValue), rowLp(6));
        root.addView(autoCard, rowLp(10));

        pickBtn = Ui.pill(this, "Choose apps");
        pickBtn.setTag(TAG_PICK);
        pickBtn.setOnClickListener(this);
        Ui.stylePill(pickBtn, Ui.SURFACE_HIGH, Ui.ON_BG);
        root.addView(pickBtn, rowLp(10));

        // Subtle divider: the auto/density group ends here, Reach begins.
        View divider = new View(this);
        divider.setBackgroundColor(0x26FFFFFF);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                Ui.dp(this, 96), Math.max(1, Ui.dp(this, 1)));
        divLp.topMargin = Ui.dp(this, 16);
        divLp.gravity = Gravity.CENTER_HORIZONTAL;
        root.addView(divider, divLp);

        reachBtn = Ui.pill(this, "Reach button");
        reachBtn.setTag(TAG_REACH);
        reachBtn.setOnClickListener(this);
        root.addView(reachBtn, rowLp(14));

        reachAlphaCard = Ui.card(this);
        reachAlphaCard.addView(Ui.label(this, "Reach button transparency", 11, Ui.MUTED));
        reachAlphaValue = new TextView(this);
        reachAlphaCard.addView(alphaStepperRow(reachAlphaValue), rowLp(6));
        root.addView(reachAlphaCard, rowLp(10));

        // ---- escape hatch: only visible while actually shrunk --------------
        restoreBtn = Ui.pill(this, "Restore to stock");
        restoreBtn.setTag(TAG_RESTORE);
        restoreBtn.setOnClickListener(this);
        Ui.stylePill(restoreBtn, Ui.PRIMARY_DIM, Ui.ON_PRIMARY_DIM);
        restoreBtn.setVisibility(View.GONE);
        root.addView(restoreBtn, rowLp(14));

        TextView hint = Ui.label(this,
                "Sizes and keyboard behaviour are\nper app in Choose apps\nHold − / + for bigger steps",
                9, Ui.MUTED);
        root.addView(hint, rowLp(10));

        // ---- diagnostics ----------------------------------------------------
        diag = Ui.label(this, "", 10, Ui.MUTED);
        root.addView(diag, rowLp(6));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        scroll.addView(root);
        setContentView(scroll);
    }

    // -------------------------------------------------------------- dispatch

    @Override
    public void onClick(View v) {
        Object raw = v.getTag();
        if (!(raw instanceof String)) {
            return;
        }
        String tag = (String) raw;

        if (TAG_AUTO.equals(tag)) {
            toggleAuto();
        } else if (TAG_REACH.equals(tag)) {
            Prefs.setReachMode(this, (Prefs.reachMode(this) + 1) % 3);
        } else if (TAG_PICK.equals(tag)) {
            startActivity(new Intent(this, AppPickerActivity.class));
            return;
        } else if (TAG_RESTORE.equals(tag)) {
            Density.reset();
            Prefs.setAutoShrunk(this, false);
            Prefs.setAutoPkg(this, "");
            Prefs.setAppliedDpi(this, -1);
            Prefs.setKbPaused(this, false);
        } else if (tag.startsWith(TAG_STEP)) {
            step(tag, 1);
        } else if (tag.startsWith(TAG_RALPHA)) {
            stepAlpha(tag);
        }
        refresh();
    }

    @Override
    public boolean onLongClick(View v) {
        Object raw = v.getTag();
        if (raw instanceof String && ((String) raw).startsWith(TAG_STEP)) {
            step((String) raw, HOLD_MULTIPLIER);
            refresh();
            return true;
        }
        return false;
    }

    private void stepAlpha(String tag) {
        try {
            int delta = Integer.parseInt(tag.substring(TAG_RALPHA.length()));
            Prefs.setReachAlpha(this, Prefs.reachAlpha(this) + delta);
        } catch (NumberFormatException ignored) {
            // malformed tag, nothing to do
        }
    }

    /** A compact [-] NN% [+] row for the Reach chip opacity. */
    private LinearLayout alphaStepperRow(TextView value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int size = Ui.dp(this, 44);

        TextView minus = Ui.circleButton(this, "−");
        minus.setTag(TAG_RALPHA + "-10");
        minus.setOnClickListener(this);
        row.addView(minus, new LinearLayout.LayoutParams(size, size));

        value.setTextSize(20);
        value.setTypeface(Ui.medium());
        value.setTextColor(Ui.ON_BG);
        value.setGravity(Gravity.CENTER);
        row.addView(value, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView plus = Ui.circleButton(this, "+");
        plus.setTag(TAG_RALPHA + "10");
        plus.setOnClickListener(this);
        row.addView(plus, new LinearLayout.LayoutParams(size, size));
        return row;
    }

    /** Recursively enable/disable a card's controls (for greyed-out state). */
    private void setCardEnabled(LinearLayout card, boolean enabled) {
        card.setAlpha(enabled ? 1f : 0.35f);
        for (int i = 0; i < card.getChildCount(); i++) {
            View child = card.getChildAt(i);
            child.setEnabled(enabled);
            if (child instanceof LinearLayout) {
                LinearLayout inner = (LinearLayout) child;
                for (int j = 0; j < inner.getChildCount(); j++) {
                    inner.getChildAt(j).setEnabled(enabled);
                }
            }
        }
    }

    private void step(String tag, int multiplier) {
        String[] parts = tag.split(":");
        if (parts.length != 2) {
            return;
        }
        try {
            bump(Integer.parseInt(parts[1]) * multiplier);
        } catch (NumberFormatException ignored) {
            // malformed tag, nothing to do
        }
    }

    // -------------------------------------------------------------- ui bits

    /** A compact [-] value [+] row that fits inside the round screen. */
    private LinearLayout stepperRow(TextView value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        int size = Ui.dp(this, 44);

        TextView minus = Ui.circleButton(this, "−");
        minus.setTag(TAG_STEP + "-10");
        minus.setOnClickListener(this);
        minus.setOnLongClickListener(this);
        row.addView(minus, new LinearLayout.LayoutParams(size, size));

        value.setTextSize(20);
        value.setTypeface(Ui.medium());
        value.setTextColor(Ui.ON_BG);
        value.setGravity(Gravity.CENTER);
        row.addView(value, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView plus = Ui.circleButton(this, "+");
        plus.setTag(TAG_STEP + "10");
        plus.setOnClickListener(this);
        plus.setOnLongClickListener(this);
        row.addView(plus, new LinearLayout.LayoutParams(size, size));

        return row;
    }

    /** Full-width row params with a top margin. */
    private LinearLayout.LayoutParams rowLp(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, topDp);
        return lp;
    }

    // --------------------------------------------------------------- logic

    private int current() {
        return getResources().getDisplayMetrics().densityDpi;
    }

    private int stock() {
        if (stock > 0) {
            return stock;
        }
        int p = Density.physicalDensity();
        if (p > 0) {
            stock = p;
            Prefs.setStock(this, p);
            return p;
        }
        return Prefs.stock(this, current());
    }

    private boolean isShrunk() {
        return current() < stock();
    }

    /** Adjust the default auto size, retuning a live auto shrink if needed. */
    private void bump(int delta) {
        int v = Prefs.clamp(Prefs.autoDpi(this) + delta);
        Prefs.setAutoDpi(this, v);
        if (Prefs.autoShrunk(this)) {
            String pkg = Prefs.autoPkg(this);
            int want = pkg.length() == 0 ? v : Prefs.dpiFor(this, pkg);
            if (want != Prefs.appliedDpi(this) && Density.set(want)) {
                Prefs.setAppliedDpi(this, want);
            }
        }
    }

    /**
     * We hold WRITE_SECURE_SETTINGS, so the accessibility service can be switched
     * on from here instead of sending you into watch settings. If the write is
     * refused, fall back to opening the settings screen.
     */
    private void toggleAuto() {
        boolean want = !Prefs.serviceEnabled(this);
        if (!Prefs.setServiceEnabled(this, want)) {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                Toast.makeText(this, "Enable Density Toggle here", Toast.LENGTH_LONG).show();
            } catch (Throwable t) {
                Toast.makeText(this, "Cannot open accessibility settings",
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        refresh();
    }

    private void refresh() {
        int cur = current();
        int st = stock();
        boolean shrunk = isShrunk();

        bigValue.setText(String.valueOf(cur));
        if (shrunk) {
            stateLine.setText(Prefs.autoShrunk(this)
                    ? "shrunk by auto · stock " + st
                    : "shrunk · stock " + st);
            stateLine.setTextColor(Ui.PRIMARY);
        } else {
            stateLine.setText("dpi · stock " + st);
            stateLine.setTextColor(Ui.MUTED);
        }

        autoValue.setText(String.valueOf(Prefs.autoDpi(this)));

        boolean on = Prefs.serviceEnabled(this);
        int n = Prefs.watched(this).size();
        autoBtn.setText(on ? "Auto · on" : "Auto · off");
        Ui.stylePill(autoBtn, on ? Ui.PRIMARY : Ui.SURFACE_HIGH,
                on ? Ui.ON_PRIMARY : Ui.ON_BG);
        pickBtn.setText(n == 0 ? "Choose apps" : "Choose apps · " + n);

        int rm = Prefs.reachMode(this);
        if (rm == Prefs.REACH_ALL) {
            reachBtn.setText("Reach button · all apps");
            Ui.stylePill(reachBtn, Ui.PRIMARY, Ui.ON_PRIMARY);
        } else if (rm == Prefs.REACH_WATCHED) {
            reachBtn.setText("Reach button · shrunk apps");
            Ui.stylePill(reachBtn, Ui.PRIMARY_DIM, Ui.ON_PRIMARY_DIM);
        } else {
            reachBtn.setText("Reach button · off");
            Ui.stylePill(reachBtn, Ui.SURFACE_HIGH, Ui.ON_BG);
        }
        reachAlphaValue.setText(Prefs.reachAlpha(this) + "%");
        setCardEnabled(reachAlphaCard, rm != Prefs.REACH_OFF);

        restoreBtn.setVisibility(shrunk ? View.VISIBLE : View.GONE);

        if (Density.lastError.length() > 0) {
            diag.setTextColor(Ui.ERROR);
            diag.setText("FAILED\n" + Density.lastError);
        } else if (on && n == 0) {
            diag.setTextColor(Ui.WARN);
            diag.setText("Auto is on but no apps chosen");
        } else if (Density.lastMethod.length() > 0) {
            diag.setTextColor(Ui.MUTED);
            diag.setText("via " + Density.lastMethod + "  |  " + n + " app(s)");
        } else {
            diag.setTextColor(Ui.MUTED);
            diag.setText(n + " app(s) watched");
        }
    }
}
