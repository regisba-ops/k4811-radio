package com.lelong.k4811.radio;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class PresetStore {
    public static final String ACTION_HOME_FAVS_CHANGED = "com.regiscar.radio.HOME_FAVS_CHANGED";
    public static final int MAX_HOME_FAVORITES = 6;
    private static final String PREFS = "k4811_presets_prefs";
    private static final String KEY_HOME_FAVS = "home_favorites_v1";
    private final SharedPreferences prefs;

    public static class HomeFavStation {
        public final boolean isAm;
        public final String freq;
        public final String name;

        public HomeFavStation(boolean isAm, String freq, String name) {
            this.isAm = isAm;
            this.freq = freq == null ? "" : freq.trim();
            this.name = name == null ? "" : name.trim();
        }

        public String key() {
            return (isAm ? "AM_" : "FM_") + freq;
        }
    }

    public PresetStore(Context ctx) {
        this.prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private File getConfigFile() {
        return new File(Environment.getExternalStorageDirectory(), "K4811/radio/radio.config.json");
    }

    public File getHomeFavoritesFile() {
        return new File(Environment.getExternalStorageDirectory(), "K4811/radio/home_favorites.json");
    }

    public List<HomeFavStation> loadHomeFavorites() {
        List<HomeFavStation> list = new ArrayList<>();
        String jsonStr = null;
        try {
            File f = getHomeFavoritesFile();
            if (f.exists() && f.length() > 5) {
                BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();
                jsonStr = sb.toString();
            }
        } catch (Exception ignored) {
        }
        if (jsonStr == null || jsonStr.isEmpty()) {
            jsonStr = prefs.getString(KEY_HOME_FAVS, null);
        }
        if (jsonStr != null && !jsonStr.isEmpty()) {
            try {
                JSONObject root = new JSONObject(jsonStr);
                JSONArray arr = root.optJSONArray("favorites");
                if (arr != null) {
                    Set<String> seen = new LinkedHashSet<>();
                    for (int i = 0; i < arr.length() && list.size() < MAX_HOME_FAVORITES; i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        boolean am = "AM".equalsIgnoreCase(o.optString("band", "FM"));
                        String freq = o.optString("freq", "").trim();
                        String name = o.optString("name", "").trim();
                        if (freq.isEmpty()) continue;
                        String k = (am ? "AM_" : "FM_") + freq;
                        if (seen.add(k)) {
                            list.add(new HomeFavStation(am, freq, name));
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return list;
    }

    public void saveHomeFavorites(List<HomeFavStation> favs) {
        List<HomeFavStation> clean = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (favs != null) {
            for (HomeFavStation h : favs) {
                if (h == null || h.freq.isEmpty()) continue;
                String k = h.key();
                if (seen.add(k)) {
                    clean.add(h);
                    if (clean.size() >= MAX_HOME_FAVORITES) break;
                }
            }
        }
        try {
            JSONObject root = new JSONObject();
            root.put("version", 1);
            root.put("updatedAt", System.currentTimeMillis());
            JSONArray arr = new JSONArray();
            for (HomeFavStation h : clean) {
                JSONObject o = new JSONObject();
                o.put("band", h.isAm ? "AM" : "FM");
                o.put("freq", h.freq);
                o.put("name", h.name);
                arr.put(o);
            }
            root.put("favorites", arr);
            String payload = root.toString(2);
            prefs.edit().putString(KEY_HOME_FAVS, payload).apply();

            File f = getHomeFavoritesFile();
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(payload.getBytes("UTF-8"));
            fos.flush();
            fos.close();
        } catch (Exception ignored) {
        }
    }

    public int getHomeFavoriteSlot(boolean isAm, String freq) {
        String key = (isAm ? "AM_" : "FM_") + (freq == null ? "" : freq.trim());
        List<HomeFavStation> list = loadHomeFavorites();
        for (int i = 0; i < list.size(); i++) {
            if (key.equals(list.get(i).key())) return i + 1;
        }
        return 0;
    }

    public int toggleHomeFavorite(boolean isAm, String freq, String name) {
        String cleanFreq = freq == null ? "" : freq.trim();
        String key = (isAm ? "AM_" : "FM_") + cleanFreq;
        List<HomeFavStation> list = loadHomeFavorites();
        for (int i = 0; i < list.size(); i++) {
            if (key.equals(list.get(i).key())) {
                list.remove(i);
                saveHomeFavorites(list);
                return 0; // removed
            }
        }
        if (list.size() >= MAX_HOME_FAVORITES) {
            return -1; // full
        }
        list.add(new HomeFavStation(isAm, cleanFreq, name == null ? "" : name));
        saveHomeFavorites(list);
        return list.size(); // 1..6
    }

    public List<String> loadStationList(boolean isAm) {
        String key = isAm ? "station_list_AM" : "station_list_FM";
        String savedJson = prefs.getString(key, null);
        List<String> list = new ArrayList<>();

        if (savedJson != null && !savedJson.isEmpty()) {
            try {
                JSONArray arr = new JSONArray(savedJson);
                for (int i = 0; i < arr.length(); i++) {
                    String s = arr.optString(i, "").trim();
                    if (!s.isEmpty() && !list.contains(s)) list.add(s);
                }
            } catch (Exception ignored) {
            }
        }

        if (prefs.getBoolean(isAm ? "cleared_AM" : "cleared_FM", false)) {
            return list;
        }

        if (!list.isEmpty()) {
            return list;
        }

        // Fallback: load from /sdcard/K4811/radio/radio.config.json (all FM bands or AM bands merged)
        Set<String> fromFile = new LinkedHashSet<>();
        try {
            File f = getConfigFile();
            if (f.exists() && f.length() > 10) {
                BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();
                JSONObject root = new JSONObject(sb.toString());
                JSONObject bands = root.optJSONObject("bands");
                if (bands != null) {
                    String[] bandKeys = isAm ? new String[]{"AM1", "AM2"} : new String[]{"FM1", "FM2", "FM3"};
                    for (String bk : bandKeys) {
                        JSONObject b = bands.optJSONObject(bk);
                        if (b == null) continue;
                        for (int i = 1; i <= 40; i++) {
                            String mk = "M" + i;
                            if (b.has(mk)) {
                                double v = b.optDouble(mk, -1);
                                if (v > 0) {
                                    String disp = isAm ? String.valueOf((int) Math.round(v)) : String.format(Locale.US, "%.1f", v);
                                    if (!disp.equals("87.5") || fromFile.isEmpty()) {
                                        fromFile.add(disp);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }

        if (!fromFile.isEmpty()) {
            list.addAll(fromFile);
            sortStations(list);
            return list;
        }

        // Sensible defaults if nothing saved yet
        if (isAm) {
            int[] amDef = new int[]{530, 620, 700, 820, 960, 1100, 1220, 1340, 1500, 1600, 1710};
            for (int v : amDef) list.add(String.valueOf(v));
        } else {
            double[] fmDef = new double[]{88.5, 91.9, 92.7, 94.9, 95.9, 97.1, 98.3, 99.1, 99.5, 102.1, 103.7, 106.7};
            for (double v : fmDef) list.add(String.format(Locale.US, "%.1f", v));
        }
        return list;
    }

    public void saveStationList(boolean isAm, List<String> stations) {
        List<String> clean = new ArrayList<>();
        for (String s : stations) {
            if (s != null && !s.trim().isEmpty() && !clean.contains(s.trim())) {
                clean.add(s.trim());
            }
        }
        sortStations(clean);

        JSONArray arr = new JSONArray();
        for (String s : clean) arr.put(s);
        String key = isAm ? "station_list_AM" : "station_list_FM";
        prefs.edit()
                .putString(key, arr.toString())
                .putBoolean(isAm ? "cleared_AM" : "cleared_FM", clean.isEmpty())
                .apply();

        // Also mirror to /sdcard/K4811/radio/radio.config.json
        try {
            File f = getConfigFile();
            JSONObject root;
            if (f.exists() && f.length() > 10) {
                BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();
                root = new JSONObject(sb.toString());
            } else {
                root = new JSONObject();
                root.put("version", 1);
            }
            JSONObject bands = root.optJSONObject("bands");
            if (bands == null) {
                bands = new JSONObject();
                root.put("bands", bands);
            }
            String bk = isAm ? "AM1" : "FM1";
            JSONObject b = new JSONObject();
            for (int i = 0; i < clean.size(); i++) {
                b.put("M" + (i + 1), Double.parseDouble(clean.get(i)));
            }
            bands.put(bk, b);
            if (clean.isEmpty()) {
                if (isAm) {
                    bands.remove("AM2");
                } else {
                    bands.remove("FM2");
                    bands.remove("FM3");
                }
            }
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(root.toString(2).getBytes("UTF-8"));
            fos.flush();
            fos.close();
        } catch (Exception ignored) {
        }
    }

    public void clearStationList(boolean isAm) {
        saveStationList(isAm, new ArrayList<String>());
        // Also remove cleared band stations from the 6 Home Favorites so stale tiles disappear
        List<HomeFavStation> favs = loadHomeFavorites();
        List<HomeFavStation> kept = new ArrayList<>();
        boolean changed = false;
        for (HomeFavStation h : favs) {
            if (h.isAm == isAm) {
                changed = true;
            } else {
                kept.add(h);
            }
        }
        if (changed) {
            saveHomeFavorites(kept);
        }
    }

    public static void sortStations(List<String> list) {
        Collections.sort(list, new Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                try {
                    return Double.compare(Double.parseDouble(a), Double.parseDouble(b));
                } catch (Exception e) {
                    return a.compareTo(b);
                }
            }
        });
    }
}
