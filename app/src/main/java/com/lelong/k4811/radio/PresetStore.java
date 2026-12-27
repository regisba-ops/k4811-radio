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
    private static final String PREFS = "k4811_presets_prefs";
    private final SharedPreferences prefs;

    public PresetStore(Context ctx) {
        this.prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private File getConfigFile() {
        return new File(Environment.getExternalStorageDirectory(), "K4811/radio/radio.config.json");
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
        prefs.edit().putString(key, arr.toString()).apply();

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
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(root.toString(2).getBytes("UTF-8"));
            fos.flush();
            fos.close();
        } catch (Exception ignored) {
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
