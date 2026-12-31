package dev.hayate.android;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** About iDroMac: its version and who makes it, the restore images kept, source and licenses (the look is in Settings). */
public final class AboutActivity extends Activity {
    private static final String REPO = "https://github.com/BxiiDN/iDroMac", ORIGINAL = "https://github.com/ushiushim0/Hiramasa";

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Ui.Page page = new Ui.Page(this, getString(R.string.about_title), null);
        LinearLayout col = page.column;

        // The app: its icon, its name and version.
        LinearLayout head = new LinearLayout(this);
        head.setBackground(Ui.cardFill());
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16));
        ImageView icon = new ImageView(this);
        icon.setBackground(Ui.round(0, Ui.CARD));
        icon.setClipToOutline(true);
        // As the launcher shows it: the middle two thirds of the picture.
        icon.setImageDrawable(new android.graphics.drawable.InsetDrawable(new android.graphics.drawable.LayerDrawable(
            new android.graphics.drawable.Drawable[] {getDrawable(R.drawable.ic_launcher_background), getDrawable(R.drawable.ic_launcher_foreground)}), -0.25f));
        icon.setScaleType(ImageView.ScaleType.FIT_XY);
        head.addView(icon, new LinearLayout.LayoutParams(Ui.dp(this, 64), Ui.dp(this, 64)));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPadding(Ui.dp(this, 16), 0, 0, 0);
        TextView name = Ui.text(this, getString(R.string.app_name), 22, Ui.TEXT);
        name.setTypeface(Ui.display(this));
        words.addView(name);
        words.addView(Ui.tnum(Ui.text(this, getString(R.string.about_version, versionName()), 14, Ui.DIM)));
        words.addView(Ui.text(this, getString(R.string.about_tagline), 14, Ui.DIM));
        head.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Ui.spacer(col, 8);
        col.addView(head, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        RestoreImages.addSection(this, col);

        // Who makes it, and where its source is.
        col.addView(Ui.heading(this, R.drawable.ic_info, getString(R.string.about_section_info)));
        LinearLayout info = Ui.card(this);
        Ui.addRow(info, Ui.row(this, getString(R.string.about_developer), "BxiiDN", Ui.TEXT, null));
        Ui.addRow(info, link(R.string.about_original, ORIGINAL));
        Ui.addRow(info, link(R.string.about_idream, "https://github.com/JacobSalih/iDream"));
        Ui.addRow(info, link(R.string.about_source, REPO));
        Ui.addRow(info, link(R.string.about_report, REPO + "/issues"));
        Ui.addRow(info, link(R.string.about_releases, REPO + "/releases"));
        col.addView(info);

        col.addView(Ui.heading(this, R.drawable.ic_settings, getString(R.string.about_section_parts)));
        LinearLayout parts = Ui.card(this);
        Ui.addRow(parts, link(R.string.about_engine, "https://github.com/ushiushim0/hamachi-engine/tree/hamachi"));
        Ui.addRow(parts, link(R.string.about_gpu, "https://github.com/ushiushim0/metal2vulkan/tree/hamachi"));
        Ui.addRow(parts, link(R.string.about_license, REPO + "/blob/main/LICENSE"));
        Ui.addRow(parts, Ui.iconRow(this, 0, getString(R.string.about_notices), null, Ui.TEXT, true,
            v -> startActivity(new Intent(this, LicensesActivity.class))));
        col.addView(parts);

        TextView legal = Ui.text(this, getString(R.string.about_legal), 12, Ui.DIM);
        legal.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), 0);
        col.addView(legal);
    }

    @Override
    protected void onResume() {
        super.onResume();
        Ui.styleWindow(this, Ui.PAGE);
    }

    private LinearLayout link(int title, String url) {
        LinearLayout r = Ui.iconRow(this, 0, getString(title), null, Ui.TEXT, false, v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (Exception ignored) {
            }
        });
        ImageView open = Ui.icon(this, R.drawable.ic_open, 16, Ui.FAINT);
        r.addView(open, open.getLayoutParams());
        return r;
    }

    private PackageInfo info() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0);
        } catch (Exception e) {
            return null;
        }
    }

    private String versionName() {
        PackageInfo p = info();
        return p != null && p.versionName != null ? p.versionName : "?";
    }
}
