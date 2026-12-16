package app.uchikado;

import android.app.AlertDialog;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.graphics.drawable.Drawable;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.ExecutorService;

/** One list, with the selected app's widgets inserted just below it. Lives only while the dialog is open. */
final class WidgetPicker extends BaseAdapter {
    record Group(ApplicationInfo app, String name, List<Row> widgets) {}
    record Row(ApplicationInfo app, String title, String detail, AppWidgetProviderInfo widget) {}

    final Launcher l;
    final int slot;
    final int textColor;
    final AlertDialog dialog;
    final ListView list;
    final List<Group> groups = new ArrayList<>();
    final List<Row> rows = new ArrayList<>();
    // App icons by package name, widget previews by provider. Read from the APKs once, off the main thread.
    final Map<Object, Drawable> icons = new HashMap<>();
    final Set<Object> loading = new HashSet<>();
    final ExecutorService loader = Launcher.worker("uchikado-previews");
    String query = "", expanded;

    static boolean visible(AppWidgetProviderInfo info) {
        return (info.widgetCategory & AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN) != 0
                && (info.widgetFeatures & AppWidgetProviderInfo.WIDGET_FEATURE_HIDE_FROM_PICKER) == 0;
    }

    WidgetPicker(Launcher l, int slot, String pkg) {
        this.l = l;
        this.slot = slot;
        expanded = pkg;
        Map<String, Group> byPackage = new HashMap<>();
        for (AppWidgetProviderInfo info : AppWidgetManager.getInstance(l).getInstalledProviders()) {
            if (!visible(info)) continue;
            ApplicationInfo app = info.getActivityInfo().applicationInfo;
            Group group = byPackage.computeIfAbsent(app.packageName,
                    key -> new Group(app, app.loadLabel(l.getPackageManager()).toString(), new ArrayList<>()));
            CharSequence description = info.loadDescription(l);
            String name = Objects.toString(info.loadLabel(l.getPackageManager()), group.name);
            group.widgets.add(new Row(app, name, Objects.toString(description, ""), info));
        }
        groups.addAll(byPackage.values());
        groups.sort(Comparator.comparing(Group::name, String.CASE_INSENSITIVE_ORDER));
        for (Group group : groups) group.widgets.sort(Comparator.comparing(Row::title, String.CASE_INSENSITIVE_ORDER));

        AlertDialog.Builder builder = new AlertDialog.Builder(l);
        Context c = builder.getContext();
        try (var colors = c.obtainStyledAttributes(new int[]{android.R.attr.textColorPrimary})) {
            textColor = colors.getColor(0, 0xffffffff);
        }
        LinearLayout panel = new LinearLayout(c);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(l.dp(12), l.dp(14), l.dp(12), l.dp(10));
        SearchView search = new SearchView(c);
        search.setIconifiedByDefault(false);
        search.setQueryHint("Search apps or widgets");
        panel.addView(search, -1, l.dp(48));
        list = new ListView(c);
        list.setDivider(null);
        list.setAdapter(this);
        panel.addView(list, new LinearLayout.LayoutParams(-1, l.dp(440), 1));
        TextView empty = new TextView(c);
        empty.setTextColor(textColor);
        empty.setGravity(Gravity.CENTER);
        empty.setText("No matching widgets");
        panel.addView(empty, -1, l.dp(440));
        list.setEmptyView(empty);
        dialog = builder.setView(panel).create();
        dialog.setOnDismissListener(d -> {
            loader.shutdownNow();
            if (l.picker == this) l.picker = null;
        });
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        list.setOnItemClickListener((parent, view, position, id) -> {
            Row row = rows.get(position);
            if (row.widget == null) {
                String key = row.app.packageName;
                expanded = key.equals(expanded) ? null : key;
                filter(false);
            } else {
                dialog.dismiss();
                l.bindWidget(row.widget, slot);
            }
        });
        search.setOnQueryTextListener(new SearchView.OnQueryTextListener() {
            public boolean onQueryTextSubmit(String text) { search.clearFocus(); return true; }
            public boolean onQueryTextChange(String text) {
                query = text.trim().toLowerCase(Locale.ROOT);
                filter(true);
                return true;
            }
        });
        filter(false);
    }

    void filter(boolean typing) {
        if (typing) expanded = null;
        rows.clear();
        int selected = 0;
        for (Group g : groups) {
            List<Row> matches = new ArrayList<>();
            boolean appMatch = g.name.toLowerCase(Locale.ROOT).contains(query);
            for (Row r : g.widgets)
                if (appMatch || r.title.toLowerCase(Locale.ROOT).contains(query)
                        || r.detail.toLowerCase(Locale.ROOT).contains(query)) matches.add(r);
            if (matches.isEmpty()) continue;
            if (typing && !query.isEmpty() && rows.isEmpty()) expanded = g.app.packageName;
            boolean show = g.app.packageName.equals(expanded);
            if (show) selected = rows.size();
            rows.add(new Row(g.app, g.name, matches.size() + (show ? "   ▴" : "   ▾"), null));
            if (show) rows.addAll(matches);
        }
        notifyDataSetChanged();
        if (typing || expanded != null) list.setSelection(selected);
    }

    public int getCount() { return rows.size(); }
    public Row getItem(int i) { return rows.get(i); }
    public long getItemId(int i) { return i; }
    public boolean areAllItemsEnabled() { return false; }
    public boolean isEnabled(int i) {
        AppWidgetProviderInfo info = getItem(i).widget;
        return info == null || l.home.widgetStart(slot, l.home.widgetSize(info)) >= 0;
    }

    public View getView(int i, View recycled, ViewGroup parent) {
        Line line = recycled == null ? new Line(parent.getContext()) : (Line) recycled;
        Row row = getItem(i);
        AppWidgetProviderInfo info = row.widget;
        boolean fits = isEnabled(i);
        line.setAlpha(fits ? 1f : .58f);
        line.title.setText(row.title);
        line.title.setTextSize(info == null ? 17 : 15);
        line.title.setTypeface(info == null ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        line.detail.setText(fits ? row.detail : "No room on home screen");
        line.detail.setVisibility(info == null || fits && row.detail.isEmpty() ? View.GONE : View.VISIBLE);
        if (info == null) {
            line.end.setText(row.detail);
        } else {
            HomeModel.CellSpan size = l.home.widgetSize(info);
            line.end.setText(size.width() + " × " + size.height());
        }
        showIcon(line, row);
        line.icon.getLayoutParams().width = l.dp(info == null ? 36 : 72);
        return line;
    }

    /** The cached picture, or none until the loader has it: a recycled line shows it only if it still wants it. */
    void showIcon(Line line, Row row) {
        AppWidgetProviderInfo info = row.widget;
        Object key = info == null ? row.app.packageName : info.provider;
        line.icon.setTag(key);
        line.icon.setImageDrawable(icons.get(key));
        if (icons.containsKey(key) || loader.isShutdown() || !loading.add(key)) return;
        Context app = l.getApplicationContext();
        int density = l.getResources().getDisplayMetrics().densityDpi;
        loader.execute(() -> {
            Drawable loaded = null;
            try {
                if (info == null) loaded = row.app.loadIcon(app.getPackageManager());
                else {
                    loaded = info.loadPreviewImage(app, density);
                    if (loaded == null) loaded = info.loadIcon(app, density);
                }
            } catch (RuntimeException e) { /* uninstalled meanwhile: no picture */ }
            Drawable drawable = loaded;
            // Through the list: a line waiting in the recycler may never run what is posted to it.
            list.post(() -> {
                loading.remove(key);
                icons.put(key, drawable);
                if (drawable == null) return;
                for (int i = 0; i < list.getChildCount(); i++)
                    if (list.getChildAt(i) instanceof Line shown && key.equals(shown.icon.getTag()))
                        shown.icon.setImageDrawable(drawable);
            });
        });
    }

    class Line extends LinearLayout {
        final ImageView icon;
        final TextView title, detail, end;

        Line(Context c) {
            super(c);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(l.dp(10), l.dp(9), l.dp(10), l.dp(9));
            addView(icon = new ImageView(c), l.dp(36), l.dp(40));
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            LinearLayout labels = new LinearLayout(c);
            labels.setOrientation(VERTICAL);
            labels.setPadding(l.dp(12), 0, l.dp(8), 0);
            labels.addView(title = new TextView(c));
            labels.addView(detail = new TextView(c));
            title.setTextColor(textColor);
            detail.setTextColor(textColor);
            detail.setTextSize(12);
            detail.setAlpha(.75f);
            detail.setMaxLines(2);
            detail.setEllipsize(TextUtils.TruncateAt.END);
            addView(labels, new LayoutParams(0, -2, 1));
            addView(end = new TextView(c));
            end.setTextColor(textColor);
            end.setTextSize(14);
            end.setAlpha(.8f);
        }
    }
}
