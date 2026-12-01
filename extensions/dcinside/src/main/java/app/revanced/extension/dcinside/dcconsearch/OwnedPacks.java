package app.revanced.extension.dcinside.dcconsearch;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import app.revanced.extension.dcinside.patches.DcconSearchPatch;
import okhttp3.FormBody;
import okhttp3.Headers;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Makes DCCons from owned packs that are switched off in 디시콘 설정 searchable and sendable.
 * <p>
 * The picker only receives the active packs. The server lists every owned pack (dccon.php type=setting) and
 * accepts type=insert for a DCCon of any owned pack, but the per-account DCCon numbers (detail_idx) that insert
 * needs are only in the active list (type=list). So for packs never seen active, this class switches them on in
 * batches of up to {@link #MAX_ACTIVE} with type=setting_save, reads type=list, and saves the user's own selection
 * back. The selection is written to preferences first, so an interrupted batch is undone on the next run.
 * DCCon numbers don't change, so each pack is looked up once and cached in {@link #CACHE_FILE}.
 * <p>
 * Requests reuse app_id and user_id from the app's own last DCCon list request ({@link #capture}).
 */
public final class OwnedPacks {
    private static final String TAG = "DcconOwnedPacks";
    private static final String CACHE_FILE = "dccon_owned_packs.json";
    private static final String PREFS = "dccon_owned_packs";
    private static final String PREF_RESTORE = "restoreSelection";
    /** The most packs the server lets be active at once. */
    private static final int MAX_ACTIVE = 150;
    private static final long REFRESH_INTERVAL_MS = TimeUnit.MINUTES.toMillis(30);
    private static final int MAX_LIST_PAGES = 30;

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build();

    private static final class Template {
        final HttpUrl url;
        final Headers headers;
        /** app_id and user_id. */
        final Map<String, String> auth;
        /** Other fields of the app's list request, such as chk_bigdccon. */
        final Map<String, String> listExtras;

        Template(HttpUrl url, Headers headers, Map<String, String> auth, Map<String, String> listExtras) {
            this.url = url;
            this.headers = headers;
            this.auth = auth;
            this.listExtras = listExtras;
        }
    }

    private static volatile Template template;
    private static volatile boolean refreshing;
    private static long lastRefresh;
    private static File cacheFile;
    private static SharedPreferences prefs;

    private OwnedPacks() {
    }

    public static synchronized void init(Context context) {
        if (prefs != null) return;
        Context app = context.getApplicationContext();
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        cacheFile = new File(app.getFilesDir(), CACHE_FILE);
        // Show switched-off packs from the cache right away, before the first refresh.
        EXECUTOR.execute(() -> {
            try {
                publish(null, readCache());
            } catch (Throwable ex) {
                Log.e(TAG, "Loading the cache failed", ex);
            }
        });
    }

    /**
     * Called from the app's API interceptor with every request. Keeps the owned DCCon list request as a template.
     */
    public static void capture(Request request) {
        try {
            if (!"/api/dccon.php".equals(request.url().encodedPath()) || !(request.body() instanceof FormBody)) return;
            FormBody form = (FormBody) request.body();
            if (!"list".equals(value(form, "type"))) return;

            Map<String, String> auth = new LinkedHashMap<>();
            Map<String, String> extras = new LinkedHashMap<>();
            for (int i = 0; i < form.size(); i++) {
                String name = form.name(i);
                if (name.equals("app_id") || name.equals("user_id")) auth.put(name, form.value(i));
                else if (!name.equals("type") && !name.equals("page")) extras.put(name, form.value(i));
            }
            if (!auth.containsKey("app_id")) return;
            template = new Template(request.url(), request.headers(), auth, extras);
        } catch (Throwable ex) {
            Log.e(TAG, "capture failure", ex);
        }
    }

    /**
     * Refreshes the switched-off packs in the background, at most every half hour. Call after the picker got its list.
     */
    public static void refreshAsync() {
        synchronized (OwnedPacks.class) {
            if (prefs == null || refreshing) return;
            boolean restorePending = !prefs.getString(PREF_RESTORE, "").isEmpty();
            if (!restorePending && System.currentTimeMillis() - lastRefresh < REFRESH_INTERVAL_MS) return;
            refreshing = true;
        }
        EXECUTOR.execute(() -> {
            try {
                refresh();
                synchronized (OwnedPacks.class) {
                    lastRefresh = System.currentTimeMillis();
                }
            } catch (Throwable ex) {
                Log.e(TAG, "Refreshing owned DCCon packs failed", ex);
            } finally {
                refreshing = false;
            }
        });
    }

    private static void refresh() throws IOException, JSONException {
        Template t = template;
        if (t == null) {
            Log.w(TAG, "No DCCon list request seen yet");
            return;
        }

        restoreIfPending(t);

        JSONObject setting = post(t, "setting", null);
        List<String> active = ids(setting.optJSONArray("use_list"));
        JSONArray inactiveList = setting.optJSONArray("unuse_list");
        if (active.isEmpty()) throw new IOException("Owned DCCon list is empty: " + setting);

        JSONObject cache = readCache();
        rememberActive(cache);

        List<String> missing = new ArrayList<>();
        for (String id : ids(inactiveList)) if (!cache.has(id)) missing.add(id);
        if (!missing.isEmpty()) {
            Log.i(TAG, "Looking up DCCon numbers for " + missing.size() + " switched-off packs");
            lookUp(t, active, missing, cache);
        }
        writeCache(cache);
        publish(inactiveList, cache);
    }

    /**
     * Stores the DCCons of the picker's packs, so they stay sendable after the user switches them off.
     */
    private static void rememberActive(JSONObject cache) throws JSONException {
        Map<Long, JSONArray> byPack = new LinkedHashMap<>();
        for (Catalog.Dccon d : Catalog.activeDccons()) {
            JSONArray list = byPack.get(d.pack);
            if (list == null) byPack.put(d.pack, list = new JSONArray());
            list.put(dcconJson(d.detail, d.title, d.image));
        }
        for (Catalog.Pack p : Catalog.activePacks()) {
            JSONArray list = byPack.get(p.id);
            if (list != null && list.length() > 0) cache.put(String.valueOf(p.id), packJson(p.title, p.image, list));
        }
    }

    /**
     * Switches the missing packs on in batches, reads their DCCons, and puts the user's selection back.
     */
    private static void lookUp(Template t, List<String> selection, List<String> missing, JSONObject cache)
            throws IOException, JSONException {
        // Written synchronously before the first change, so a crash or kill mid-way is undone on the next run.
        if (!prefs.edit().putString(PREF_RESTORE, new JSONArray(selection).toString()).commit()) {
            throw new IOException("Could not save the DCCon selection before changing it");
        }
        try {
            for (int start = 0; start < missing.size(); start += MAX_ACTIVE) {
                List<String> batch = missing.subList(start, Math.min(missing.size(), start + MAX_ACTIVE));
                save(t, batch);
                readActiveList(t, new HashSet<>(batch), cache);
            }
        } finally {
            restore(t, selection);
        }
    }

    private static void restoreIfPending(Template t) throws IOException, JSONException {
        String pending = prefs.getString(PREF_RESTORE, "");
        if (pending.isEmpty()) return;
        Log.w(TAG, "Restoring the DCCon selection from an interrupted lookup");
        JSONArray array = new JSONArray(pending);
        List<String> selection = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) selection.add(array.getString(i));
        restore(t, selection);
    }

    private static void restore(Template t, List<String> selection) throws IOException, JSONException {
        save(t, selection);
        List<String> now = ids(post(t, "setting", null).optJSONArray("use_list"));
        if (!now.equals(selection)) throw new IOException("DCCon selection was not restored: " + now);
        prefs.edit().remove(PREF_RESTORE).commit();
        Log.i(TAG, "DCCon selection restored (" + selection.size() + " packs)");
    }

    private static void save(Template t, List<String> packIds) throws IOException, JSONException {
        Map<String, String> fields = new LinkedHashMap<>();
        for (int i = 0; i < packIds.size(); i++) fields.put("setting_data[" + i + "]", packIds.get(i));
        JSONObject result = post(t, "setting_save", fields);
        if (!result.optBoolean("result")) throw new IOException("setting_save failed: " + result);
    }

    private static void readActiveList(Template t, Set<String> wanted, JSONObject cache)
            throws IOException, JSONException {
        Map<String, JSONObject> tabs = new LinkedHashMap<>();
        Map<String, JSONArray> dccons = new LinkedHashMap<>();
        int totalPages = 1;
        for (int page = 1; page <= totalPages; page++) {
            Map<String, String> fields = new LinkedHashMap<>(t.listExtras);
            fields.put("page", String.valueOf(page));
            JSONObject json = post(t, "list", fields);
            if (page == 1) totalPages = Math.max(1, Math.min(json.optInt("totalpage", 1), MAX_LIST_PAGES));

            JSONArray tab = json.optJSONArray("tab");
            for (int i = 0; tab != null && i < tab.length(); i++) {
                JSONObject p = tab.getJSONObject(i);
                tabs.put(p.optString("package_idx"), p);
            }
            JSONArray lists = json.optJSONArray("list");
            for (int i = 0; lists != null && i < lists.length(); i++) {
                JSONArray icons = lists.optJSONArray(i);
                for (int j = 0; icons != null && j < icons.length(); j++) {
                    JSONObject d = icons.getJSONObject(j);
                    String pack = d.optString("package_idx");
                    if (!wanted.contains(pack)) continue;
                    JSONArray list = dccons.get(pack);
                    if (list == null) dccons.put(pack, list = new JSONArray());
                    list.put(dcconJson(d.optLong("detail_idx"), d.optString("title"), d.optString("img")));
                }
            }
        }
        for (String pack : wanted) {
            JSONObject tab = tabs.get(pack);
            JSONArray list = dccons.get(pack);
            // A pack the list doesn't return (expired, for example) is cached empty so it isn't looked up again.
            cache.put(pack, packJson(tab == null ? "" : tab.optString("title"),
                    tab == null ? "" : tab.optString("img"), list == null ? new JSONArray() : list));
        }
        Log.i(TAG, "Read " + dccons.size() + " of " + wanted.size() + " packs from " + totalPages + " list pages");
    }

    /**
     * Hands the switched-off packs to the catalog, in the server's order, with titles from the setting list.
     * @param inactiveList The server's unuse_list, or null to use every cached pack that isn't active.
     */
    private static void publish(JSONArray inactiveList, JSONObject cache) throws JSONException {
        List<String> order = new ArrayList<>();
        Map<String, JSONObject> info = new LinkedHashMap<>();
        if (inactiveList != null) {
            for (int i = 0; i < inactiveList.length(); i++) {
                JSONObject p = inactiveList.getJSONObject(i);
                order.add(p.optString("package_idx"));
                info.put(p.optString("package_idx"), p);
            }
        } else {
            JSONArray names = cache.names();
            for (int i = 0; names != null && i < names.length(); i++) order.add(names.getString(i));
        }

        List<Catalog.Pack> packs = new ArrayList<>();
        List<Catalog.Dccon> dccons = new ArrayList<>();
        for (String id : order) {
            JSONObject cached = cache.optJSONObject(id);
            if (cached == null) continue;
            long pack = Long.parseLong(id);
            JSONObject p = info.get(id);
            String title = p != null ? p.optString("title") : cached.optString("title");
            String icon = p != null ? p.optString("img") : cached.optString("icon");
            packs.add(new Catalog.Pack(pack, title, icon, false));
            JSONArray list = cached.optJSONArray("dccons");
            for (int i = 0; list != null && i < list.length(); i++) {
                JSONObject d = list.getJSONObject(i);
                long detail = d.optLong("d");
                String alt = d.optString("alt");
                String img = d.optString("img");
                dccons.add(new Catalog.Dccon(DcconSearchPatch.newIcon(detail, pack, alt, img), pack, detail, alt, img));
            }
        }
        Catalog.setInactive(packs, dccons);
        if (inactiveList != null) NextcloudSync.exportCatalogAsync();
        Log.i(TAG, packs.size() + " switched-off packs, " + dccons.size() + " DCCons searchable");
    }

    // region HTTP

    private static JSONObject post(Template t, String type, Map<String, String> fields) throws IOException, JSONException {
        FormBody.Builder form = new FormBody.Builder();
        for (Map.Entry<String, String> e : t.auth.entrySet()) form.add(e.getKey(), e.getValue());
        form.add("type", type);
        if (fields != null) for (Map.Entry<String, String> e : fields.entrySet()) form.add(e.getKey(), e.getValue());

        Request request = new Request.Builder().url(t.url).headers(t.headers).post(form.build()).build();
        try (Response response = CLIENT.newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException("dccon.php " + type + ": HTTP " + response.code());
            ResponseBody body = response.body();
            String text = body == null ? "" : body.string().trim();
            // Some answers are wrapped in an array: [{"result":true,"cause":"success"}]
            if (text.startsWith("[")) {
                JSONArray array = new JSONArray(text);
                return array.length() == 0 ? new JSONObject() : array.getJSONObject(0);
            }
            return new JSONObject(text);
        }
    }

    private static String value(FormBody form, String name) {
        for (int i = 0; i < form.size(); i++) if (form.name(i).equals(name)) return form.value(i);
        return null;
    }

    // endregion

    // region Cache: {"<pack>": {title, icon, dccons: [{d, alt, img}]}}

    private static List<String> ids(JSONArray list) {
        List<String> out = new ArrayList<>();
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject p = list.optJSONObject(i);
            if (p != null && !p.optString("package_idx").isEmpty()) out.add(p.optString("package_idx"));
        }
        return out;
    }

    private static JSONObject dcconJson(long detail, String alt, String img) throws JSONException {
        return new JSONObject().put("d", detail).put("alt", alt == null ? "" : alt).put("img", img == null ? "" : img);
    }

    private static JSONObject packJson(String title, String icon, JSONArray dccons) throws JSONException {
        return new JSONObject().put("title", title).put("icon", icon).put("dccons", dccons);
    }

    private static JSONObject readCache() {
        if (cacheFile == null || !cacheFile.exists()) return new JSONObject();
        try (FileInputStream in = new FileInputStream(cacheFile)) {
            byte[] buf = new byte[(int) cacheFile.length()];
            int n = 0;
            while (n < buf.length) {
                int r = in.read(buf, n, buf.length - n);
                if (r < 0) break;
                n += r;
            }
            return new JSONObject(new String(buf, 0, n, StandardCharsets.UTF_8));
        } catch (IOException | JSONException ex) {
            Log.w(TAG, "Unreadable cache, starting over", ex);
            return new JSONObject();
        }
    }

    private static void writeCache(JSONObject cache) throws IOException {
        File tmp = new File(cacheFile.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(cache.toString().getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(cacheFile)) throw new IOException("Could not write " + cacheFile);
    }

    // endregion
}
