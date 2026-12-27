package com.lelong.k4811.radio;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Environment;
import android.text.TextUtils;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class LogoManager {
    private static final String PREFS = "k4811_radio_prefs";
    private static final String[] RB_HOSTS = new String[]{
            "https://de1.api.radio-browser.info",
            "https://at1.api.radio-browser.info",
            "https://nl1.api.radio-browser.info"
    };

    public static class StationCandidate {
        public String name;
        public String state;
        public String tags;
        public String favicon;
        public int score;
        public Bitmap preview;
    }

    private final Context ctx;
    private final SharedPreferences prefs;
    private final Map<String, Bitmap> memCache = new HashMap<>();

    public LogoManager(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = this.ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public boolean isAutoFetchEnabled() {
        return prefs.getBoolean("auto_logo", true);
    }

    public void setAutoFetchEnabled(boolean enabled) {
        prefs.edit().putBoolean("auto_logo", enabled).apply();
    }

    public String getCity() {
        return prefs.getString("city", "");
    }

    public String getState() {
        return prefs.getString("state", "");
    }

    public void setLocation(String city, String state) {
        prefs.edit()
                .putString("city", city == null ? "" : city.trim())
                .putString("state", state == null ? "" : state.trim())
                .apply();
    }

    public String getSavedStationName(String key) {
        return prefs.getString("name_" + key, "");
    }

    public void saveStationName(String key, String name) {
        if (!TextUtils.isEmpty(name)) {
            prefs.edit().putString("name_" + key, name.trim()).apply();
        }
    }

    public static String makeKey(boolean isAm, String freqDisplay) {
        return (isAm ? "AM_" : "FM_") + freqDisplay;
    }

    private File getExternalLogoDir() {
        File dir = new File(Environment.getExternalStorageDirectory(), "K4811/radio");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    private File getInternalLogoDir() {
        File dir = new File(ctx.getFilesDir(), "logos");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    public Bitmap loadLocalLogo(String key) {
        synchronized (memCache) {
            Bitmap cached = memCache.get(key);
            if (cached != null && !cached.isRecycled()) return cached;
        }
        File[] candidates = new File[]{
                new File(getExternalLogoDir(), key + ".png"),
                new File(getExternalLogoDir(), key + ".jpg"),
                new File(getInternalLogoDir(), key + ".png"),
                new File(getInternalLogoDir(), key + ".jpg")
        };
        for (File f : candidates) {
            if (f.exists() && f.length() > 100) {
                Bitmap bmp = BitmapFactory.decodeFile(f.getAbsolutePath());
                if (bmp != null) {
                    synchronized (memCache) {
                        memCache.put(key, bmp);
                    }
                    return bmp;
                }
            }
        }
        return null;
    }

    public void saveLogo(String key, Bitmap bmp) {
        if (bmp == null) return;
        Bitmap scaled = scaleDown(bmp, 512);
        synchronized (memCache) {
            memCache.put(key, scaled);
        }
        writePng(new File(getInternalLogoDir(), key + ".png"), scaled);
        writePng(new File(getExternalLogoDir(), key + ".png"), scaled);
    }

    private void writePng(File file, Bitmap bmp) {
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            FileOutputStream fos = new FileOutputStream(file);
            bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
            fos.flush();
            fos.close();
        } catch (Exception ignored) {
        }
    }

    private Bitmap scaleDown(Bitmap src, int maxDim) {
        int w = src.getWidth(), h = src.getHeight();
        if (w <= maxDim && h <= maxDim) return src;
        float ratio = Math.min((float) maxDim / w, (float) maxDim / h);
        return Bitmap.createScaledBitmap(src, Math.max(1, Math.round(w * ratio)), Math.max(1, Math.round(h * ratio)), true);
    }

    public void detectLocationIfEmpty() {
        if (!TextUtils.isEmpty(getCity()) || !TextUtils.isEmpty(getState())) return;
        try {
            String json = httpGet("http://ip-api.com/json/?fields=status,city,regionName,region", 5000);
            if (!TextUtils.isEmpty(json)) {
                JSONObject o = new JSONObject(json);
                if ("success".equalsIgnoreCase(o.optString("status"))) {
                    String city = o.optString("city", "");
                    String regionName = o.optString("regionName", "");
                    if (!TextUtils.isEmpty(city) || !TextUtils.isEmpty(regionName)) {
                        setLocation(city, regionName);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    public List<StationCandidate> searchCandidatesOnline(boolean isAm, String freqDisplay, String rdsPs) {
        detectLocationIfEmpty();
        String city = normalize(getCity());
        String state = normalize(getState());
        String freqDot = freqDisplay; // e.g. "98.3" or "1100"
        String freqComma = freqDisplay.replace('.', ',');
        String rdsClean = rdsPs != null ? rdsPs.trim() : "";

        List<StationCandidate> results = new ArrayList<>();
        Set<String> seenFavs = new HashSet<>();

        List<String> queries = new ArrayList<>();
        if (rdsClean.length() >= 3 && !rdsClean.matches("^[0-9.,\\s]+$")) {
            queries.add("countrycode=BR&limit=20&hidebroken=true&name=" + urlEnc(rdsClean));
        }
        queries.add("countrycode=BR&limit=35&hidebroken=true&name=" + urlEnc(freqDot));
        if (!freqComma.equals(freqDot)) {
            queries.add("countrycode=BR&limit=35&hidebroken=true&name=" + urlEnc(freqComma));
        }

        for (String q : queries) {
            String resp = queryRadioBrowser(q);
            if (TextUtils.isEmpty(resp)) continue;
            try {
                JSONArray arr = new JSONArray(resp);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    String fav = o.optString("favicon", "").trim();
                    if (TextUtils.isEmpty(fav) || !(fav.startsWith("http://") || fav.startsWith("https://"))) {
                        continue;
                    }
                    if (!seenFavs.add(fav)) continue;

                    String name = o.optString("name", "").trim();
                    String st = o.optString("state", "").trim();
                    String tags = o.optString("tags", "").trim();
                    int votes = o.optInt("votes", 0);
                    int clicks = o.optInt("clickcount", 0);

                    String nName = normalize(name);
                    String nSt = normalize(st);
                    String nTags = normalize(tags);

                    int score = 0;
                    boolean matchesFreq = nName.contains(freqDot) || nName.contains(freqComma) || nTags.contains(freqDot);
                    if (matchesFreq) score += 60;
                    if (!TextUtils.isEmpty(rdsClean) && rdsClean.length() >= 3 && nName.contains(normalize(rdsClean))) {
                        score += 80;
                    }
                    if (!TextUtils.isEmpty(city) && (nName.contains(city) || nSt.contains(city) || nTags.contains(city))) {
                        score += 70;
                    }
                    if (!TextUtils.isEmpty(state) && (nSt.contains(state) || nName.contains(state) || nTags.contains(state))) {
                        score += 45;
                    }
                    if (isAm && nName.contains("am")) score += 20;
                    if (!isAm && nName.contains("fm")) score += 15;
                    score += Math.min(25, votes / 5 + clicks / 50);

                    StationCandidate sc = new StationCandidate();
                    sc.name = name;
                    sc.state = st;
                    sc.tags = tags;
                    sc.favicon = fav;
                    sc.score = score;
                    results.add(sc);
                }
            } catch (Exception ignored) {
            }
            if (results.size() >= 15) break;
        }

        Collections.sort(results, new Comparator<StationCandidate>() {
            @Override
            public int compare(StationCandidate a, StationCandidate b) {
                return Integer.compare(b.score, a.score);
            }
        });
        return results;
    }

    public StationCandidate fetchBestLogoOnline(boolean isAm, String freqDisplay, String rdsPs) {
        String key = makeKey(isAm, freqDisplay);
        List<StationCandidate> candidates = searchCandidatesOnline(isAm, freqDisplay, rdsPs);
        int tries = Math.min(6, candidates.size());
        for (int i = 0; i < tries; i++) {
            StationCandidate c = candidates.get(i);
            Bitmap bmp = downloadBitmap(c.favicon);
            if (bmp != null && bmp.getWidth() >= 32 && bmp.getHeight() >= 32) {
                c.preview = bmp;
                saveLogo(key, bmp);
                saveStationName(key, c.name);
                return c;
            }
        }
        return null;
    }

    public Bitmap downloadBitmap(String urlStr) {
        HttpURLConnection conn = null;
        try {
            String cur = urlStr;
            for (int hop = 0; hop < 4; hop++) {
                URL u = new URL(cur);
                conn = (HttpURLConnection) u.openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(8000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", "K4811RadioLogos/1.0 (Android)");
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (TextUtils.isEmpty(loc)) return null;
                    cur = loc.startsWith("http") ? loc : new URL(u, loc).toString();
                    continue;
                }
                if (code != 200) return null;
                InputStream is = conn.getInputStream();
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n, total = 0;
                while ((n = is.read(buf)) > 0 && total < 2 * 1024 * 1024) {
                    baos.write(buf, 0, n);
                    total += n;
                }
                is.close();
                byte[] bytes = baos.toByteArray();
                return BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private String queryRadioBrowser(String query) {
        for (String host : RB_HOSTS) {
            try {
                String res = httpGet(host + "/json/stations/search?" + query, 6000);
                if (!TextUtils.isEmpty(res) && res.trim().startsWith("[")) {
                    return res;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private String httpGet(String urlStr, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestProperty("User-Agent", "K4811RadioLogos/1.0 (Android)");
        try {
            if (conn.getResponseCode() != 200) return null;
            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }

    private static String urlEnc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String normalize(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD);
        return n.replaceAll("\\p{InCombiningDiacriticalMarks}+", "").toLowerCase(Locale.ROOT).trim();
    }
}
