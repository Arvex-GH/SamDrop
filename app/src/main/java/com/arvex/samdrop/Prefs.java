package com.arvex.samdrop;

import android.content.Context;
import android.content.SharedPreferences;

/** User-visible knobs: the name/model it pretends to be, and the optional browser fallback. */
public final class Prefs {

    private static final String FILE = "samdrop.prefs";
    public static final String KEY_NAME = "display_name";
    public static final String KEY_MODEL = "model_name";
    public static final String KEY_WEB = "web_fallback";
    public static final String KEY_AUTOSTART = "autostart";

    public static final String DEFAULT_NAME = "iPhone";
    public static final String DEFAULT_MODEL = "iPhone16,1";

    private Prefs() {
    }

    public static SharedPreferences get(Context context) {
        return context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static String displayName(Context context) {
        return get(context).getString(KEY_NAME, DEFAULT_NAME);
    }

    public static String modelName(Context context) {
        return get(context).getString(KEY_MODEL, DEFAULT_MODEL);
    }

    public static boolean webFallback(Context context) {
        return get(context).getBoolean(KEY_WEB, true);
    }

    public static boolean autostart(Context context) {
        return get(context).getBoolean(KEY_AUTOSTART, true);
    }
}
