package app.revanced.extension.dcinside.patches;

import android.util.Log;
import android.view.View;
import android.widget.ImageView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import app.revanced.extension.dcinside.dcconsearch.Catalog;
import app.revanced.extension.dcinside.dcconsearch.LongPress;
import app.revanced.extension.dcinside.dcconsearch.NextcloudSync;
import app.revanced.extension.dcinside.dcconsearch.OwnedPacks;
import app.revanced.extension.dcinside.dcconsearch.SearchDialog;
import app.revanced.extension.dcinside.dcconsearch.TagStore;
import app.revanced.extension.dcinside.helper.ResourceHelper;
import okhttp3.Request;

/**
 * DCCon search with AI tags (the app side of the DCCon Tagger userscript).
 * <p>
 * The patch calls {@link #onApiRequest} from the app's API interceptor,
 * {@link #onPickerCreated} from the DCCon picker constructor,
 * {@link #onDcconData} whenever the app receives the owned DCCon list and
 * {@link #onIconSelected} when a DCCon is tapped or long-pressed, and {@link #onQueuedChanged} when the picker's
 * queued 더블콘 half changes.
 * The bridge methods at the bottom are rewritten during patching to read the app's obfuscated classes.
 */
@SuppressWarnings("unused")
public final class DcconSearchPatch {
    static final String TAG = "DcconSearch";

    /** True while search hands a DCCon to the picker, so its long-press is not turned into tag editing. */
    private static boolean fromSearch;
    /** The queued left half of a 더블콘, kept while the search sheet is open (the app may clear it underneath). */
    private static Object queued;
    private static WeakReference<View> queuedPicker = new WeakReference<>(null);

    private DcconSearchPatch() {
    }

    /**
     * @return If this patch was included during patching.
     */
    public static boolean isPatchIncluded() {
        return false;  // Modified during patching.
    }

    /**
     * Injection point: end of the DCCon picker view constructor.
     */
    public static void onPickerCreated(View picker) {
        try {
            TagStore.init(picker.getContext());
            NextcloudSync.init(picker.getContext());
            OwnedPacks.init(picker.getContext());
            LongPress.init(picker.getContext());
            int id = ResourceHelper.getResourceId("id", "morphe_dccon_search_button");
            View button = id == 0 ? null : picker.findViewById(id);
            if (button != null) {
                button.setOnClickListener(v -> SearchDialog.show(picker));
            }
            // The app can load the DCCon list before any picker exists, while these were not set up yet.
            if (Catalog.hasPickerData()) {
                NextcloudSync.exportCatalogAsync();
                OwnedPacks.refreshAsync();
            }
        } catch (Throwable ex) {
            Log.e(TAG, "onPickerCreated failure", ex);
        }
    }

    /**
     * Injection point: the app's OkHttp interceptor, right before it sends a request.
     */
    public static void onApiRequest(Request request) {
        OwnedPacks.capture(request);
    }

    /**
     * Injection point: the app received the owned DCCon list (packs and their DCCons), from the server or its cache.
     * Runs on a background thread.
     */
    public static void onDcconData(Object coreData) {
        try {
            List<Catalog.Pack> packs = new ArrayList<>();
            for (Object pack : nonNull(packageList(coreData))) {
                packs.add(new Catalog.Pack(packageId(pack), packageTitle(pack), packageImage(pack)));
            }
            List<Catalog.Dccon> dccons = new ArrayList<>();
            for (Object icons : nonNull(iconList(coreData))) {
                if (!(icons instanceof List)) continue;
                for (Object icon : (List<?>) icons) {
                    dccons.add(new Catalog.Dccon(icon, iconPackage(icon), iconDetail(icon), iconTitle(icon), iconImage(icon)));
                }
            }
            Catalog.set(packs, dccons);
            NextcloudSync.exportCatalogAsync();
            OwnedPacks.refreshAsync();
        } catch (Throwable ex) {
            Log.e(TAG, "onDcconData failure", ex);
        }
    }

    /**
     * Injection point: start of the picker's select method, for a tap or long-press in its grid or from search.
     * Records taps for the "recently used" list shown with an empty search box.
     *
     * @return True if the long-press was used for tag editing, so the picker should not queue a 더블콘.
     */
    public static boolean onIconSelected(View picker, Object icon, boolean longPress) {
        try {
            if (icon == null) return false;
            if (!longPress) {
                TagStore.recordRecent(iconPackage(icon) + ":" + iconDetail(icon));
                return false;
            }
            if (fromSearch || LongPress.grid() != LongPress.EDIT_TAGS) return false;
            picker.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            SearchDialog.editTags(picker, icon);
            return true;
        } catch (Throwable ex) {
            Log.e(TAG, "onIconSelected failure", ex);
            return false;
        }
    }

    /**
     * Injection point: the picker's queued 더블콘 half is set (long-press) or cleared (sent, closed, or panel changed).
     * A clear while the search sheet is open is not the user's doing, so the DCCon is kept and queued again later.
     */
    public static void onQueuedChanged(View picker, Object icon) {
        try {
            if (icon != null) {
                queued = icon;
                queuedPicker = new WeakReference<>(picker);
            } else if (!SearchDialog.isShowing()) {
                queued = null;
            }
        } catch (Throwable ex) {
            Log.e(TAG, "onQueuedChanged failure", ex);
        }
    }

    /**
     * The 더블콘 half waiting for its right half in this picker, or null.
     */
    public static Object queued(View picker) {
        return queuedPicker.get() == picker ? queued : null;
    }

    /**
     * Queues the kept 더블콘 half again if the app cleared it while the search sheet was open.
     */
    public static void restoreQueued(View picker) {
        Object left = queued(picker);
        if (left == null || queuedIcon(picker) != null) return;
        pick(picker, left, true);
    }

    /**
     * Hands a DCCon from search to the picker: a tap sends it (as the right half if one is queued),
     * a long-press queues it as the left half.
     */
    public static void pick(View picker, Object icon, boolean longPress) {
        if (!longPress) restoreQueued(picker);
        fromSearch = true;
        try {
            selectIcon(picker, icon, longPress);
        } finally {
            fromSearch = false;
        }
    }

    private static List<?> nonNull(List<?> list) {
        return list == null ? Collections.emptyList() : list;
    }

    // region Bridges. Bodies are replaced during patching.

    /** The packs of an owned DCCon list response. */
    public static List<?> packageList(Object coreData) {
        return null;
    }

    /** The DCCons of an owned DCCon list response, one list per pack. */
    public static List<?> iconList(Object coreData) {
        return null;
    }

    public static long packageId(Object pack) {
        return 0;
    }

    public static String packageTitle(Object pack) {
        return null;
    }

    public static String packageImage(Object pack) {
        return null;
    }

    public static long iconPackage(Object icon) {
        return 0;
    }

    public static long iconDetail(Object icon) {
        return 0;
    }

    public static String iconTitle(Object icon) {
        return null;
    }

    public static String iconImage(Object icon) {
        return null;
    }

    /**
     * Creates the app's DCCon object for a DCCon of a pack the picker didn't load (a switched-off pack).
     */
    public static Object newIcon(long detail, long pack, String title, String image) {
        return null;
    }

    /**
     * Loads an image the same way the picker loads its tab icons.
     */
    public static void loadImage(View picker, ImageView view, String url) {
    }

    /**
     * Calls the picker's select method, as a tap (or long-press) in its grid does.
     */
    public static void selectIcon(View picker, Object icon, boolean longPress) {
    }

    /**
     * The DCCon the picker has queued as the left half of a 더블콘, or null.
     */
    public static Object queuedIcon(View picker) {
        return null;
    }

    // endregion
}
