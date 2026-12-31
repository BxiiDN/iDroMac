package dev.hayate.android;

import android.app.LocaleManager;
import android.content.Context;
import android.os.LocaleList;
import java.util.Locale;

/**
 * The app's language: English until another is chosen in Settings, whatever Android's own is. Android keeps the choice
 * (its per-app language, since 13) and builds the screens again when it changes.
 */
final class Lang {
    /** Each has its res/values folder, its line in res/xml/languages.xml, and its own name here. */
    static final String[] TAGS = {"en", "id", "ja", "zh-CN", "th", "zh-HK", "fil"};
    static final String[] NAMES = {"English", "Bahasa Indonesia", "日本語", "简体中文", "ไทย", "繁體中文（香港）", "Filipino"};

    private Lang() {}

    /** When the app starts: English, if nothing was chosen. */
    static void start(Context c) {
        try {
            LocaleManager m = c.getSystemService(LocaleManager.class);
            if (m != null && m.getApplicationLocales().isEmpty()) m.setApplicationLocales(LocaleList.forLanguageTags(TAGS[0]));
        } catch (RuntimeException e) { // then Android's language is used
            android.util.Log.w("iDroMac", "language: " + e);
        }
    }

    static void choose(Context c, int i) {
        c.getSystemService(LocaleManager.class).setApplicationLocales(LocaleList.forLanguageTags(TAGS[i]));
    }

    /** Which of TAGS is used now. */
    static int now(Context c) {
        LocaleManager m = c.getSystemService(LocaleManager.class);
        LocaleList l = m != null ? m.getApplicationLocales() : LocaleList.getEmptyLocaleList();
        return l.isEmpty() ? 0 : index(l.get(0));
    }

    static int index(Locale l) {
        String code = l.toLanguageTag();
        for (int i = 0; i < TAGS.length; i++) if (code.equalsIgnoreCase(TAGS[i])) return i;
        for (int i = 0; i < TAGS.length; i++) // Android's settings may add a script or a region
            if (!TAGS[i].startsWith("zh") && new Locale(TAGS[i]).getLanguage().equals(l.getLanguage())) return i;
        if (l.getLanguage().equals("zh")) return l.getScript().equals("Hant") || l.getCountry().matches("HK|TW|MO") ? 5 : 3;
        return 0;
    }

    /** The device's own language and region, for the Mac's setup: not the app's. */
    static Locale ofDevice(Context c) {
        LocaleManager m = c.getSystemService(LocaleManager.class);
        LocaleList l = m != null ? m.getSystemLocales() : LocaleList.getEmptyLocaleList();
        return l.isEmpty() ? c.getResources().getConfiguration().getLocales().get(0) : l.get(0);
    }
}
