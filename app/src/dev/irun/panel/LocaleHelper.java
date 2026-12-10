// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irun.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;

import java.util.Locale;

/**
 * The language the app runs in: English, Traditional Chinese, or the system's (the
 * default). Chosen on the first-run guide's first step (SetupActivity) and changeable
 * in SettingsActivity; applied by wrapping each activity's (and the application's)
 * base context, so the resources resolve to values/, values-zh-rTW/ or the system's.
 */
final class LocaleHelper {
    /** The choice, as a language tag: "" follows the system. */
    static final String SYSTEM = "", ENGLISH = "en", TRADITIONAL = "zh-TW";

    private static final String PREFS = "locale", KEY = "language";

    private LocaleHelper() { }

    static String choice(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, SYSTEM);
    }

    static void setChoice(Context c, String tag) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, tag).apply();
    }

    /** The locale the app runs in: the choice, or the system's where it follows it. */
    static Locale locale(Context c) {
        String tag = choice(c);
        if (ENGLISH.equals(tag)) return Locale.ENGLISH;
        if (TRADITIONAL.equals(tag)) return Locale.TAIWAN;
        return Locale.getDefault();
    }

    /** A context whose resources are in the app's locale (attachBaseContext). */
    static Context wrap(Context base) {
        Configuration config = new Configuration(base.getResources().getConfiguration());
        config.setLocale(locale(base));
        return base.createConfigurationContext(config);
    }
}
