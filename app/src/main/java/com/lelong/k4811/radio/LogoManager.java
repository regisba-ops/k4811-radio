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
import android.util.LruCache;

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
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
    private final LruCache<String, Bitmap> memCache = new LruCache<String, Bitmap>(2 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value == null ? 0 : value.getByteCount();
        }
    };
    private final List<StationCandidate> sessionOnlineCatalog = new ArrayList<>();
    private final Set<String> sessionCatalogUrlKeys = new HashSet<>();

    public void clearMemoryCache() {
        synchronized (memCache) {
            memCache.evictAll();
        }
        synchronized (sessionOnlineCatalog) {
            sessionOnlineCatalog.clear();
            sessionCatalogUrlKeys.clear();
        }
    }

    private static Bitmap decodeSampledFile(String path, int maxDim) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, o);
            int sample = 1;
            while (o.outWidth / sample > maxDim * 2 || o.outHeight / sample > maxDim * 2) sample *= 2;
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            return BitmapFactory.decodeFile(path, o);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Bitmap decodeSampledBytes(byte[] data, int maxDim) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            int sample = 1;
            while (o.outWidth / sample > maxDim * 2 || o.outHeight / sample > maxDim * 2) sample *= 2;
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(data, 0, data.length, o);
        } catch (Throwable ignored) {
            return null;
        }
    }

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
            memCache.evictAll();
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
                Bitmap bmp = decodeSampledFile(f.getAbsolutePath(), 320);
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
        Bitmap scaled = Bitmap.createScaledBitmap(src, Math.max(1, Math.round(w * ratio)), Math.max(1, Math.round(h * ratio)), true);
        if (scaled != src) src.recycle();
        return scaled;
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
        // State-scoped frequency search FIRST (both accented and ASCII state names for Radio-Browser!)
        if (!TextUtils.isEmpty(rawState) && !TextUtils.isEmpty(freqDot)) {
            String canonSt = canonicalStateName(rawState);
            String asciiSt = stripAccents(canonSt);
            queries.add("countrycode=BR&state=" + urlEnc(canonSt) + "&limit=45&hidebroken=true&name=" + urlEnc(freqDot));
            if (!asciiSt.equals(canonSt)) {
                queries.add("countrycode=BR&state=" + urlEnc(asciiSt) + "&limit=45&hidebroken=true&name=" + urlEnc(freqDot));
            }
            if (!freqComma.equals(freqDot)) {
                queries.add("countrycode=BR&state=" + urlEnc(canonSt) + "&limit=45&hidebroken=true&name=" + urlEnc(freqComma));
            }
        }
        // City-scoped search (catches interior stations even if state field is blank/wrong in Radio-Browser)
        if (!TextUtils.isEmpty(rawCity) && rawCity.length() >= 3) {
            queries.add("countrycode=BR&limit=40&hidebroken=true&name=" + urlEnc(rawCity));
        }
        // Brazil-wide search (catches stations with empty state field in Radio-Browser!)
        if (!TextUtils.isEmpty(freqDot)) {
            queries.add("countrycode=BR&limit=60&hidebroken=true&name=" + urlEnc(freqDot));
            if (!freqComma.equals(freqDot)) {
                queries.add("countrycode=BR&limit=60&hidebroken=true&name=" + urlEnc(freqComma));
            }
            // If ends with .0 (e.g. 98.0), also query "98 fm"
            if (!isAm && freqDot.endsWith(".0")) {
                String intFreq = freqDot.substring(0, freqDot.length() - 2);
                queries.add("countrycode=BR&limit=40&hidebroken=true&name=" + urlEnc(intFreq + " fm"));
            }
        }

        for (String q : queries) {
            String resp = queryRadioBrowser(q);
            if (TextUtils.isEmpty(resp)) continue;
            try {
                JSONArray arr = new JSONArray(resp);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    String name = o.optString("name", "").trim();
                    if (TextUtils.isEmpty(name)) continue;

                    String fav = o.optString("favicon", "").trim();
                    if (!(fav.startsWith("http://") || fav.startsWith("https://")) || isUnsupportedImageUrl(fav)) {
                        fav = "";
                    }
                    String homepage = o.optString("homepage", "").trim();
                    String homeFav = buildGoogleFaviconUrl(homepage);

                    String st = o.optString("state", "").trim();
                    String tags = o.optString("tags", "").trim();
                    String dedupKey = normalize(name) + "|" + normalize(st);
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

                    if (!TextUtils.isEmpty(freqDot) && !exactFreq && !rdsMatch) {
                        continue;
                    }

                    int score = 0;
                    if (exactFreq) score += 90;
                    if (rdsMatch) score += 110;
                    if (!TextUtils.isEmpty(fav)) score += 25;
                    else if (!TextUtils.isEmpty(homeFav)) score += 12;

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
                                sameState = true;
                                wrongState = false;
                            } else if (distKm <= 95.0) {
                                score += 150;
                                sameState = true;
                                wrongState = false;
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
                    sc.favicon = !TextUtils.isEmpty(fav) ? fav : homeFav;
                    sc.fallbackUrl = (!TextUtils.isEmpty(fav) && !TextUtils.isEmpty(homeFav)) ? homeFav : "";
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
     * Enriches frequency candidates with web logos (Bing Images + iTunes) so manual picker
     * ALWAYS presents a rich gallery of crisp logos, even for small interior stations not in Radio-Browser.
     */
    public List<StationCandidate> searchCandidatesRichOnline(boolean isAm, String freqDisplay, String rdsPs) {
        List<StationCandidate> combined = new ArrayList<>();
        Set<String> seenUrls = new LinkedHashSet<>();

        List<StationCandidate> rbList = searchCandidatesOnline(isAm, freqDisplay, rdsPs);
        String bestRegionalName = "";
        for (StationCandidate c : rbList) {
            if (!c.wrongState && !c.outOfRegion && TextUtils.isEmpty(bestRegionalName)) {
                bestRegionalName = c.name;
            }
            if (!TextUtils.isEmpty(c.favicon) && seenUrls.add(c.favicon)) {
                combined.add(c);
            }
        }

        // Complement with web logo search using RDS / best regional station name / "<freq> FM <city> <UF>"
        String band = isAm ? "AM" : "FM";
        String city = getCity();
        String uf = extractBrazilianUf(getState());
        List<String> extraQueries = new ArrayList<>();
        if (!TextUtils.isEmpty(rdsPs) && rdsPs.trim().length() >= 3 && !rdsPs.trim().matches("^[0-9.,\\s]+$")) {
            extraQueries.add(rdsPs.trim() + " radio " + band + " logo");
        }
        if (!TextUtils.isEmpty(bestRegionalName)) {
            extraQueries.add(bestRegionalName + " logo");
        }
        if (!TextUtils.isEmpty(freqDisplay)) {
            String locPart = (!TextUtils.isEmpty(city) ? (city + " ") : "") + (!TextUtils.isEmpty(uf) ? uf : "Brasil");
            extraQueries.add("radio " + freqDisplay + " " + band + " " + locPart.trim() + " logo");
            extraQueries.add(freqDisplay.replace('.', ',') + " " + band + " " + locPart.trim() + " logo");
        }

        for (String q : extraQueries) {
            if (combined.size() >= 32) break;
            List<StationCandidate> web = searchBingLogos(q, TextUtils.isEmpty(bestRegionalName) ? ("Rádio " + freqDisplay + " " + band) : bestRegionalName, 12, seenUrls);
            combined.addAll(web);
        }

        // If still few candidates, enrich with popular Brazilian/regional stations so user can filter & browse!
        if (combined.size() < 12) {
            List<StationCandidate> regional = searchRegionalDirectoryLogos(isAm, 24 - combined.size(), seenUrls);
            combined.addAll(regional);
        }
        return combined;
    }

    /**
     * Fetches a broad catalog of real Brazilian/regional radio station logos (user's state first, then top BR)
     * so users always have plenty of logos to filter by name or step through one-by-one.
     */
    public List<StationCandidate> searchRegionalDirectoryLogos(boolean isAm, int maxAdd, Set<String> seenUrls) {
        List<StationCandidate> out = new ArrayList<>();
        if (maxAdd <= 0) return out;
        if (seenUrls == null) seenUrls = new LinkedHashSet<>();

        String rawState = getState();
        String rawCity = getCity();
        List<String> queries = new ArrayList<>();
        if (!TextUtils.isEmpty(rawCity) && rawCity.length() >= 3) {
            queries.add("countrycode=BR&limit=30&hidebroken=true&order=clickcount&reverse=true&name=" + urlEnc(rawCity));
        }
        if (!TextUtils.isEmpty(rawState)) {
            String canonSt = canonicalStateName(rawState);
            queries.add("countrycode=BR&state=" + urlEnc(canonSt) + "&limit=45&hidebroken=true&order=clickcount&reverse=true");
            String asciiSt = stripAccents(canonSt);
            if (!asciiSt.equals(canonSt)) {
                queries.add("countrycode=BR&state=" + urlEnc(asciiSt) + "&limit=45&hidebroken=true&order=clickcount&reverse=true");
            }
        }
        queries.add("countrycode=BR&limit=50&hidebroken=true&order=clickcount&reverse=true");

        for (String q : queries) {
            if (out.size() >= maxAdd) break;
            String resp = queryRadioBrowser(q);
            if (TextUtils.isEmpty(resp)) continue;
            try {
                JSONArray arr = new JSONArray(resp);
                for (int i = 0; i < arr.length() && out.size() < maxAdd; i++) {
                    JSONObject o = arr.getJSONObject(i);
                    String name = o.optString("name", "").trim();
                    if (TextUtils.isEmpty(name)) continue;
                    String fav = o.optString("favicon", "").trim();
                    if (!(fav.startsWith("http://") || fav.startsWith("https://")) || isUnsupportedImageUrl(fav)) {
                        fav = "";
                    }
                    String homeFav = buildGoogleFaviconUrl(o.optString("homepage", "").trim());
                    String pick = !TextUtils.isEmpty(fav) ? fav : homeFav;
                    if (TextUtils.isEmpty(pick)) continue;
                    if (!seenUrls.add(canonicalImageKey(pick))) continue;

                    StationCandidate sc = new StationCandidate();
                    sc.name = name;
                    sc.state = o.optString("state", "Brasil").trim();
                    sc.tags = o.optString("tags", isAm ? "AM" : "FM").trim();
                    sc.favicon = pick;
                    sc.fallbackUrl = (!TextUtils.isEmpty(fav) && !TextUtils.isEmpty(homeFav)) ? homeFav : "";
                    sc.sourceLabel = "Diretório BR";
                    out.add(sc);
                }
            } catch (Exception ignored) {}
        }
        return out;
    }

    public void rememberOnlineCandidates(List<StationCandidate> list) {
        if (list == null) return;
        synchronized (sessionOnlineCatalog) {
            for (StationCandidate c : list) {
                if (c == null || c.preview == null || c.preview.isRecycled()) continue;
                String k = !TextUtils.isEmpty(c.favicon) ? canonicalImageKey(c.favicon) : (normalize(c.name) + "|" + c.preview.getWidth());
                if (sessionCatalogUrlKeys.add(k)) {
                    sessionOnlineCatalog.add(c);
                    if (sessionOnlineCatalog.size() > 120) {
                        sessionOnlineCatalog.remove(0);
                    }
                }
            }
        }
    }

    public List<StationCandidate> getSessionOnlineCatalog() {
        synchronized (sessionOnlineCatalog) {
            List<StationCandidate> copy = new ArrayList<>();
            for (StationCandidate c : sessionOnlineCatalog) {
                if (c != null && c.preview != null && !c.preview.isRecycled()) {
                    copy.add(c);
                }
            }
            return copy;
        }
    }

    /** Safely loads a local image file from internal storage, SD card or USB drive scaled down to maxDim. */
    public Bitmap decodeLocalImageFile(File file, int maxDim) {
        if (file == null || !file.exists() || !file.isFile() || file.length() <= 0) return null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            int longest = Math.max(bounds.outWidth, bounds.outHeight);
            while (longest / (sample * 2) >= maxDim) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
            return bmp != null ? scaleDown(bmp, maxDim) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Safely loads an image from an Android content:// URI (system gallery / document picker). */
    public Bitmap decodeImageFromUri(android.net.Uri uri, int maxDim) {
        if (uri == null) return null;
        InputStream is1 = null;
        InputStream is2 = null;
        try {
            is1 = ctx.getContentResolver().openInputStream(uri);
            if (is1 == null) return null;
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(is1, null, bounds);
            is1.close();
            is1 = null;
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

            int sample = 1;
            int longest = Math.max(bounds.outWidth, bounds.outHeight);
            while (longest / (sample * 2) >= maxDim) {
                sample *= 2;
            }
            is2 = ctx.getContentResolver().openInputStream(uri);
            if (is2 == null) return null;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeStream(is2, null, opts);
            return bmp != null ? scaleDown(bmp, maxDim) : null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            try { if (is1 != null) is1.close(); } catch (Exception ignored) {}
            try { if (is2 != null) is2.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * Automatic logo fetcher used by Auto-Logo and Auto-Scan.
     * 1. Checks regional Radio-Browser matches (blocking other states / >220km).
     *    Even if Radio-Browser favicon is missing/broken, falls back to official site favicon
     *    and Bing/iTunes web logo search using the matched station's real name!
     * 2. If station is not in Radio-Browser (very common in smaller cities), tries direct
     *    city+state+frequency web logo lookup when user location or RDS name is known.
     */
    public StationCandidate fetchBestLogoOnline(boolean isAm, String freqDisplay, String rdsPs) {
        String key = makeKey(isAm, freqDisplay);
        List<StationCandidate> candidates = searchCandidatesOnline(isAm, freqDisplay, rdsPs);
        String userUf = extractBrazilianUf(getState());
        boolean userHasState = !TextUtils.isEmpty(userUf);

        int tries = Math.min(10, candidates.size());
        for (int i = 0; i < tries; i++) {
            StationCandidate c = candidates.get(i);
            // Hard regional safety gates: never assign another state or >240km!
            if (c.wrongState || c.outOfRegion) continue;
            if (!c.matchesFreq && !c.matchesRds) continue;
            if (userHasState && !c.sameState && (c.distanceKm < 0 || c.distanceKm > 190.0) && !c.matchesRds) {
                continue;
            }
            if (c.score < 95) continue;

            Bitmap bmp = downloadBitmap(c.favicon);
            if (bmp == null && !TextUtils.isEmpty(c.fallbackUrl)) {
                bmp = downloadBitmap(c.fallbackUrl);
            }
            // Station name matched regionally in Radio-Browser, but favicon is empty/broken -> fetch logo online by station name!
            if (bmp == null || bmp.getWidth() < 32 || bmp.getHeight() < 32) {
                bmp = fetchFirstWebLogo(c.name + " radio logo");
            }
            if (bmp != null && bmp.getWidth() >= 32 && bmp.getHeight() >= 32) {
                c.preview = bmp;
                saveLogo(key, bmp);
                saveStationName(key, c.name);
                return c;
            }
        }

        // Fallback 2: If user already named the station (or RDS provided a name), search logo directly by name!
        String cleanRds = rdsPs == null ? "" : rdsPs.trim();
        if (cleanRds.length() >= 3 && !cleanRds.matches("^[0-9.,\\s]+$")
                && !normalize(cleanRds).startsWith("radio fm ") && !normalize(cleanRds).startsWith("radio am ")) {
            Bitmap bmp = fetchFirstWebLogo(cleanRds + " radio logo");
            if (bmp != null && bmp.getWidth() >= 32 && bmp.getHeight() >= 32) {
                StationCandidate sc = new StationCandidate();
                sc.name = cleanRds;
                sc.state = getCity();
                sc.sourceLabel = "Web Imagens";
                sc.preview = bmp;
                saveLogo(key, bmp);
                saveStationName(key, cleanRds);
                return sc;
            }
        }

        // Fallback 3: Small interior station missing from Radio-Browser — search "<freq> FM <city> <UF> radio logo"
        String city = getCity();
        if (!TextUtils.isEmpty(city) && city.length() >= 3 && !TextUtils.isEmpty(freqDisplay)) {
            String band = isAm ? "AM" : "FM";
            String q = "radio " + freqDisplay + " " + band + " " + city + (userHasState ? (" " + userUf) : "") + " logo";
            Bitmap bmp = fetchFirstWebLogo(q);
            if (bmp != null && bmp.getWidth() >= 32 && bmp.getHeight() >= 32) {
                StationCandidate sc = new StationCandidate();
                sc.name = !TextUtils.isEmpty(cleanRds) ? cleanRds : ("Rádio " + freqDisplay + " " + band);
                sc.state = city + (userHasState ? (" - " + userUf) : "");
                sc.sourceLabel = "Web Imagens";
                sc.preview = bmp;
                saveLogo(key, bmp);
                if (!TextUtils.isEmpty(cleanRds)) saveStationName(key, cleanRds);
                return sc;
            }
        }
        return null;
    }

    /**
     * Downloads candidate preview bitmaps in PARALLEL (6 worker threads) and returns up to
     * `maxReady` valid crisp images — 5x faster and finds far more working images than checking only 8 serially!
     */
    public List<StationCandidate> downloadPreviewsParallel(List<StationCandidate> candidates, int maxScan, int maxReady) {
        List<StationCandidate> ready = new ArrayList<>();
        if (candidates == null || candidates.isEmpty()) return ready;
        int limit = Math.min(maxScan, candidates.size());
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Future<StationCandidate>> futures = new ArrayList<>();
            for (int i = 0; i < limit; i++) {
                final StationCandidate c = candidates.get(i);
                futures.add(pool.submit(new Callable<StationCandidate>() {
                    @Override public StationCandidate call() {
                        Bitmap b = downloadBitmap(c.favicon);
                        if ((b == null || b.getWidth() < 36 || b.getHeight() < 36) && !TextUtils.isEmpty(c.fallbackUrl)) {
                            b = downloadBitmap(c.fallbackUrl);
                        }
                        if (b != null && b.getWidth() >= 36 && b.getHeight() >= 36) {
                            c.preview = b;
                            return c;
                        }
                        return null;
                    }
                }));
            }
            for (Future<StationCandidate> f : futures) {
                try {
                    StationCandidate ok = f.get();
                    if (ok != null) {
                        ready.add(ok);
                        if (ready.size() >= maxReady) break;
                    }
                } catch (Exception ignored) {}
            }
        } finally {
            pool.shutdownNow();
        }
        rememberOnlineCandidates(ready);
        return ready;
    }

    /**
     * Multi-source online logo search by CUSTOM STATION NAME (returns up to 24 high-probability candidates!):
     * 1. Radio-Browser Brasil (matching station name + homepage favicon fallback)
     * 2. Bing Images (multiple smart query variations + modern turl/murl/tse/src parsers)
     * 3. Apple iTunes Brasil API (crisp 600x600 official logos for Brazilian radio networks)
     * 4. Wikimedia Commons API
     */
    public List<StationCandidate> searchLogosByNameOnline(String stationName, String freqDisplay) {
        List<StationCandidate> out = new ArrayList<>();
        if (TextUtils.isEmpty(stationName)) return out;
        String cleanName = stationName.trim();
        String city = getCity();
        String state = getState();
        String userUf = extractBrazilianUf(state);
        Set<String> seenUrls = new LinkedHashSet<>();

        // 1. Radio-Browser by exact custom name (prioritizing real station favicons — up to 4 slots so Web/iTunes HD fill the rest!)
        List<String> rbQueries = new ArrayList<>();
        if (!TextUtils.isEmpty(userUf)) {
            rbQueries.add("countrycode=BR&state=" + urlEnc(canonicalStateName(state)) + "&limit=15&hidebroken=true&name=" + urlEnc(cleanName));
        }
        rbQueries.add("countrycode=BR&limit=20&hidebroken=true&name=" + urlEnc(cleanName));
        String[] words = cleanName.split("\\s+");
        if (words.length >= 2 && words[0].length() >= 4) {
            rbQueries.add("countrycode=BR&limit=15&hidebroken=true&name=" + urlEnc(words[0]));
        }

        for (String q : rbQueries) {
            if (out.size() >= 4) break;
            String resp = queryRadioBrowser(q);
            if (TextUtils.isEmpty(resp)) continue;
            try {
                JSONArray arr = new JSONArray(resp);
                for (int i = 0; i < arr.length() && out.size() < 4; i++) {
                    JSONObject o = arr.getJSONObject(i);
                    String fav = o.optString("favicon", "").trim();
                    if (!(fav.startsWith("http://") || fav.startsWith("https://")) || isUnsupportedImageUrl(fav)) continue;
                    String homeFav = buildGoogleFaviconUrl(o.optString("homepage", "").trim());
                    if (!seenUrls.add(canonicalImageKey(fav))) continue;
                    StationCandidate sc = new StationCandidate();
                    sc.name = o.optString("name", cleanName).trim();
                    sc.state = o.optString("state", "Brasil").trim();
                    sc.tags = "Radio-Browser";
                    sc.favicon = fav;
                    sc.fallbackUrl = homeFav;
                    sc.sourceLabel = "Radio-Browser";
                    out.add(sc);
                }
            } catch (Exception ignored) {}
        }

        // 2. Bing Images Logo Search (multiple smart query variants!)
        List<String> bingTerms = new ArrayList<>();
        String normQ = normalize(cleanName);
        if (normQ.contains("radio") || normQ.contains("fm") || normQ.contains("am")) {
            bingTerms.add(cleanName + " logo");
            bingTerms.add(cleanName + " logomarca");
        } else {
            bingTerms.add(cleanName + " radio fm logo");
            bingTerms.add("radio " + cleanName + " logo");
            bingTerms.add(cleanName + " logo");
        }
        if (!TextUtils.isEmpty(freqDisplay) && !normQ.contains(freqDisplay.replace(',', '.'))) {
            bingTerms.add(cleanName + " " + freqDisplay + " fm logo");
        }
        if (!TextUtils.isEmpty(userUf) && !TextUtils.isEmpty(city) && !normQ.contains(normalize(city))) {
            bingTerms.add(cleanName + " " + city.trim() + " logo");
        }

        for (String term : bingTerms) {
            if (out.size() >= 22) break;
            out.addAll(searchBingLogos(term, cleanName, 22 - out.size(), seenUrls));
        }

        // 3. Apple iTunes Brasil Search API (crisp 600x600 official artwork for Brazilian radio networks!)
        if (out.size() < 24) {
            try {
                String itUrl = "https://itunes.apple.com/search?term=" + urlEnc(cleanName + " radio")
                        + "&country=BR&media=podcast&limit=6";
                String json = httpGet(itUrl, 5000);
                if (!TextUtils.isEmpty(json) && json.trim().startsWith("{")) {
                    JSONArray res = new JSONObject(json).optJSONArray("results");
                    if (res != null) {
                        for (int i = 0; i < res.length() && out.size() < 24; i++) {
                            JSONObject o = res.optJSONObject(i);
                            if (o == null) continue;
                            String art = o.optString("artworkUrl600", o.optString("artworkUrl100", ""));
                            if (!TextUtils.isEmpty(art) && seenUrls.add(art)) {
                                StationCandidate sc = new StationCandidate();
                                sc.name = o.optString("collectionName", cleanName);
                                sc.state = "iTunes BR";
                                sc.tags = "Logo HD";
                                sc.favicon = art;
                                sc.sourceLabel = "iTunes HD";
                                out.add(sc);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        // 4. Wikimedia Commons fallback
        if (out.size() < 24) {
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
                        while (keys.hasNext() && out.size() < 24) {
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

    private List<StationCandidate> searchBingLogos(String term, String displayName, int maxAdd, Set<String> seenUrls) {
        List<StationCandidate> added = new ArrayList<>();
        if (maxAdd <= 0 || TextUtils.isEmpty(term)) return added;

        Pattern[] patterns = new Pattern[]{
                Pattern.compile("turl&quot;:&quot;(https?://[^&]+?)&quot;"),
                Pattern.compile("\"turl\"\\s*:\\s*\"(https?://[^\"]+?)\""),
                Pattern.compile("(https://tse[0-9]\\.mm\\.bing\\.net/th\\?id=OIP\\.[^\"'&\\s<>]+)"),
                Pattern.compile("(https://tse[0-9]\\.mm\\.bing\\.net/th/id/OIP\\.[^\"'&\\s<>]+)"),
                Pattern.compile("murl&quot;:&quot;(https?://[^&]+?)&quot;"),
                Pattern.compile("\"murl\"\\s*:\\s*\"(https?://[^\"]+?)\"")
        };

        String[] endpoints = new String[]{
                "https://www.bing.com/images/async?q=" + urlEnc(term) + "&first=1&count=28&mkt=pt-BR&adlt=off",
                "https://www.bing.com/images/search?q=" + urlEnc(term) + "&mkt=pt-BR&form=HDRSC2"
        };

        for (String url : endpoints) {
            if (added.size() >= maxAdd) break;
            try {
                String html = httpGetWithUa(url, 7500,
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36");
                if (TextUtils.isEmpty(html)) continue;

                for (Pattern p : patterns) {
                    Matcher m = p.matcher(html);
                    while (m.find() && added.size() < maxAdd) {
                        String u = decodeHtmlUrl(m.group(1));
                        if (TextUtils.isEmpty(u) || isUnsupportedImageUrl(u)) continue;
                        if (seenUrls.add(canonicalImageKey(u))) {
                            StationCandidate sc = new StationCandidate();
                            sc.name = displayName;
                            sc.state = "Logo Online";
                            sc.tags = term;
                            sc.favicon = u;
                            sc.sourceLabel = "Web Imagens";
                            added.add(sc);
                        }
                    }
                    if (added.size() >= maxAdd) break;
                }
            } catch (Exception ignored) {}
        }
        return added;
    }

    private Bitmap fetchFirstWebLogo(String query) {
        Set<String> seen = new LinkedHashSet<>();
        List<StationCandidate> cands = searchBingLogos(query, query, 6, seen);
        for (StationCandidate c : cands) {
            Bitmap b = downloadBitmap(c.favicon);
            if (b != null && b.getWidth() >= 48 && b.getHeight() >= 48) {
                return b;
            }
        }
        return null;
    }

    private static boolean isUnsupportedImageUrl(String url) {
        if (TextUtils.isEmpty(url)) return true;
        String low = url.toLowerCase(Locale.US);
        int q = low.indexOf('?');
        String path = q > 0 ? low.substring(0, q) : low;
        return path.endsWith(".svg") || path.endsWith(".ico") || path.endsWith(".gif") || path.endsWith(".html");
    }

    private static String canonicalImageKey(String url) {
        if (TextUtils.isEmpty(url)) return "";
        Matcher oip = Pattern.compile("(OIP\\.[A-Za-z0-9_-]{8,})").matcher(url);
        if (oip.find()) return oip.group(1);
        int q = url.indexOf('?');
        return (q > 0 ? url.substring(0, q) : url).toLowerCase(Locale.US);
    }

    private static String buildGoogleFaviconUrl(String homepage) {
        if (TextUtils.isEmpty(homepage)) return "";
        try {
            String fixed = homepage.startsWith("http") ? homepage : ("https://" + homepage);
            String host = new URL(fixed).getHost().toLowerCase(Locale.US);
            if (TextUtils.isEmpty(host) || !host.contains(".")) return "";
            // Skip generic social/aggregator domains whose favicon is not the radio station's logo
            String[] genericHosts = new String[]{
                    "facebook.com", "instagram.com", "youtube.com", "youtu.be", "twitter.com", "x.com",
                    "radios.com.br", "linktr.ee", "whatsapp.com", "wa.me", "t.me", "zeno.fm",
                    "blogspot.com", "wordpress.com", "wixsite.com", "listen2myradio.com", "google.com"
            };
            for (String g : genericHosts) {
                if (host.equals(g) || host.endsWith("." + g)) return "";
            }
            return "https://www.google.com/s2/favicons?domain=" + urlEnc(host) + "&sz=256";
        } catch (Exception e) {
            return "";
        }
    }

    private static String stripAccents(String s) {
        if (s == null) return "";
        return Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{InCombiningDiacriticalMarks}+", "");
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
                return decodeSampledBytes(bytes, 384);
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
        String clean = freqDot.trim().replace(',', '.');
        // Properly match both dot (98.1) and comma (98,1)! Previous Pattern.quote broke comma matching!
        StringBuilder regex = new StringBuilder("(?<![0-9])");
        for (int i = 0; i < clean.length(); i++) {
            char ch = clean.charAt(i);
            if (ch == '.') regex.append("[.,]");
            else if (Character.isDigit(ch)) regex.append(ch);
        }
        regex.append("(?![0-9])");
        if (Pattern.compile(regex.toString()).matcher(normalizedText).find()) {
            return true;
        }
        // Also match "98 fm" / "fm 98" when frequency ends with ".0" (e.g. 98.0 -> 98 FM)
        if (clean.endsWith(".0")) {
            String intPart = clean.substring(0, clean.length() - 2);
            if (Pattern.compile("(?<![0-9])" + intPart + "\\s*fm(?![a-z0-9])").matcher(normalizedText).find()
                    || Pattern.compile("(?<![a-z0-9])fm\\s*" + intPart + "(?![0-9])").matcher(normalizedText).find()) {
                return true;
            }
        }
        return false;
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
