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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * Keeps the DCCons of every owned pack searchable and sendable, including packs switched off in 디시콘 설정.
 * <p>
 * DCInside 5.3.30 loads the picker one tab at a time (api/dccon/tab, then api/dccon/tab-item per pack), so the
 * picker only ever holds the DCCons of the tabs the user opened. This class lists every owned pack with
 * dccon.php type=setting, fetches the DCCons of each pack it hasn't cached with api/dccon/tab-item (which also
 * answers for switched-off packs), and caches them in {@link #CACHE_FILE}. DCCon numbers don't change, so each
 * pack is fetched once.
 * <p>
 * Requests reuse app_id, user_id and the headers of the app's own last DCCon tab request ({@link #capture}).
 */
public final class OwnedPacks {
    private static final String TAG = "DcconOwnedPacks";
    private static final String CACHE_FILE = "dccon_owned_packs.json";
    private static final String PREFS = "dccon_owned_packs";
    private static final String PREF_RESTORE = "restoreSelection";
    private static final long REFRESH_INTERVAL_MS = TimeUnit.MINUTES.toMillis(30);

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build();

    private static final class Template {
        /** api/dccon.php. */
        final HttpUrl dcconApi;
        /** api/dccon/tab-item with app_id and user_id. */
        final HttpUrl tabItem;
        final Headers headers;
        /** app_id and user_id. */
        final Map<String, String> auth;

        Template(HttpUrl dcconApi, HttpUrl tabItem, Headers headers, Map<String, String> auth) {
            this.dcconApi = dcconApi;
            this.tabItem = tabItem;
            this.headers = headers;
            this.auth = auth;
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
     * Called from the app's API interceptor with every request. Keeps the auth and headers of the DCCon tab requests.
     */
    public static void capture(Request request) {
        try {
            HttpUrl url = request.url();
            String path = url.encodedPath();
            if (!path.equals("/api/dccon/tab") && !path.equals("/api/dccon/tab-item")) return;
            String appId = url.queryParameter("app_id");
            String userId = url.queryParameter("user_id");
            if (appId == null || userId == null) return;

            Map<String, String> auth = new LinkedHashMap<>();
            auth.put("app_id", appId);
            auth.put("user_id", userId);
            HttpUrl tabItem = url.newBuilder().encodedPath("/api/dccon/tab-item").query(null)
                    .addQueryParameter("app_id", appId).addQueryParameter("user_id", userId).build();
            HttpUrl dcconApi = url.newBuilder().encodedPath("/api/dccon.php").query(null).build();
            template = new Template(dcconApi, tabItem, request.headers(), auth);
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
                // Only a complete refresh starts the waiting time; otherwise the next picker open tries again.
                if (refresh()) {
                    synchronized (OwnedPacks.class) {
                        lastRefresh = System.currentTimeMillis();
                    }
                }
            } catch (Throwable ex) {
                Log.e(TAG, "Refreshing owned DCCon packs failed", ex);
            } finally {
                refreshing = false;
            }
        });
    }

    /**
     * @return True if every owned pack is cached now.
     */
    private static boolean refresh() throws IOException, JSONException {
        Template t = template;
        if (t == null) {
            Log.w(TAG, "No DCCon tab request seen yet");
            return false;
        }

        restoreIfPending(t);

        JSONObject setting = post(t, "setting", null);
        JSONArray activeList = setting.optJSONArray("use_list");
        JSONArray inactiveList = setting.optJSONArray("unuse_list");
        if (ids(activeList).isEmpty()) throw new IOException("Owned DCCon list is empty: " + setting);

        JSONObject cache = readCache();
        rememberActive(cache);

        List<JSONObject> owned = new ArrayList<>();
        addAll(owned, activeList);
        addAll(owned, inactiveList);
        int fetched = 0;
        int failed = 0;
        for (JSONObject p : owned) {
            String id = p.optString("package_idx");
            if (id.isEmpty() || cache.has(id)) continue;
            try {
                cache.put(id, packJson(p.optString("title"), p.optString("img"), fetchPack(t, id)));
            } catch (IOException | JSONException ex) {
                // Not cached, so it is tried again on the next refresh; the other packs still go ahead.
                Log.w(TAG, "Fetching DCCon pack " + id + " failed", ex);
                failed++;
                continue;
            }
            // Save as we go, so an interrupted first run doesn't start over.
            if (++fetched % 20 == 0) writeCache(cache);
        }
        if (fetched > 0 || failed > 0) Log.i(TAG, "Fetched the DCCons of " + fetched + " packs, " + failed + " failed");
        // Only owned packs, in the server's order: packs the account no longer owns would otherwise come back on the
        // next start, and the same order there publishes the same catalog, which then isn't uploaded again.
        JSONObject ordered = new JSONObject();
        for (JSONObject p : owned) {
            String id = p.optString("package_idx");
            JSONObject cached = cache.optJSONObject(id);
            if (cached != null) ordered.put(id, cached);
        }
        writeCache(ordered);
        publish(owned, ordered);
        return failed == 0;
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
     * The DCCons of one owned pack, from api/dccon/tab-item: {"list": [[{detail_idx, package_idx, title, img}]]}.
     * A pack whose list comes back empty (expired, for example) is cached empty so it isn't fetched again.
     */
    private static JSONArray fetchPack(Template t, String pack) throws IOException, JSONException {
        HttpUrl url = t.tabItem.newBuilder().addQueryParameter("package_idx", pack).build();
        JSONObject json = new JSONObject(call(new Request.Builder().url(url).headers(t.headers)
                .post(new FormBody.Builder().build()).build(), "tab-item " + pack));
        JSONArray lists = json.optJSONArray("list");
        // An error answer such as {"result":false} has no list; don't cache it as an empty pack.
        if (lists == null) throw new IOException("tab-item " + pack + ": " + json);
        JSONArray out = new JSONArray();
        for (int i = 0; lists != null && i < lists.length(); i++) {
            JSONArray icons = lists.optJSONArray(i);
            for (int j = 0; icons != null && j < icons.length(); j++) {
                JSONObject d = icons.getJSONObject(j);
                long detail = d.optLong("detail_idx");
                if (!pack.equals(d.optString("package_idx")) || detail <= 0) continue;
                out.put(dcconJson(detail, d.optString("title"), d.optString("img")));
            }
        }
        return out;
    }

    private static void addAll(List<JSONObject> out, JSONArray list) {
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject p = list.optJSONObject(i);
            if (p != null) out.add(p);
        }
    }

    /**
     * Finishes putting back the user's selection after a lookup by an older version of this patch (5.3.20),
     * which switched packs on temporarily, was interrupted.
     */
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

    /**
     * Hands the cached packs to the catalog, in the server's order (active packs first).
     * @param owned The server's owned packs, or null to use every cached pack.
     */
    private static void publish(List<JSONObject> owned, JSONObject cache) throws JSONException {
        List<String> order = new ArrayList<>();
        Map<String, JSONObject> info = new LinkedHashMap<>();
        if (owned != null) {
            for (JSONObject p : owned) {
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
            // The server signs image URLs per request, so a fresh one would change the catalog (and re-upload it)
            // on every refresh. The cached one stays valid.
            String icon = !cached.optString("icon").isEmpty() ? cached.optString("icon")
                    : p != null ? p.optString("img") : "";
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
        Catalog.setCached(packs, dccons);
        if (owned != null) NextcloudSync.exportCatalogAsync();
        Log.i(TAG, packs.size() + " owned packs cached, " + dccons.size() + " DCCons; "
                + Catalog.dccons().size() + " searchable");
    }

    // region HTTP

    private static JSONObject post(Template t, String type, Map<String, String> fields) throws IOException, JSONException {
        FormBody.Builder form = new FormBody.Builder();
        for (Map.Entry<String, String> e : t.auth.entrySet()) form.add(e.getKey(), e.getValue());
        form.add("type", type);
        if (fields != null) for (Map.Entry<String, String> e : fields.entrySet()) form.add(e.getKey(), e.getValue());

        String text = call(new Request.Builder().url(t.dcconApi).headers(t.headers).post(form.build()).build(),
                "dccon.php " + type);
        // Some answers are wrapped in an array: [{"result":true,"cause":"success"}]
        if (text.startsWith("[")) {
            JSONArray array = new JSONArray(text);
            return array.length() == 0 ? new JSONObject() : array.getJSONObject(0);
        }
        return new JSONObject(text);
    }

    private static String call(Request request, String what) throws IOException {
        try (Response response = CLIENT.newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException(what + ": HTTP " + response.code());
            ResponseBody body = response.body();
            return body == null ? "" : body.string().trim();
        }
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
