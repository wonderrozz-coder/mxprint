package ru.mxprint.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Сохранённые профили печати: масштаб, сдвиги X/Y, подача и повороты.
 * Хранятся в SharedPreferences в JSON (profiles_json).
 */
public final class Profiles {
    public static final int MIN_SCALE = 30;
    public static final int MAX_SCALE = 150;
    public static final double MAX_SHIFT_MM = 30.0;
    public static final double MIN_FEED_MM = 0.0;
    public static final double MAX_FEED_MM = 30.0;
    public static final int DEFAULT_SCALE = 79;
    public static final double DEFAULT_OX = 7.0;
    public static final double DEFAULT_OY = -2.0;
    public static final double DEFAULT_FEED = 4.8;

    public static final class Profile {
        public int scalePct = DEFAULT_SCALE;
        public double offsetX = DEFAULT_OX;
        public double offsetY = DEFAULT_OY;
        public double feed = DEFAULT_FEED;
        public int rotation = 0;
        public final LinkedHashMap<String, Integer> rotations = new LinkedHashMap<>();
    }

    private static final String PREFS = "mxprint";
    private static final String KEY = "profiles_json";

    private final SharedPreferences prefs;
    public final LinkedHashMap<String, Profile> profiles = new LinkedHashMap<>();
    public String selected = "";

    public Profiles(Context ctx) {
        prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        load();
    }

    public static int normalizeAngle(int angle) {
        int a = angle % 360;
        if (a < 0) {
            a += 360;
        }
        return a == 90 || a == 180 || a == 270 ? a : 0;
    }

    public static double clamp(double value, double min, double max) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }

    private void seed() {
        profiles.clear();
        profiles.put("Профиль 1", new Profile());
        selected = "Профиль 1";
        save();
    }

    private void load() {
        String raw = prefs.getString(KEY, null);
        if (raw == null) {
            seed();
            return;
        }
        try {
            JSONObject root = new JSONObject(raw);
            JSONObject profs = root.optJSONObject("profiles");
            if (profs != null) {
                java.util.Iterator<String> keys = profs.keys();
                while (keys.hasNext()) {
                    String name = keys.next();
                    JSONObject o = profs.optJSONObject(name);
                    if (o == null) {
                        continue;
                    }
                    Profile p = new Profile();
                    p.scalePct = (int) Math.round(clamp(o.optDouble("scale_pct", DEFAULT_SCALE), MIN_SCALE, MAX_SCALE));
                    p.offsetX = clamp(o.optDouble("offset_x_mm", DEFAULT_OX), -MAX_SHIFT_MM, MAX_SHIFT_MM);
                    p.offsetY = clamp(o.optDouble("offset_y_mm", DEFAULT_OY), -MAX_SHIFT_MM, MAX_SHIFT_MM);
                    p.feed = clamp(o.optDouble("feed_mm", DEFAULT_FEED), MIN_FEED_MM, MAX_FEED_MM);
                    p.rotation = normalizeAngle(o.optInt("rotation", 0));
                    JSONObject rots = o.optJSONObject("rotations");
                    if (rots != null) {
                        java.util.Iterator<String> rk = rots.keys();
                        while (rk.hasNext()) {
                            String key = rk.next();
                            p.rotations.put(key, normalizeAngle(rots.optInt(key, 0)));
                        }
                    }
                    profiles.put(name, p);
                }
            }
            selected = root.optString("selected", "");
            if (profiles.isEmpty()) {
                seed();
            } else if (!profiles.containsKey(selected)) {
                selected = profiles.keySet().iterator().next();
            }
        } catch (Exception e) {
            seed();
        }
    }

    public void save() {
        try {
            JSONObject root = new JSONObject();
            root.put("selected", selected);
            JSONObject profs = new JSONObject();
            for (Map.Entry<String, Profile> e : profiles.entrySet()) {
                Profile p = e.getValue();
                JSONObject o = new JSONObject();
                o.put("scale_pct", p.scalePct);
                o.put("offset_x_mm", p.offsetX);
                o.put("offset_y_mm", p.offsetY);
                o.put("feed_mm", p.feed);
                o.put("rotation", normalizeAngle(p.rotation));
                JSONObject rots = new JSONObject();
                for (Map.Entry<String, Integer> r : p.rotations.entrySet()) {
                    rots.put(r.getKey(), normalizeAngle(r.getValue()));
                }
                o.put("rotations", rots);
                profs.put(e.getKey(), o);
            }
            root.put("profiles", profs);
            prefs.edit().putString(KEY, root.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    public Profile current() {
        Profile p = profiles.get(selected);
        if (p == null) {
            seed();
            p = profiles.get(selected);
        }
        return p;
    }
}
