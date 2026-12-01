package app.revanced.extension.dcinside.dcconsearch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The DCCons the user owns: the active packs as last loaded by the app's DCCon picker,
 * followed by the switched-off packs found by {@link OwnedPacks}.
 */
public final class Catalog {
    public static final class Pack {
        public final long id;
        public final String title;
        public final String image;
        /** False for an owned pack that is switched off in 디시콘 설정 (not shown in the picker). */
        public final boolean active;

        public Pack(long id, String title, String image) {
            this(id, title, image, true);
        }

        public Pack(long id, String title, String image, boolean active) {
            this.id = id;
            this.title = title == null ? "" : title;
            this.image = image == null ? "" : image;
            this.active = active;
        }
    }

    public static final class Dccon {
        /** The app's own DCCon object, handed back to the app to send it. */
        public final Object icon;
        public final long pack;
        public final long detail;
        public final String title;
        public final String image;

        public Dccon(Object icon, long pack, long detail, String title, String image) {
            this.icon = icon;
            this.pack = pack;
            this.detail = detail;
            this.title = title == null ? "" : title;
            this.image = image == null ? "" : image;
        }

        /** Same key format as the userscript and edits.json: "<package>:<detail>". */
        public String key() {
            return pack + ":" + detail;
        }
    }

    private static List<Pack> activePacks = Collections.emptyList();
    private static List<Dccon> activeDccons = Collections.emptyList();
    private static List<Pack> inactivePacks = Collections.emptyList();
    private static List<Dccon> inactiveDccons = Collections.emptyList();

    private static volatile List<Pack> packs = Collections.emptyList();
    private static volatile List<Dccon> dccons = Collections.emptyList();
    private static volatile Map<Long, Pack> packById = Collections.emptyMap();
    private static volatile int version;

    private Catalog() {
    }

    /** The picker's (active) packs and DCCons. */
    public static synchronized void set(List<Pack> newPacks, List<Dccon> newDccons) {
        activePacks = new ArrayList<>(newPacks);
        activeDccons = new ArrayList<>(newDccons);
        rebuild();
    }

    /**
     * Owned packs and DCCons known from {@link OwnedPacks}' cache: switched-off packs, and active packs whose DCCons
     * the picker hasn't loaded (5.3.30 loads them one tab at a time).
     */
    public static synchronized void setCached(List<Pack> newPacks, List<Dccon> newDccons) {
        inactivePacks = new ArrayList<>(newPacks);
        inactiveDccons = new ArrayList<>(newDccons);
        rebuild();
    }

    /** True once the app delivered its owned DCCon list in this process. */
    public static synchronized boolean hasPickerData() {
        return !activePacks.isEmpty();
    }

    /** The picker's packs and DCCons, for remembering their DCCon numbers. */
    static synchronized List<Pack> activePacks() {
        return new ArrayList<>(activePacks);
    }

    static synchronized List<Dccon> activeDccons() {
        return new ArrayList<>(activeDccons);
    }

    private static void rebuild() {
        Map<Long, Pack> byId = new HashMap<>();
        List<Pack> allPacks = new ArrayList<>(activePacks);
        List<Dccon> allDccons = new ArrayList<>(activeDccons);
        Set<Long> loaded = new HashSet<>();
        for (Dccon d : activeDccons) loaded.add(d.pack);
        for (Pack p : activePacks) byId.put(p.id, p);
        for (Pack p : inactivePacks) {
            if (byId.containsKey(p.id)) continue;  // Active: the picker's own entry wins.
            byId.put(p.id, p);
            allPacks.add(p);
        }
        for (Dccon d : inactiveDccons) {
            // Cached DCCons fill in every pack the picker didn't deliver DCCons for, active or not.
            if (byId.containsKey(d.pack) && !loaded.contains(d.pack)) allDccons.add(d);
        }
        packs = Collections.unmodifiableList(allPacks);
        dccons = Collections.unmodifiableList(allDccons);
        packById = byId;
        version++;
    }

    public static List<Pack> packs() {
        return packs;
    }

    public static List<Dccon> dccons() {
        return dccons;
    }

    public static Pack pack(long id) {
        return packById.get(id);
    }

    public static int version() {
        return version;
    }

    /**
     * The owned packs and their DCCons for catalog.json, which agent taggers read:
     * [{id, title, icon, active, dccons: [{d, alt, img}]}]: the picker's packs in its order, then switched-off packs.
     */
    public static synchronized JSONArray toJson() throws JSONException {
        Map<Long, JSONArray> byPack = new LinkedHashMap<>();
        for (Dccon d : dccons) {
            JSONArray list = byPack.get(d.pack);
            if (list == null) byPack.put(d.pack, list = new JSONArray());
            list.put(new JSONObject()
                    .put("d", String.valueOf(d.detail))
                    .put("alt", d.title)
                    .put("img", d.image));
        }
        JSONArray out = new JSONArray();
        for (Pack p : packs) {
            JSONArray list = byPack.get(p.id);
            out.put(new JSONObject()
                    .put("id", String.valueOf(p.id))
                    .put("title", p.title)
                    .put("icon", p.image)
                    .put("active", p.active)
                    .put("dccons", list == null ? new JSONArray() : list));
        }
        return out;
    }
}
