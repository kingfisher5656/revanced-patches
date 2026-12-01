package app.revanced.extension.dcinside.dcconsearch;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * What a long-press on a DCCon does, set separately for search results and the picker's own grid.
 * The app's own behavior is queuing the DCCon as the left half of a 더블콘; the next tap adds the right half.
 */
public final class LongPress {
    public static final int EDIT_TAGS = 0;
    public static final int DOUBLE = 1;

    private static final String PREFS = "morphe_dccon_long_press";
    private static SharedPreferences prefs;

    private LongPress() {
    }

    public static synchronized void init(Context context) {
        if (prefs == null) prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** In search results. Defaults to editing tags, as before this setting existed. */
    public static int search() {
        return prefs == null ? EDIT_TAGS : prefs.getInt("search", EDIT_TAGS);
    }

    /** In the picker's own grid. Defaults to the app's 더블콘. */
    public static int grid() {
        return prefs == null ? DOUBLE : prefs.getInt("grid", DOUBLE);
    }

    static void setSearch(int mode) {
        if (prefs != null) prefs.edit().putInt("search", mode).apply();
    }

    static void setGrid(int mode) {
        if (prefs != null) prefs.edit().putInt("grid", mode).apply();
    }
}
