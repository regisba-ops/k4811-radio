package com.lelong.k4811.radio;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Environment;
import android.text.TextUtils;
import android.util.LruCache;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Fetches live Brazilian Web Radio streaming stations via radio-browser.info API
 * (Top Brasil, Sertanejo, Pop/Rock, Notícias, Flashback, Gospel, Esportes + free search),
 * caches station logos on disk, and persists user favorites in /sdcard/K4811/radio/web_favorites.json.
 */
public class WebRadioManager {
    private static final String[] RB_HOSTS = new String[]{
            "https://de1.api.radio-browser.info",
            "https://nl1.api.radio-browser.info"
    };

    public static class WebStation {
        public String id = "";
        public String name = "";
        public String streamUrl = "";
        public String favicon = "";
        public String state = "";
        public String tags = "";
        public int bitrate = 0;
        public String codec = "";

        public String getSubtitle() {
            StringBuilder sb = new StringBuilder();
            if (!TextUtils.isEmpty(state)) sb.append(state);
            if (bitrate > 0) {
                if (sb.length() > 0) sb.append(" • ");
                sb.append(bitrate).append(" kbps");
            }
            if (!TextUtils.isEmpty(codec)) {
                if (sb.length() > 0) sb.append(" ");
                sb.append(codec);
            }
            if (sb.length() == 0 && !TextUtils.isEmpty(tags)) {
                sb.append(tags);
            }
            return sb.length() > 0 ? sb.toString() : "Web Rádio Brasil";
        }
    }

    private final Context ctx;
    private final LruCache<String, Bitmap> logoCache = new LruCache<String, Bitmap>(2 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value == null ? 0 : value.getByteCount();
        }
    };

    public void clearMemoryCache() {
        synchronized (logoCache) {
            logoCache.evictAll();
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

    public WebRadioManager(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public List<WebStation> fetchCategoryStations(String categoryId, String query) {
        if ("fav".equals(categoryId)) {
            List<WebStation> favs = loadFavorites();
            if (!favs.isEmpty()) return favs;
            // If user hasn't favorited any yet, fall through to Top Brasil so screen is never empty
            categoryId = "top";
        }

        String path;
        try {
            if ("search".equals(categoryId) && !TextUtils.isEmpty(query)) {
                path = "/json/stations/search?countrycode=BR&hidebroken=true&order=clickcount&reverse=true&limit=36&name="
                        + URLEncoder.encode(query.trim(), "UTF-8");
            } else if ("sertanejo".equals(categoryId)) {
                path = "/json/stations/search?countrycode=BR&hidebroken=true&order=clickcount&reverse=true&limit=36&tag=sertanejo";
            } else if ("poprock".equals(categoryId)) {
                path = "/json/stations/search?countrycode=BR&hidebroken=true&order=clickcount&reverse=true&limit=36&tag=pop";
            } else if ("noticias".equals(categoryId)) {
                path = "/json/stations/search?countrycode=BR&hidebroken=true&order=clickcount&reverse=true&limit=36&tag=news";
            } else if ("flashback".equals(categoryId)) {
                path = "/json/stations/search?countrycode=BR&hidebroken=true&order=clickcount&reverse=true&limit=36&tag=flashback";
            } else if ("gospel".equals(categoryId)) {
                path = "/json/stations/search?countrycode=BR&hidebroken=true&order=clickcount&reverse=true&limit=36&tag=gospel";
            } else if ("esportes".equals(categoryId)) {
                path = "/json/stations/search?countrycode=BR&hidebroken=true&order=clickcount&reverse=true&limit=36&tag=sport";
            } else {
                path = "/json/stations/search?countrycode=BR&hidebroken=true&order=clickcount&reverse=true&limit=36";
            }
        } catch (Exception e) {
            return getOfflineFallbackStations();
        }

        List<WebStation> parsed = queryRadioBrowser(path);
        if (parsed.isEmpty() && "search".equals(categoryId) && !TextUtils.isEmpty(query)) {
            // Secondary search by tag/state if name didn't match
            try {
                String p2 = "/json/stations/search?countrycode=BR&hidebroken=true&order=clickcount&reverse=true&limit=30&tag="
                        + URLEncoder.encode(query.trim(), "UTF-8");
                parsed = queryRadioBrowser(p2);
            } catch (Exception ignored) {}
        }
        if (parsed.isEmpty() && !"search".equals(categoryId)) {
            return getOfflineFallbackStations();
        }
        return parsed;
    }

    private List<WebStation> queryRadioBrowser(String path) {
        List<WebStation> out = new ArrayList<WebStation>();
        for (String host : RB_HOSTS) {
            HttpURLConnection conn = null;
            try {
                URL u = new URL(host + path);
                conn = (HttpURLConnection) u.openConnection();
                conn.setConnectTimeout(3500);
                conn.setReadTimeout(4500);
                conn.setRequestProperty("User-Agent", "RegisCarRadio/1.3.0");
                if (conn.getResponseCode() != 200) continue;

                BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();

                JSONArray arr = new JSONArray(sb.toString());
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    String url = o.optString("url_resolved", "");
                    if (TextUtils.isEmpty(url)) url = o.optString("url", "");
                    if (TextUtils.isEmpty(url)) continue;
                    String lowUrl = url.toLowerCase(Locale.US);
                    if (lowUrl.endsWith(".m3u8") || lowUrl.endsWith(".pls")) {
                        // Prefer direct MP3/AAC streams first, skip broken playlist wrappers if codec unknown
                        String codec = o.optString("codec", "").toUpperCase(Locale.US);
                        if (!codec.contains("MP3") && !codec.contains("AAC") && !codec.contains("HLS")) continue;
                    }
                    WebStation st = new WebStation();
                    st.id = o.optString("stationuuid", Integer.toHexString(url.hashCode()));
                    st.name = o.optString("name", "Web Rádio").trim();
                    if (st.name.length() > 36) st.name = st.name.substring(0, 36).trim();
                    st.streamUrl = url;
                    st.favicon = o.optString("favicon", "");
                    st.state = o.optString("state", "");
                    st.tags = o.optString("tags", "");
                    st.bitrate = o.optInt("bitrate", 0);
                    st.codec = o.optString("codec", "");
                    out.add(st);
                }
                if (!out.isEmpty()) return out;
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return out;
    }

    public List<WebStation> getCuratedStationsForCategory(String catId) {
        if ("fav".equals(catId)) {
            List<WebStation> favs = loadFavorites();
            if (!favs.isEmpty()) return favs;
        }
        List<WebStation> all = getOfflineFallbackStations();
        if ("top".equals(catId) || "fav".equals(catId) || "search".equals(catId)) {
            return all;
        }
        List<WebStation> filtered = new ArrayList<WebStation>();
        for (WebStation s : all) {
            String t = (s.tags + " " + s.name).toLowerCase(Locale.US);
            if ("sertanejo".equals(catId) && (t.contains("sertanejo") || t.contains("modao") || t.contains("caipira"))) filtered.add(s);
            else if ("poprock".equals(catId) && (t.contains("pop") || t.contains("rock") || t.contains("hits"))) filtered.add(s);
            else if ("noticias".equals(catId) && (t.contains("notic") || t.contains("news") || t.contains("cbn") || t.contains("bandnews"))) filtered.add(s);
            else if ("flashback".equals(catId) && (t.contains("flashback") || t.contains("anos 80") || t.contains("adulto") || t.contains("antena") || t.contains("alpha"))) filtered.add(s);
            else if ("gospel".equals(catId) && (t.contains("gospel") || t.contains("crista"))) filtered.add(s);
            else if ("esportes".equals(catId) && (t.contains("esport") || t.contains("futebol") || t.contains("itatiaia") || t.contains("transamerica"))) filtered.add(s);
        }
        return filtered.isEmpty() ? all : filtered;
    }

    public List<WebStation> getOfflineFallbackStations() {
        List<WebStation> list = new ArrayList<WebStation>();
        addFallback(list, "antena1", "Antena 1 São Paulo", "https://antenaone.crossradio.com.br/stream/1;", "São Paulo", "Pop • Flashback • Adulto");
        addFallback(list, "alpha_fm", "Alpha FM 101.7", "https://playerservices.streamtheworld.com/api/livestream-redirect/RADIO_ALPHAFMAAC.aac", "São Paulo", "Adulto • Flashback");
        addFallback(list, "jovem_pan_sp", "Jovem Pan FM 100.9", "https://r6.ciclano.io:15005/stream", "São Paulo", "Pop • Hits");
        addFallback(list, "mix_fm", "Mix FM 106.3", "https://playerservices.streamtheworld.com/api/livestream-redirect/MIXFM_SAOPAULOAAC.aac", "São Paulo", "Pop • Rock • Jovem");
        addFallback(list, "89_rock", "89 FM A Rádio Rock", "https://playerservices.streamtheworld.com/api/livestream-redirect/RADIO_89FMAAC.aac", "São Paulo", "Rock • Pop");
        addFallback(list, "nativa_fm", "Nativa FM 95.3", "https://playerservices.streamtheworld.com/api/livestream-redirect/NATIVAFM_SPAAC.aac", "São Paulo", "Sertanejo • Popular");
        addFallback(list, "terra_fm_go", "Terra FM 104.3 Goiânia", "https://ssl.zoeweb.net/proxy/terrafmgo?mp=/stream", "Goiás", "Sertanejo • Modão");
        addFallback(list, "positiva_go", "Positiva FM 98.9 Goiânia", "https://ice.fabricahost.com.br/positivafmgo", "Goiás", "Sertanejo • Sucessos");
        addFallback(list, "interativa_go", "Interativa FM 94.9 Goiânia", "https://ssl.zoeweb.net/proxy/interativafm?mp=/stream", "Goiás", "Pop • Hits • Goiânia");
        addFallback(list, "cbn_sp", "CBN São Paulo 90.5", "https://playerservices.streamtheworld.com/api/livestream-redirect/CBN_SPAAC.aac", "São Paulo", "Notícias • Esportes");
        addFallback(list, "bandnews", "BandNews FM 96.9", "https://playerservices.streamtheworld.com/api/livestream-redirect/BANDNEWSFM_SPAAC.aac", "São Paulo", "Notícias • Jornalismo");
        addFallback(list, "itatiaia", "Rádio Itatiaia 95.7", "https://8903.brasilstream.com.br/stream", "Minas Gerais", "Notícias • Esportes • Futebol");
        addFallback(list, "transamerica", "Transamérica 100.1", "https://playerservices.streamtheworld.com/api/livestream-redirect/RT_SPAAC.aac", "São Paulo", "Pop • Esportes • Futebol");
        addFallback(list, "novabrasil", "NovaBrasil FM 89.7", "https://playerservices.streamtheworld.com/api/livestream-redirect/NOVABRASIL_SPAAC.aac", "São Paulo", "MPB • Pop • Flashback");
        addFallback(list, "kiss_fm", "Kiss FM 92.5", "https://cloud2.cdnseguro.com:23538/stream", "São Paulo", "Rock Clássico • Flashback");
        addFallback(list, "feliz_fm", "Feliz FM 92.9", "https://playerservices.streamtheworld.com/api/livestream-redirect/FELIZFM_SPAAC.aac", "São Paulo", "Gospel • Cristã");
        addFallback(list, "novo_tempo", "Rádio Novo Tempo", "https://stream.live.novotempo.com/radio/smil:rntSalvadorBA.smil/playlist.m3u8", "Brasil", "Gospel • Cristã");
        addFallback(list, "gaucha", "Rádio Gaúcha 93.7", "https://liverdgaupoa.rbsdirect.com.br/primary/gaucha_rbs.sdp/playlist.m3u8", "Rio Grande do Sul", "Notícias • Esportes");
        return list;
    }

    private void addFallback(List<WebStation> list, String id, String name, String url, String state, String tags) {
        WebStation s = new WebStation();
        s.id = id; s.name = name; s.streamUrl = url; s.state = state; s.tags = tags; s.bitrate = 128; s.codec = "AAC";
        list.add(s);
    }

    // ---- FAVORITES PERSISTENCE ----
    private File getFavFile() {
        File dir = new File(Environment.getExternalStorageDirectory(), "K4811/radio");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "web_favorites.json");
    }

    public List<WebStation> loadFavorites() {
        List<WebStation> list = new ArrayList<WebStation>();
        try {
            File f = getFavFile();
            if (!f.exists()) return list;
            BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            JSONArray arr = new JSONArray(sb.toString());
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                WebStation s = new WebStation();
                s.id = o.optString("id", "");
                s.name = o.optString("name", "");
                s.streamUrl = o.optString("url", "");
                s.favicon = o.optString("favicon", "");
                s.state = o.optString("state", "");
                s.tags = o.optString("tags", "");
                s.bitrate = o.optInt("bitrate", 0);
                s.codec = o.optString("codec", "");
                if (!s.streamUrl.isEmpty()) list.add(s);
            }
        } catch (Exception ignored) {}
        return list;
    }

    public boolean isFavorite(WebStation st) {
        if (st == null) return false;
        for (WebStation f : loadFavorites()) {
            if (st.streamUrl.equals(f.streamUrl) || (!st.id.isEmpty() && st.id.equals(f.id))) return true;
        }
        return false;
    }

    public boolean toggleFavorite(WebStation st) {
        if (st == null) return false;
        List<WebStation> favs = loadFavorites();
        int idx = -1;
        for (int i = 0; i < favs.size(); i++) {
            WebStation f = favs.get(i);
            if (st.streamUrl.equals(f.streamUrl) || (!st.id.isEmpty() && st.id.equals(f.id))) {
                idx = i;
                break;
            }
        }
        boolean added;
        if (idx >= 0) {
            favs.remove(idx);
            added = false;
        } else {
            favs.add(0, st);
            added = true;
        }
        saveFavorites(favs);
        return added;
    }

    private void saveFavorites(List<WebStation> favs) {
        try {
            JSONArray arr = new JSONArray();
            for (WebStation s : favs) {
                JSONObject o = new JSONObject();
                o.put("id", s.id);
                o.put("name", s.name);
                o.put("url", s.streamUrl);
                o.put("favicon", s.favicon);
                o.put("state", s.state);
                o.put("tags", s.tags);
                o.put("bitrate", s.bitrate);
                o.put("codec", s.codec);
                arr.put(o);
            }
            FileOutputStream fos = new FileOutputStream(getFavFile());
            fos.write(arr.toString(2).getBytes("UTF-8"));
            fos.flush();
            fos.close();
        } catch (Exception ignored) {}
    }

    // ---- WEB LOGO CACHE ----
    public Bitmap loadOrDownloadLogo(WebStation st) {
        if (st == null || TextUtils.isEmpty(st.favicon)) return null;
        String key = "w_" + Integer.toHexString(st.favicon.hashCode());
        synchronized (logoCache) {
            Bitmap b = logoCache.get(key);
            if (b != null && !b.isRecycled()) return b;
        }
        File dir = new File(ctx.getCacheDir(), "web_logos");
        if (!dir.exists()) dir.mkdirs();
        File f = new File(dir, key + ".png");
        if (f.exists() && f.length() > 120) {
            Bitmap b = decodeSampledFile(f.getAbsolutePath(), 180);
            if (b != null) {
                synchronized (logoCache) { logoCache.put(key, b); }
                return b;
            }
        }
        HttpURLConnection conn = null;
        try {
            URL u = new URL(st.favicon);
            conn = (HttpURLConnection) u.openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(6000);
            conn.setRequestProperty("User-Agent", "RegisCarRadio/1.3.0");
            if (conn.getResponseCode() != 200) return null;
            InputStream is = conn.getInputStream();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            int tot = 0;
            while ((r = is.read(buf)) != -1 && tot < 600000) {
                baos.write(buf, 0, r);
                tot += r;
            }
            is.close();
            byte[] data = baos.toByteArray();
            Bitmap bmp = decodeSampledBytes(data, 180);
            if (bmp != null) {
                int max = 180;
                if (bmp.getWidth() > max || bmp.getHeight() > max) {
                    float ratio = Math.min((float) max / bmp.getWidth(), (float) max / bmp.getHeight());
                    Bitmap sc = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(bmp.getWidth() * ratio)),
                            Math.max(1, Math.round(bmp.getHeight() * ratio)), true);
                    if (sc != bmp) bmp.recycle();
                    bmp = sc;
                }
                FileOutputStream fos = new FileOutputStream(f);
                bmp.compress(Bitmap.CompressFormat.PNG, 90, fos);
                fos.flush();
                fos.close();
                synchronized (logoCache) { logoCache.put(key, bmp); }
                return bmp;
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    public Bitmap getCachedLogoOnly(WebStation st) {
        if (st == null || TextUtils.isEmpty(st.favicon)) return null;
        String key = "w_" + Integer.toHexString(st.favicon.hashCode());
        synchronized (logoCache) {
            Bitmap b = logoCache.get(key);
            if (b != null && !b.isRecycled()) return b;
        }
        File f = new File(new File(ctx.getCacheDir(), "web_logos"), key + ".png");
        if (f.exists() && f.length() > 120) {
            Bitmap b = decodeSampledFile(f.getAbsolutePath(), 180);
            if (b != null) {
                synchronized (logoCache) { logoCache.put(key, b); }
                return b;
            }
        }
        return null;
    }
}
