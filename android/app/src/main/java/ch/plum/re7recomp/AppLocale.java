package ch.plum.re7recomp;

import android.content.Context;
import android.content.res.Configuration;
import android.os.LocaleList;

import java.util.Locale;

/**
 * Manual in-app language selection, shared by the Launcher and
 * the game activity. The choice lives in the same
 * SharedPreferences file as every other setting
 * (Launcher.PREFS / "app_language"); "auto" (the default) leaves
 * the system locale untouched, any other value wraps the base
 * context in attachBaseContext so resources resolve in that
 * language regardless of the phone's language. Changing the
 * value takes effect on Activity.recreate().
 *
 * Cycle order (owner-specified): Auto -> Português -> 中文 ->
 * English -> Español -> Deutsch -> Auto. Language names are
 * always shown in their own language, never translated.
 */
final class AppLocale {
    static final String PREF_LANGUAGE = "app_language"; // auto | pt-BR | zh-CN | en | es | de

    static final String[] VALUES = {"auto", "pt-BR", "zh-CN", "en", "es", "de"};
    static final String[] LABELS = {"Auto", "Português", "中文", "English", "Español", "Deutsch"};

    private AppLocale() { }

    /** Stored value, validated against the known set. */
    static String current(Context ctx) {
        String v = ctx.getSharedPreferences(Launcher.PREFS, Context.MODE_PRIVATE)
                .getString(PREF_LANGUAGE, "auto");
        for (String known : VALUES) {
            if (known.equals(v)) return v;
        }
        return "auto";
    }

    /** Next value in the cycle after the stored one. */
    static String next(Context ctx) {
        String cur = current(ctx);
        for (int i = 0; i < VALUES.length; i++) {
            if (VALUES[i].equals(cur)) return VALUES[(i + 1) % VALUES.length];
        }
        return VALUES[0];
    }

    /** Display label (own-language name) for a stored value. */
    static String labelFor(String value) {
        for (int i = 0; i < VALUES.length; i++) {
            if (VALUES[i].equals(value)) return LABELS[i];
        }
        return LABELS[0];
    }

    /**
     * Wrap for attachBaseContext: manual choice overrides the
     * configuration locale; "auto" returns the base untouched so
     * the system language (and its resource fallback) applies.
     */
    static Context wrap(Context base) {
        String value = current(base);
        if ("auto".equals(value)) return base;
        Locale locale = Locale.forLanguageTag(value);
        Configuration config = new Configuration(
                base.getResources().getConfiguration());
        config.setLocale(locale);
        config.setLocales(new LocaleList(locale));
        config.setLayoutDirection(locale);
        return base.createConfigurationContext(config);
    }
}
