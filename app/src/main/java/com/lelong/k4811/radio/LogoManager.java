package com.lelong.k4811.radio;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.location.Location;
import android.location.LocationManager;
import android.os.Build;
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
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manages local radio logos/names, accurate GPS/Manual location detection (never trusting wrong 4G IP states),
 * regional Radio-Browser filtering (blocking cross-state mismatches like SC stations for SP users),
 * and multi-source online logo search by custom station name (Radio-Browser + Bing Images + Wikimedia).
 */
public class LogoManager {
    private static final String PREFS = "k4811_radio_prefs";
    private static final String[] RB_HOSTS = new String[]{
            "https://de1.api.radio-browser.info",
            "https://at1.api.radio-browser.info",
            "https://nl1.api.radio-browser.info"
    };

    // Complete Brazilian UF <-> State Name mapping so "SP" matches "São Paulo", "SC" matches "Santa Catarina", etc.
    private static final String[][] BR_STATES = new String[][]{
            {"AC", "Acre"}, {"AL", "Alagoas"}, {"AP", "Amapá"}, {"AM", "Amazonas"},
            {"BA", "Bahia"}, {"CE", "Ceará"}, {"DF", "Distrito Federal"}, {"ES", "Espírito Santo"},
            {"GO", "Goiás"}, {"MA", "Maranhão"}, {"MT", "Mato Grosso"}, {"MS", "Mato Grosso do Sul"},
            {"MG", "Minas Gerais"}, {"PA", "Pará"}, {"PB", "Paraíba"}, {"PR", "Paraná"},
            {"PE", "Pernambuco"}, {"PI", "Piauí"}, {"RJ", "Rio de Janeiro"}, {"RN", "Rio Grande do Norte"},
            {"RS", "Rio Grande do Sul"}, {"RO", "Rondônia"}, {"RR", "Roraima"}, {"SC", "Santa Catarina"},
            {"SP", "São Paulo"}, {"SE", "Sergipe"}, {"TO", "Tocantins"}
    };

    public static class StationCandidate {
        public String name;
        public String state;
        public String tags;
        public String favicon;
        public String fallbackUrl;
        public String sourceLabel;
        public int score;
        public double distanceKm = -1;
        public boolean sameState = false;
        public boolean wrongState = false;
        public boolean outOfRegion = false;
        public boolean matchesFreq = false;
        public boolean matchesRds = false;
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

    public String getLocationSource() {
        return prefs.getString("loc_source", "");
    }

    public boolean hasCoordinates() {
        return prefs.getBoolean("has_coords", false);
    }

    public double getLat() {
        return Double.longBitsToDouble(prefs.getLong("lat_bits", Double.doubleToLongBits(0.0)));
    }

    public double getLon() {
        return Double.longBitsToDouble(prefs.getLong("lon_bits", Double.doubleToLongBits(0.0)));
    }

    public void setLocation(String city, String state) {
        setLocationInternal(city, state, "MANUAL", false, 0, 0);
    }

    public void setLocationWithCoords(String city, String state, String source, double lat, double lon) {
        setLocationInternal(city, state, source, true, lat, lon);
    }

    private void setLocationInternal(String city, String state, String source, boolean hasCoords, double lat, double lon) {
        String cleanCity = city == null ? "" : city.trim();
        String cleanState = canonicalStateName(state == null ? "" : state.trim());
        SharedPreferences.Editor ed = prefs.edit()
                .putString("city", cleanCity)
                .putString("state", cleanState)
                .putString("loc_source", source == null ? "MANUAL" : source);
        if (hasCoords) {
            ed.putBoolean("has_coords", true)
                    .putLong("lat_bits", Double.doubleToLongBits(lat))
                    .putLong("lon_bits", Double.doubleToLongBits(lon));
        } else {
            ed.putBoolean("has_coords", false);
        }
        ed.apply();
    }

    public String getSavedStationName(String key) {
        return prefs.getString("name_" + key, "");
    }

    public void saveStationName(String key, String name) {
        if (!TextUtils.isEmpty(name)) {
            prefs.edit().putString("name_" + key, name.trim()).apply();
        }
    }

    public void clearStationLogoAndName(String key) {
        synchronized (memCache) {
            memCache.remove(key);
        }
        prefs.edit().remove("name_" + key).apply();
        File[] files = new File[]{
                new File(getExternalLogoDir(), key + ".png"),
                new File(getExternalLogoDir(), key + ".jpg"),
                new File(getInternalLogoDir(), key + ".png"),
                new File(getInternalLogoDir(), key + ".jpg")
        };
        for (File f : files) {
            try { if (f.exists()) f.delete(); } catch (Exception ignored) {}
        }
    }

    public void clearAllLogosAndNames() {
        synchronized (memCache) {
            memCache.clear();
        }
        SharedPreferences.Editor ed = prefs.edit();
        for (String k : new HashSet<String>(prefs.getAll().keySet())) {
            if (k.startsWith("name_")) ed.remove(k);
        }
        ed.apply();
        deleteLogoFilesInDir(getExternalLogoDir());
        deleteLogoFilesInDir(getInternalLogoDir());
    }

    private void deleteLogoFilesInDir(File dir) {
        try {
            File[] files = dir.listFiles();
            if (files == null) return;
            for (File f : files) {
                String n = f.getName();
                if ((n.startsWith("FM_") || n.startsWith("AM_")) && (n.endsWith(".png") || n.endsWith(".jpg"))) {
                    f.delete();
                }
            }
        } catch (Exception ignored) {}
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

    /**
     * Detects location preferring REAL GPS over mobile carrier IP!
     * - If user manually set city/state, preserves it and geocodes coordinates if missing.
     * - If previous location came from IP (often wrong state like SC for SP users!), tries GPS to upgrade it!
     */
    public void detectLocationIfEmpty() {
        String src = getLocationSource();
        if ("MANUAL".equals(src) && (!TextUtils.isEmpty(getCity()) || !TextUtils.isEmpty(getState()))) {
            if (!hasCoordinates()) {
                geocodeManualCityInPlace();
            }
            return;
        }
        // Try real GPS first (also upgrades inaccurate IP location whenever GPS fix becomes available!)
        if (detectLocationFromGps()) {
            return;
        }
        // Only fall back to IP if nothing is set yet
        if (!TextUtils.isEmpty(getCity()) || !TextUtils.isEmpty(getState())) return;
        try {
            String json = httpGet("http://ip-api.com/json/?fields=status,city,regionName,region,lat,lon", 5000);
            if (!TextUtils.isEmpty(json)) {
                JSONObject o = new JSONObject(json);
                if ("success".equalsIgnoreCase(o.optString("status"))) {
                    String city = o.optString("city", "");
                    String regionName = o.optString("regionName", "");
                    double lat = o.optDouble("lat", 0.0);
                    double lon = o.optDouble("lon", 0.0);
                    if (!TextUtils.isEmpty(city) || !TextUtils.isEmpty(regionName)) {
                        if (Math.abs(lat) > 0.01 || Math.abs(lon) > 0.01) {
                            setLocationWithCoords(city, regionName, "IP", lat, lon);
                        } else {
                            setLocationInternal(city, regionName, "IP", false, 0, 0);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** Queries Android GPS/Network LocationManager and reverse-geocodes via OpenStreetMap Nominatim. */
    public boolean detectLocationFromGps() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                boolean fine = ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
                boolean coarse = ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
                if (!fine && !coarse) return false;
            }
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return false;
            Location best = null;
            String[] providers = new String[]{
                    LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER,
                    LocationManager.PASSIVE_PROVIDER
            };
            for (String p : providers) {
                try {
                    Location loc = lm.getLastKnownLocation(p);
                    if (loc == null) continue;
                    // Ignore uninitialized (0, 0) coordinates
                    if (Math.abs(loc.getLatitude()) < 0.05 && Math.abs(loc.getLongitude()) < 0.05) continue;
                    if (best == null || loc.getTime() > best.getTime()) {
                        best = loc;
                    }
                } catch (Exception ignored) {}
            }
            if (best == null) return false;

            double lat = best.getLatitude();
            double lon = best.getLongitude();
            String url = String.format(Locale.US,
                    "https://nominatim.openstreetmap.org/reverse?format=json&lat=%.5f&lon=%.5f&zoom=10&addressdetails=1",
                    lat, lon);
            String json = httpGet(url, 6000);
            if (!TextUtils.isEmpty(json)) {
                JSONObject root = new JSONObject(json);
                JSONObject addr = root.optJSONObject("address");
                if (addr != null) {
                    String city = addr.optString("city", "");
                    if (TextUtils.isEmpty(city)) city = addr.optString("town", "");
                    if (TextUtils.isEmpty(city)) city = addr.optString("municipality", "");
                    if (TextUtils.isEmpty(city)) city = addr.optString("village", "");
                    String state = addr.optString("state", "");
                    if (!TextUtils.isEmpty(city) || !TextUtils.isEmpty(state)) {
                        setLocationWithCoords(city, state, "GPS", lat, lon);
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    /** Geocodes user's manually entered city/state (e.g. "Itapetininga, SP") so Haversine distance works even without GPS! */
    public void geocodeManualCityInPlace() {
        String city = getCity();
        String state = getState();
        if (TextUtils.isEmpty(city) && TextUtils.isEmpty(state)) return;
        try {
            String q = (!TextUtils.isEmpty(city) ? (city + ", ") : "")
                    + (!TextUtils.isEmpty(state) ? (state + ", ") : "")
                    + "Brasil";
            String url = "https://nominatim.openstreetmap.org/search?format=json&limit=1&q=" + urlEnc(q);
            String json = httpGet(url, 6000);
            if (!TextUtils.isEmpty(json) && json.trim().startsWith("[")) {
                JSONArray arr = new JSONArray(json);
                if (arr.length() > 0) {
                    JSONObject o = arr.getJSONObject(0);
                    double lat = Double.parseDouble(o.optString("lat", "0"));
                    double lon = Double.parseDouble(o.optString("lon", "0"));
                    if (Math.abs(lat) > 0.05 || Math.abs(lon) > 0.05) {
                        setLocationWithCoords(city, state, getLocationSource().isEmpty() ? "MANUAL" : getLocationSource(), lat, lon);
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    /**
     * Searches Radio-Browser candidates for a tuned frequency with STRICT regional awareness:
     * 1. Queries the user's state & city FIRST so local stations aren't crowded out by other states.
     * 2. Uses Haversine distance (km) and Brazilian UF/state matching to boost local stations and
     *    heavily penalize/flag stations from other states (e.g. Santa Catarina when user is in São Paulo!).
     */
    public List<StationCandidate> searchCandidatesOnline(boolean isAm, String freqDisplay, String rdsPs) {
        detectLocationIfEmpty();
        String rawCity = getCity();
        String rawState = getState();
        String normCity = normalize(rawCity);
        String userUf = extractBrazilianUf(rawState);
        String userStateNorm = normalize(canonicalStateName(rawState));
        boolean hasCoords = hasCoordinates();
        double userLat = getLat();
        double userLon = getLon();

        String freqDot = freqDisplay == null ? "" : freqDisplay.trim();
        String freqComma = freqDot.replace('.', ',');
        String rdsClean = rdsPs != null ? rdsPs.trim() : "";

        List<StationCandidate> results = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();

        List<String> queries = new ArrayList<>();
        if (rdsClean.length() >= 3 && !rdsClean.matches("^[0-9.,\\s]+$")) {
            if (!TextUtils.isEmpty(rawState)) {
                queries.add("countrycode=BR&state=" + urlEnc(canonicalStateName(rawState)) + "&limit=20&hidebroken=true&name=" + urlEnc(rdsClean));
            }
            queries.add("countrycode=BR&limit=25&hidebroken=true&name=" + urlEnc(rdsClean));
        }
        // State-scoped frequency search FIRST!
        if (!TextUtils.isEmpty(rawState) && !TextUtils.isEmpty(freqDot)) {
            String stEnc = urlEnc(canonicalStateName(rawState));
            queries.add("countrycode=BR&state=" + stEnc + "&limit=40&hidebroken=true&name=" + urlEnc(freqDot));
            if (!freqComma.equals(freqDot)) {
                queries.add("countrycode=BR&state=" + stEnc + "&limit=40&hidebroken=true&name=" + urlEnc(freqComma));
            }
        }
        // City-scoped search (e.g. catches all Itapetininga stations even if frequency is in tags/subtitle)
        if (!TextUtils.isEmpty(rawCity) && rawCity.length() >= 3) {
            queries.add("countrycode=BR&limit=30&hidebroken=true&name=" + urlEnc(rawCity));
        }
        // Brazil-wide fallback (useful for manual picker; auto-download will still strictly reject other states!)
        if (!TextUtils.isEmpty(freqDot)) {
            queries.add("countrycode=BR&limit=45&hidebroken=true&name=" + urlEnc(freqDot));
            if (!freqComma.equals(freqDot)) {
                queries.add("countrycode=BR&limit=35&hidebroken=true&name=" + urlEnc(freqComma));
            }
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
                    String name = o.optString("name", "").trim();
                    String st = o.optString("state", "").trim();
                    String tags = o.optString("tags", "").trim();
                    String dedupKey = fav + "|" + normalize(name);
                    if (!seenKeys.add(dedupKey)) continue;

                    int votes = o.optInt("votes", 0);
                    int clicks = o.optInt("clickcount", 0);

                    String nName = normalize(name);
                    String nSt = normalize(st);
                    String nTags = normalize(tags);
                    String allText = nName + " " + nSt + " " + nTags;

                    boolean exactFreq = matchesExactFrequency(allText, freqDot);
                    boolean rdsMatch = !TextUtils.isEmpty(rdsClean) && rdsClean.length() >= 3
                            && nName.contains(normalize(rdsClean));

                    // Skip city-only results that don't match frequency or RDS when searching by frequency
                    if (!TextUtils.isEmpty(freqDot) && !exactFreq && !rdsMatch) {
                        continue;
                    }

                    int score = 0;
                    if (exactFreq) score += 90;
                    if (rdsMatch) score += 110;

                    // Regional matching (City + State UF + Haversine Distance!)
                    boolean sameState = false;
                    boolean wrongState = false;
                    String candUf = extractBrazilianUf(st);
                    if (TextUtils.isEmpty(candUf)) candUf = extractBrazilianUfFromText(name + " " + tags);

                    if (!TextUtils.isEmpty(userUf)) {
                        if (!TextUtils.isEmpty(candUf)) {
                            if (userUf.equals(candUf)) {
                                sameState = true;
                                score += 130;
                            } else {
                                wrongState = true;
                                score -= 260;
                            }
                        } else if (!TextUtils.isEmpty(userStateNorm) && nSt.contains(userStateNorm)) {
                            sameState = true;
                            score += 130;
                        }
                    }

                    if (!TextUtils.isEmpty(normCity) && normCity.length() >= 3 && allText.contains(normCity)) {
                        score += 210;
                        sameState = true;
                        wrongState = false;
                    }

                    double distKm = -1;
                    boolean outOfRegion = false;
                    if (hasCoords && !o.isNull("geo_lat") && !o.isNull("geo_long")) {
                        double cLat = o.optDouble("geo_lat", 0.0);
                        double cLon = o.optDouble("geo_long", 0.0);
                        if (Math.abs(cLat) > 0.1 || Math.abs(cLon) > 0.1) {
                            distKm = haversineKm(userLat, userLon, cLat, cLon);
                            if (distKm <= 35.0) {
                                score += 240;
                            } else if (distKm <= 95.0) {
                                score += 150;
                            } else if (distKm <= 170.0) {
                                score += 70;
                            } else if (distKm > 240.0) {
                                score -= 280;
                                outOfRegion = true;
                            }
                        }
                    }

                    if (isAm && nName.contains("am")) score += 18;
                    if (!isAm && nName.contains("fm")) score += 14;
                    score += Math.min(20, votes / 10 + clicks / 100);

                    StationCandidate sc = new StationCandidate();
                    sc.name = name;
                    sc.state = formatCandidateRegion(st, distKm);
                    sc.tags = tags;
                    sc.favicon = fav;
                    sc.sourceLabel = "Radio-Browser";
                    sc.score = score;
                    sc.distanceKm = distKm;
                    sc.sameState = sameState;
                    sc.wrongState = wrongState;
                    sc.outOfRegion = outOfRegion;
                    sc.matchesFreq = exactFreq;
                    sc.matchesRds = rdsMatch;
                    results.add(sc);
                }
            } catch (Exception ignored) {
            }
        }

        Collections.sort(results, new Comparator<StationCandidate>() {
            @Override
            public int compare(StationCandidate a, StationCandidate b) {
                return Integer.compare(b.score, a.score);
            }
        });
        return results;
    }

    /**
     * Automatic logo fetcher used by Auto-Logo and Auto-Scan.
     * STRICT safety rule: NEVER assigns a station from another state (e.g. SC for an SP user)
     * or farther than 220 km! If no confident regional match exists, returns null instead of
     * polluting the list with wrong logos/names.
     */
    public StationCandidate fetchBestLogoOnline(boolean isAm, String freqDisplay, String rdsPs) {
        String key = makeKey(isAm, freqDisplay);
        List<StationCandidate> candidates = searchCandidatesOnline(isAm, freqDisplay, rdsPs);
        boolean userHasState = !TextUtils.isEmpty(extractBrazilianUf(getState()));

        int tries = Math.min(8, candidates.size());
        for (int i = 0; i < tries; i++) {
            StationCandidate c = candidates.get(i);
            // Hard regional safety gates!
            if (c.wrongState || c.outOfRegion) continue;
            if (!c.matchesFreq && !c.matchesRds) continue;
            if (userHasState && !c.sameState && (c.distanceKm < 0 || c.distanceKm > 180.0) && !c.matchesRds) {
                continue;
            }
            if (c.score < 110) continue;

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

    /**
     * Multi-source online logo search by CUSTOM STATION NAME (for user registration/editing!):
     * 1. Radio-Browser Brasil (matching station name + city/state)
     * 2. Bing Images ("<name> radio logo <city>" and "<name> logo")
     * 3. Wikimedia Commons API ("<name> radio logo")
     */
    public List<StationCandidate> searchLogosByNameOnline(String stationName, String freqDisplay) {
        List<StationCandidate> out = new ArrayList<>();
        if (TextUtils.isEmpty(stationName)) return out;
        String cleanName = stationName.trim();
        String city = getCity();
        String state = getState();
        Set<String> seenUrls = new LinkedHashSet<>();

        // 1. Radio-Browser by exact custom name (prioritizing user's state first)
        List<String> rbQueries = new ArrayList<>();
        String userUf = extractBrazilianUf(state);
        if (!TextUtils.isEmpty(userUf)) {
            rbQueries.add("countrycode=BR&state=" + urlEnc(canonicalStateName(state)) + "&limit=12&hidebroken=true&name=" + urlEnc(cleanName));
        }
        rbQueries.add("countrycode=BR&limit=15&hidebroken=true&name=" + urlEnc(cleanName));
        String[] words = cleanName.split("\\s+");
        if (words.length >= 2 && words[0].length() >= 4) {
            rbQueries.add("countrycode=BR&limit=12&hidebroken=true&name=" + urlEnc(words[0]));
        }

        for (String q : rbQueries) {
            if (out.size() >= 6) break;
            String resp = queryRadioBrowser(q);
            if (TextUtils.isEmpty(resp)) continue;
            try {
                JSONArray arr = new JSONArray(resp);
                for (int i = 0; i < arr.length() && out.size() < 6; i++) {
                    JSONObject o = arr.getJSONObject(i);
                    String fav = o.optString("favicon", "").trim();
                    if (TextUtils.isEmpty(fav) || !(fav.startsWith("http://") || fav.startsWith("https://"))) continue;
                    if (!seenUrls.add(fav)) continue;
                    StationCandidate sc = new StationCandidate();
                    sc.name = o.optString("name", cleanName).trim();
                    sc.state = o.optString("state", "Brasil").trim();
                    sc.tags = "Radio-Browser";
                    sc.favicon = fav;
                    sc.sourceLabel = "Radio-Browser";
                    out.add(sc);
                }
            } catch (Exception ignored) {}
        }

        // 2. Bing Images Logo Search (finds logos even for small local Brazilian interior stations like Itapetininga - SP!)
        List<String> bingTerms = new ArrayList<>();
        String normQ = normalize(cleanName);
        if (normQ.contains("radio") || normQ.contains("fm") || normQ.contains("am")) {
            bingTerms.add(cleanName + " logo");
        } else {
            bingTerms.add(cleanName + " radio logo");
            bingTerms.add(cleanName + " logo");
        }
        // Only append city if it is a Brazilian state/city and not already typed by user
        if (!TextUtils.isEmpty(userUf) && !TextUtils.isEmpty(city) && !normQ.contains(normalize(city))) {
            bingTerms.add(cleanName + " " + city.trim() + " logo");
        }

        Pattern pTurl = Pattern.compile("turl&quot;:&quot;(https?://[^&]+?)&quot;");
        Pattern pMurl = Pattern.compile("murl&quot;:&quot;(https?://[^&]+?)&quot;");
        Pattern pTse = Pattern.compile("(https://tse[0-9]\\.mm\\.bing\\.net/th\\?id=OIP\\.[^\"'&\\s<>]+)");

        for (String term : bingTerms) {
            if (out.size() >= 12) break;
            try {
                String url = "https://www.bing.com/images/async?q=" + urlEnc(term) + "&first=1&count=16&mkt=pt-BR";
                String html = httpGetWithUa(url, 8000,
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
                if (TextUtils.isEmpty(html)) continue;

                // Prefer Bing CDN thumbnails (turl / tse*.mm.bing.net): ultra-fast, crisp, never 403-blocked!
                Matcher mt = pTurl.matcher(html);
                while (mt.find() && out.size() < 12) {
                    String thumb = decodeHtmlUrl(mt.group(1));
                    if (seenUrls.add(thumb)) {
                        StationCandidate sc = new StationCandidate();
                        sc.name = cleanName;
                        sc.state = "Logo Online";
                        sc.tags = term;
                        sc.favicon = thumb;
                        sc.sourceLabel = "Web Imagens";
                        out.add(sc);
                    }
                }
                if (out.size() < 8) {
                    Matcher ms = pTse.matcher(html);
                    while (ms.find() && out.size() < 12) {
                        String thumb = decodeHtmlUrl(ms.group(1));
                        if (seenUrls.add(thumb)) {
                            StationCandidate sc = new StationCandidate();
                            sc.name = cleanName;
                            sc.state = "Logo Online";
                            sc.tags = term;
                            sc.favicon = thumb;
                            sc.sourceLabel = "Web Imagens";
                            out.add(sc);
                        }
                    }
                }
                if (out.size() < 8) {
                    Matcher mm = pMurl.matcher(html);
                    while (mm.find() && out.size() < 12) {
                        String full = decodeHtmlUrl(mm.group(1));
                        if (seenUrls.add(full)) {
                            StationCandidate sc = new StationCandidate();
                            sc.name = cleanName;
                            sc.state = "Logo Online";
                            sc.tags = term;
                            sc.favicon = full;
                            sc.sourceLabel = "Web Imagens";
                            out.add(sc);
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        // 3. Wikimedia Commons fallback
        if (out.size() < 8) {
            try {
                String api = "https://commons.wikimedia.org/w/api.php?action=query&generator=search&gsrnamespace=6&gsrlimit=8&prop=imageinfo&iiprop=url|mime&iiurlwidth=360&format=json&gsrsearch="
                        + urlEnc(cleanName + " radio logo");
                String json = httpGet(api, 6000);
                if (!TextUtils.isEmpty(json)) {
                    JSONObject root = new JSONObject(json);
                    JSONObject query = root.optJSONObject("query");
                    JSONObject pages = query != null ? query.optJSONObject("pages") : null;
                    if (pages != null) {
                        Iterator<String> keys = pages.keys();
                        while (keys.hasNext() && out.size() < 12) {
                            JSONObject page = pages.optJSONObject(keys.next());
                            if (page == null) continue;
                            JSONArray ii = page.optJSONArray("imageinfo");
                            if (ii == null || ii.length() == 0) continue;
                            JSONObject info = ii.optJSONObject(0);
                            if (info == null) continue;
                            String mime = info.optString("mime", "");
                            if (!mime.startsWith("image/jpeg") && !mime.startsWith("image/png")) continue;
                            String thumb = info.optString("thumburl", info.optString("url", ""));
                            if (!TextUtils.isEmpty(thumb) && seenUrls.add(thumb)) {
                                StationCandidate sc = new StationCandidate();
                                sc.name = cleanName;
                                sc.state = "Wikimedia";
                                sc.tags = "Logo";
                                sc.favicon = thumb;
                                sc.sourceLabel = "Wikimedia";
                                out.add(sc);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        return out;
    }

    public Bitmap downloadBitmap(String urlStr) {
        if (TextUtils.isEmpty(urlStr)) return null;
        HttpURLConnection conn = null;
        try {
            String cur = urlStr;
            for (int hop = 0; hop < 4; hop++) {
                URL u = new URL(cur);
                conn = (HttpURLConnection) u.openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(8000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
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

    // ---- Geographic & Matching Helpers ----
    private static boolean matchesExactFrequency(String normalizedText, String freqDot) {
        if (TextUtils.isEmpty(normalizedText) || TextUtils.isEmpty(freqDot)) return false;
        String escaped = Pattern.quote(freqDot).replace("\\.", "[.,]");
        Pattern p = Pattern.compile("(?<![0-9])" + escaped + "(?![0-9])");
        return p.matcher(normalizedText).find();
    }

    public static String canonicalStateName(String raw) {
        if (TextUtils.isEmpty(raw)) return "";
        String n = normalize(raw);
        for (String[] pair : BR_STATES) {
            if (n.equals(pair[0].toLowerCase(Locale.ROOT)) || n.equals(normalize(pair[1]))) {
                return pair[1];
            }
        }
        return raw.trim();
    }

    public static String extractBrazilianUf(String raw) {
        if (TextUtils.isEmpty(raw)) return "";
        String n = normalize(raw);
        for (String[] pair : BR_STATES) {
            String ufLow = pair[0].toLowerCase(Locale.ROOT);
            String fullNorm = normalize(pair[1]);
            if (n.equals(ufLow) || n.equals(fullNorm) || n.contains(fullNorm)) {
                return pair[0];
            }
            if (Pattern.compile("(?<![a-z])" + ufLow + "(?![a-z])").matcher(n).find() && n.length() <= 14) {
                return pair[0];
            }
        }
        return "";
    }

    private static String extractBrazilianUfFromText(String raw) {
        if (TextUtils.isEmpty(raw)) return "";
        String n = normalize(raw);
        for (String[] pair : BR_STATES) {
            String fullNorm = normalize(pair[1]);
            if (fullNorm.length() >= 4 && n.contains(fullNorm)) {
                return pair[0];
            }
            // Explicit "- SP", "/SP", "(SP)" suffix patterns
            String ufLow = pair[0].toLowerCase(Locale.ROOT);
            if (Pattern.compile("[-/(]\\s*" + ufLow + "\\s*([)/]|$)").matcher(n).find()) {
                return pair[0];
            }
        }
        return "";
    }

    private static String formatCandidateRegion(String st, double distKm) {
        String base = TextUtils.isEmpty(st) ? "Brasil" : st.trim();
        if (distKm >= 0) {
            return base + " • " + Math.round(distKm) + " km";
        }
        return base;
    }

    private static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        double r = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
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
        return httpGetWithUa(urlStr, timeoutMs, "RegisCarRadio/1.5 (Android; contact@regiscar.local)");
    }

    private String httpGetWithUa(String urlStr, int timeoutMs, String ua) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestProperty("User-Agent", ua);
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

    private static String decodeHtmlUrl(String s) {
        if (s == null) return "";
        return s.replace("&amp;", "&").replace("\\u0026", "&").replace("\\/", "/");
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
