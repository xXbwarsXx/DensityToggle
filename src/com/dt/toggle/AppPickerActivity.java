package com.dt.toggle;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pick which apps trigger the automatic shrink, and set a density per app.
 *
 * Each app is a rounded card: tap the name to toggle it, and a [-] value [+]
 * stepper appears for its own density. Apps without an explicit value follow
 * the default from the main screen (shown dimmed); holding the value clears
 * the override.
 *
 * NOTE: no anonymous inner classes anywhere in this project. R8 8.2.2 (shipped
 * in build-tools 34.0.0) crashes with a null-String NPE when dexing them.
 * Listeners are implemented on the class itself and dispatched by view tag.
 */
public class AppPickerActivity extends Activity
        implements View.OnClickListener, View.OnLongClickListener {

    /** Name rows are tagged "app:<pkg>". */
    private static final String TAG_APP = "app:";
    /** Step buttons are tagged "dpi:<pkg>:<delta>". */
    private static final String TAG_DPI = "dpi:";
    /** Value labels are tagged "rst:<pkg>"; long-press resets to default. */
    private static final String TAG_RESET = "rst:";
    /** Keyboard chips are tagged "kb:<pkg>"; tap flips lift vs stay-shrunk. */
    private static final String TAG_KB = "kb:";
    /** Reach chips are tagged "rch:<pkg>"; tap flips the button for this app. */
    private static final String TAG_RCH = "rch:";

    private static final int HOLD_MULTIPLIER = 5;

    private final Set<String> selected = new HashSet<String>();
    private final HashMap<String, String> labels = new HashMap<String, String>();
    private final HashMap<String, LinearLayout> cards = new HashMap<String, LinearLayout>();
    private final HashMap<String, TextView> names = new HashMap<String, TextView>();
    private final HashMap<String, TextView> values = new HashMap<String, TextView>();
    private final HashMap<String, View> steppers = new HashMap<String, View>();
    private final HashMap<String, TextView> kbChips = new HashMap<String, TextView>();
    private final HashMap<String, TextView> rchChips = new HashMap<String, TextView>();

    /** Named, not anonymous - see class comment. */
    static class LabelComparator implements Comparator<Entry> {
        @Override
        public int compare(Entry a, Entry b) {
            return a.label.compareToIgnoreCase(b.label);
        }
    }

    static class Entry {
        String label;
        String pkg;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        selected.addAll(Prefs.watched(this));

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(Ui.dp(this, 16), Ui.dp(this, 28),
                Ui.dp(this, 16), Ui.dp(this, 40));

        TextView title = Ui.label(this, "Auto apps", 14, Ui.ON_BG);
        title.setTypeface(Ui.medium());
        list.addView(title);

        list.addView(Ui.label(this,
                "Tap an app to auto-shrink it\nwhile it is on screen",
                10, Ui.MUTED), rowLp(4));

        List<Entry> apps = launchableApps();
        for (int i = 0; i < apps.size(); i++) {
            addRow(list, apps.get(i));
        }

        list.addView(Ui.label(this,
                "Hold − / + for bigger steps\nHold a size to follow the default\n"
                        + "Full-size typing only acts when the\napp's size is below 190\n"
                        + "Saved automatically",
                9, Ui.MUTED), rowLp(14));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        scroll.addView(list);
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

        if (tag.startsWith(TAG_APP)) {
            String pkg = tag.substring(TAG_APP.length());
            if (!selected.remove(pkg)) {
                selected.add(pkg);
            }
            Prefs.setWatched(this, selected);
            styleRow(pkg);
        } else if (tag.startsWith(TAG_DPI)) {
            step(tag, 1);
        } else if (tag.startsWith(TAG_KB)) {
            String pkg = tag.substring(TAG_KB.length());
            Prefs.setKbLiftFor(this, pkg, !Prefs.kbLiftFor(this, pkg));
            refreshKb(pkg);
        } else if (tag.startsWith(TAG_RCH)) {
            String pkg = tag.substring(TAG_RCH.length());
            Prefs.setReachAllowedFor(this, pkg, !Prefs.reachAllowedFor(this, pkg));
            refreshRch(pkg);
        }
    }

    @Override
    public boolean onLongClick(View v) {
        Object raw = v.getTag();
        if (!(raw instanceof String)) {
            return false;
        }
        String tag = (String) raw;

        if (tag.startsWith(TAG_DPI)) {
            step(tag, HOLD_MULTIPLIER);
            return true;
        }
        if (tag.startsWith(TAG_RESET)) {
            String pkg = tag.substring(TAG_RESET.length());
            Prefs.clearDpiFor(this, pkg);
            liveApply(pkg);
            refreshValue(pkg);
            return true;
        }
        return false;
    }

    private void step(String tag, int multiplier) {
        String[] parts = tag.split(":");
        if (parts.length != 3) {
            return;
        }
        String pkg = parts[1];
        int delta;
        try {
            delta = Integer.parseInt(parts[2]) * multiplier;
        } catch (NumberFormatException ignored) {
            return;
        }
        Prefs.setDpiFor(this, pkg, Prefs.clamp(Prefs.dpiFor(this, pkg) + delta));
        liveApply(pkg);
        refreshValue(pkg);
    }

    /** If this app's automatic shrink is in effect right now, retune it live. */
    private void liveApply(String pkg) {
        if (Prefs.autoShrunk(this) && pkg.equals(Prefs.autoPkg(this))) {
            int want = Prefs.dpiFor(this, pkg);
            if (want != Prefs.appliedDpi(this) && Density.set(want)) {
                Prefs.setAppliedDpi(this, want);
            }
        }
    }

    // -------------------------------------------------------------- ui bits

    private void addRow(LinearLayout list, Entry e) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 10);
        card.setPadding(p, Ui.dp(this, 4), p, p);

        TextView name = new TextView(this);
        name.setTextSize(13);
        name.setTypeface(Ui.medium());
        name.setGravity(Gravity.CENTER);
        name.setMinHeight(Ui.dp(this, 40));
        name.setClickable(true);
        name.setFocusable(true);
        name.setTag(TAG_APP + e.pkg);
        name.setOnClickListener(this);
        card.addView(name, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // Per-app stepper, only shown while the app is selected.
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int size = Ui.dp(this, 40);

        TextView minus = Ui.circleButton(this, "−");
        minus.setTag(TAG_DPI + e.pkg + ":-10");
        minus.setOnClickListener(this);
        minus.setOnLongClickListener(this);
        row.addView(minus, new LinearLayout.LayoutParams(size, size));

        TextView value = new TextView(this);
        value.setTextSize(17);
        value.setTypeface(Ui.medium());
        value.setGravity(Gravity.CENTER);
        value.setTag(TAG_RESET + e.pkg);
        value.setOnLongClickListener(this);
        row.addView(value, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView plus = Ui.circleButton(this, "+");
        plus.setTag(TAG_DPI + e.pkg + ":10");
        plus.setOnClickListener(this);
        plus.setOnLongClickListener(this);
        row.addView(plus, new LinearLayout.LayoutParams(size, size));

        card.addView(row, rowLp(2));

        // Per-app keyboard behaviour chip, shown while the app is selected.
        TextView kb = new TextView(this);
        kb.setTextSize(11);
        kb.setTypeface(Ui.medium());
        kb.setGravity(Gravity.CENTER);
        kb.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        kb.setClickable(true);
        kb.setFocusable(true);
        kb.setTag(TAG_KB + e.pkg);
        kb.setOnClickListener(this);
        card.addView(kb, rowLp(6));

        // Per-app Reach override chip, shown while the app is selected.
        TextView rch = new TextView(this);
        rch.setTextSize(11);
        rch.setTypeface(Ui.medium());
        rch.setGravity(Gravity.CENTER);
        rch.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        rch.setClickable(true);
        rch.setFocusable(true);
        rch.setTag(TAG_RCH + e.pkg);
        rch.setOnClickListener(this);
        card.addView(rch, rowLp(6));

        labels.put(e.pkg, e.label);
        cards.put(e.pkg, card);
        names.put(e.pkg, name);
        values.put(e.pkg, value);
        steppers.put(e.pkg, row);
        kbChips.put(e.pkg, kb);
        rchChips.put(e.pkg, rch);
        styleRow(e.pkg);

        list.addView(card, rowLp(8));
    }

    private void styleRow(String pkg) {
        boolean on = selected.contains(pkg);
        LinearLayout card = cards.get(pkg);
        TextView name = names.get(pkg);
        View stepper = steppers.get(pkg);
        if (card == null || name == null || stepper == null) {
            return;
        }
        card.setBackground(Ui.roundBg(this, on ? Ui.PRIMARY_DIM : Ui.SURFACE, 22));
        name.setTextColor(on ? Ui.ON_PRIMARY_DIM : Ui.ON_BG);
        String label = labels.get(pkg);
        name.setText(on ? "✓  " + label : label);
        stepper.setVisibility(on ? View.VISIBLE : View.GONE);
        TextView kb = kbChips.get(pkg);
        if (kb != null) {
            kb.setVisibility(on ? View.VISIBLE : View.GONE);
        }
        TextView rch = rchChips.get(pkg);
        if (rch != null) {
            rch.setVisibility(on ? View.VISIBLE : View.GONE);
        }
        refreshValue(pkg);
        refreshKb(pkg);
        refreshRch(pkg);
    }

    /** The Reach chip: does the floating ⌕ button appear for this app? */
    private void refreshRch(String pkg) {
        TextView rch = rchChips.get(pkg);
        if (rch == null) {
            return;
        }
        boolean allowed = Prefs.reachAllowedFor(this, pkg);
        rch.setText(allowed ? "⌕  Reach button: on" : "⌕  Reach button: off");
        rch.setTextColor(allowed ? Ui.PRIMARY : Ui.ON_BG);
        rch.setBackground(Ui.roundBg(this, Ui.SURFACE_HIGH, 20));
    }

    /**
     * The keyboard chip: does this app lift back to full size when a keyboard
     * appears, or stay shrunk? PIN pads (Bitwarden) want to stay shrunk;
     * lifting makes them bounce between densities. Only matters at small
     * densities anyway - above ~190 dpi the app never lifts regardless.
     */
    private void refreshKb(String pkg) {
        TextView kb = kbChips.get(pkg);
        if (kb == null) {
            return;
        }
        boolean lift = Prefs.kbLiftFor(this, pkg);
        kb.setText(lift
                ? "⌨  Full-size typing: ON\ngrows to stock while the keyboard is up"
                : "⌨  Full-size typing: off\nkeeps this size while typing");
        kb.setTextColor(lift ? Ui.PRIMARY : Ui.ON_BG);
        kb.setBackground(Ui.roundBg(this, Ui.SURFACE_HIGH, 20));
    }

    private void refreshValue(String pkg) {
        TextView value = values.get(pkg);
        if (value == null) {
            return;
        }
        boolean custom = Prefs.hasDpiFor(this, pkg);
        value.setText(String.valueOf(Prefs.dpiFor(this, pkg)));
        // Dimmed while following the default from the main screen.
        value.setTextColor(custom ? Ui.ON_PRIMARY_DIM : 0x99EADDFF);
    }

    private LinearLayout.LayoutParams rowLp(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, topDp);
        return lp;
    }

    // --------------------------------------------------------------- data

    /** Everything with a launcher icon, minus ourselves, sorted by name. */
    private List<Entry> launchableApps() {
        PackageManager pm = getPackageManager();
        Intent probe = new Intent(Intent.ACTION_MAIN, null);
        probe.addCategory(Intent.CATEGORY_LAUNCHER);

        List<ResolveInfo> found = pm.queryIntentActivities(probe, 0);
        List<Entry> out = new ArrayList<Entry>();
        Set<String> seen = new HashSet<String>();

        for (int i = 0; i < found.size(); i++) {
            ResolveInfo ri = found.get(i);
            if (ri.activityInfo == null) {
                continue;
            }
            String pkg = ri.activityInfo.packageName;
            if (pkg == null || pkg.equals(getPackageName()) || !seen.add(pkg)) {
                continue;
            }
            Entry e = new Entry();
            e.pkg = pkg;
            CharSequence label = ri.loadLabel(pm);
            e.label = label == null ? pkg : label.toString();
            out.add(e);
        }

        Collections.sort(out, new LabelComparator());
        return out;
    }
}
