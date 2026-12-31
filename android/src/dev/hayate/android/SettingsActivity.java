package dev.hayate.android;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

/** iDroMac's settings, from Home: the theme, the performance overlay, and the way to the other screens. */
public final class SettingsActivity extends Activity {
    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Ui.Page page = new Ui.Page(this, getString(R.string.settings_title), null);
        LinearLayout[] columns = page.columns();
        looks(columns[0]);
        languages(columns[0]);
        overlay(columns[1]);
        links(columns[1]);
    }

    /** The themes, each as a small launcher in its colours. */
    private void looks(LinearLayout col) {
        col.addView(Ui.heading(this, R.drawable.ic_palette, getString(R.string.about_theme)));
        LinearLayout card = Ui.card(this);
        card.setPadding(Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 10));
        int choice = Look.choice(this), n = Look.values().length + 1;
        LinearLayout row = null;
        for (int i = 0; i < n; i++) {
            Look l = i == 0 ? Look.NIGHT : Look.values()[i - 1];
            int id = i == 0 ? Look.SYSTEM : l.id;
            if (i % 3 == 0) {
                row = new LinearLayout(this);
                card.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                if (i > 0) ((LinearLayout.LayoutParams) row.getLayoutParams()).topMargin = Ui.dp(this, 10);
            }
            LookTile t = new LookTile(this, l, i == 0 ? Look.DAY : null, getString(i == 0 ? R.string.about_theme_system : l.name), id == choice);
            t.setOnClickListener(v -> {
                if (id == Look.choice(this)) return;
                Look.choose(this, id);
                recreate();
            });
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            if (i % 3 > 0) p.setMarginStart(Ui.dp(this, 6));
            row.addView(t, p);
        }
        TextView note = Ui.text(this, getString(R.string.theme_note), 13, Ui.DIM);
        note.setPadding(Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 4));
        card.addView(note);
        col.addView(card);
    }

    private void languages(LinearLayout col) {
        col.addView(Ui.heading(this, R.drawable.ic_language, getString(R.string.language_title)));
        LinearLayout card = Ui.card(this);
        Hero.Flow all = new Hero.Flow(this, Ui.dp(this, 8));
        int now = Lang.now(this);
        for (int i = 0; i < Lang.TAGS.length; i++) {
            int at = i;
            TextView t = Ui.chip(this, Lang.NAMES[i], i == now, on -> {});
            if (i != now) t.setCompoundDrawablesRelative(null, null, null, null); // one of them, not an extra to add
            t.setTextLocale(java.util.Locale.forLanguageTag(Lang.TAGS[i])); // its own shapes of the characters
            t.setOnClickListener(v -> {
                if (at != Lang.now(this)) Lang.choose(this, at); // Android builds this screen again
            });
            all.addView(t);
        }
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = Ui.dp(this, 16);
        card.addView(all, p);
        TextView note = Ui.text(this, getString(R.string.language_note), 13, Ui.DIM);
        note.setPadding(Ui.dp(this, 2), Ui.dp(this, 10), 0, Ui.dp(this, 14));
        card.addView(note);
        col.addView(card);
    }

    /** The performance overlay, with a picture of what is chosen. */
    private void overlay(LinearLayout col) {
        col.addView(Ui.heading(this, R.drawable.ic_gauge, getString(R.string.settings_section_hud)));
        LinearLayout hud = Ui.card(this);
        LinearLayout rest = new LinearLayout(this);
        rest.setOrientation(LinearLayout.VERTICAL);
        LinearLayout[] corners = new LinearLayout[1];
        HudPreview preview = new HudPreview(this, i -> ((ViewGroup) corners[0].getChildAt(1)).getChildAt(i).performClick());
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pp.topMargin = Ui.dp(this, 16);
        hud.addView(preview, pp);
        LinearLayout first = new LinearLayout(this);
        first.setOrientation(LinearLayout.VERTICAL);
        Switch show = Ui.toggleRow(first, getString(R.string.settings_hud), getString(R.string.settings_hud_note), AppSettings.hud(this));
        hud.addView(first);

        int[] bits = {AppSettings.HUD_FPS, AppSettings.HUD_CPU, AppSettings.HUD_MEM, AppSettings.HUD_GPU, AppSettings.HUD_TEMP, AppSettings.HUD_GRAPH};
        int[] names = {R.string.hud_fps_item, R.string.hud_cpu_item, R.string.hud_mem_item, R.string.hud_gpu_item, R.string.hud_temp_item, R.string.hud_graph_item};
        Hero.Flow items = new Hero.Flow(this, Ui.dp(this, 8));
        for (int i = 0; i < bits.length; i++) {
            int bit = bits[i];
            items.addView(Ui.chip(this, getString(names[i]), (AppSettings.hudItems(this) & bit) != 0, on -> {
                AppSettings.setHudItem(this, bit, on);
                preview.invalidate();
            }));
        }
        rest.addView(items);
        TextView fps = Ui.text(this, getString(R.string.hud_fps_note), 13, Ui.DIM);
        fps.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 4));
        rest.addView(fps);
        LinearLayout place = new LinearLayout(this);
        place.setOrientation(LinearLayout.VERTICAL);
        Ui.choiceRow(place, getString(R.string.settings_hud_place),
            new String[] {getString(R.string.hud_top_left), getString(R.string.hud_top_right),
                getString(R.string.hud_bottom_left), getString(R.string.hud_bottom_right)},
            AppSettings.hudPlace(this), i -> {
                AppSettings.setHudPlace(this, i);
                preview.invalidate();
            });
        corners[0] = (LinearLayout) place.getChildAt(0);
        rest.addView(place);
        Ui.sliderRow(rest, getString(R.string.settings_hud_opacity), 0, 100, 10, AppSettings.hudOpacity(this),
            v -> v + "%", v -> {
                AppSettings.setHudOpacity(this, v);
                preview.invalidate();
            });
        hud.addView(rest);
        // The rest is greyed out while the overlay is off.
        Runnable shade = () -> {
            boolean on = show.isChecked();
            enable(rest, on);
            rest.setAlpha(on ? 1f : 0.4f);
            preview.setEnabled(on);
            preview.invalidate();
        };
        show.setOnCheckedChangeListener((b, on) -> {
            AppSettings.setHud(this, on);
            shade.run();
        });
        shade.run();
        col.addView(hud);
    }

    /** The app's other screens. */
    private void links(LinearLayout col) {
        col.addView(Ui.heading(this, R.drawable.ic_info, getString(R.string.app_name)));
        LinearLayout more = Ui.card(this);
        Ui.addRow(more, Ui.iconRow(this, R.drawable.ic_device_check, getString(R.string.device_title), null, Ui.TEXT, true,
            v -> startActivity(new Intent(this, DeviceActivity.class))));
        Ui.addRow(more, Ui.iconRow(this, R.drawable.ic_gpu, getString(R.string.gpu_title), null, Ui.TEXT, true,
            v -> startActivity(new Intent(this, GpuDriversActivity.class))));
        Ui.addRow(more, Ui.iconRow(this, R.drawable.ic_steps, getString(R.string.steps_title), null, Ui.TEXT, true,
            v -> startActivity(new Intent(this, StepsActivity.class))));
        Ui.addRow(more, Ui.iconRow(this, R.drawable.ic_info, getString(R.string.about_title), versionName(), Ui.TEXT, true,
            v -> startActivity(new Intent(this, AboutActivity.class))));
        col.addView(more);
    }

    @Override
    protected void onResume() {
        super.onResume();
        Ui.styleWindow(this, Ui.PAGE);
    }

    private static void enable(android.view.View v, boolean on) {
        v.setEnabled(on);
        if (!(v instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) enable(g.getChildAt(i), on);
    }

    private String versionName() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return v != null ? v : "";
        } catch (Exception e) {
            return "";
        }
    }
}
