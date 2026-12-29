package com.astrodx.plugin;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Embedded In-APK AstroDX Space OpenAPI Protocol Adapter (127.0.0.1:8787).
 *
 * Implements exact pagination, search, covers, and native ZIP downloads for:
 *  - majdata : https://majdata.net/api3/api/maichart/list?sort=&page={p}&search={kw} (30/page, cached)
 *  - saop    : https://adxdls.saop.cc/library/catalog.json + /charts/search-index.json + /charts/specs.json
 *  - adxc    : https://adxc.saop.cc/api/v1/search + /api/v1/discovery + /api/v1/download-plans
 *  - all     : Combined live search across Majdata + SAOP + ADXC
 */
public final class LocalSpaceServer {
    private static final String TAG = "AstroDXPlugin";
    public static final int PORT = 8787;

    private static volatile boolean sStarted = false;
    private static final ExecutorService POOL = Executors.newCachedThreadPool();

    private static final String[] DIFF_ALIASES = {
            "", "Easy", "Basic", "Advanced", "Expert", "Master", "Re:Master", "Utage"
    };
    private static final String[] DIFF_COLORS = {
            "", "#1EA3DF", "#22BB5B", "#FB9C2D", "#F64861", "#9E45E2", "#BA67F8", "#FF529A"
    };

    public interface ProgressCallback {
        void onProgress(int pct, String msg);
    }

    public static final class ChartDetailInfo {
        public int levelId;
        public String source;
        public String sourceDisplay;
        public String upstreamId;
        public String title;
        public String artist;
        public String designer;
        public String uploader;
        public String description;
        public String aliases;
        public String collectionName;
        public String folderName;
        public List<String> levels = new ArrayList<>();
        public List<String> tags = new ArrayList<>();
    }

    private static final class ChartEntry {
        int levelId;
        String source;       // "majdata" | "saop" | "adxc"
        String upstreamId;   // Majdata GUID, SAOP short id ("11889"), or ADXC publicId
        String title;
        String romajiTitle;
        String artist;
        String designer;
        String uploader;
        String description;
        String aliasesText;
        String coverUrl;
        String fullCoverUrl;
        String cabinet;      // "dx" | "std" | ""
        boolean hasPv;
        String searchBlob;   // lowercase title + en + romaji + artist + aliases + id for instant search
        long timestampMs;
        List<String> levels = new ArrayList<>();
        List<String> tags = new ArrayList<>();
    }

    // --- Interactive Filter & Sort State (controlled by SpaceFilterBar) ---
    private static volatile String sFilterDiff = "all";       // all|le11|12|13|13p|14|14p|15p|utage
    private static volatile String sFilterSort = "default";   // default|hot|lv_desc|lv_asc|title
    private static volatile String sFilterCabinet = "all";    // all|dx|std
    private static volatile boolean sFilterOnlyUninstalled = false;
    private static volatile boolean sFilterOnlyWithPv = false;

    public static String getFilterDiff() { return sFilterDiff; }
    public static void setFilterDiff(String v) { sFilterDiff = (v == null || v.isEmpty()) ? "all" : v; }
    public static String getFilterSort() { return sFilterSort; }
    public static void setFilterSort(String v) { sFilterSort = (v == null || v.isEmpty()) ? "default" : v; }
    public static String getFilterCabinet() { return sFilterCabinet; }
    public static void setFilterCabinet(String v) { sFilterCabinet = (v == null || v.isEmpty()) ? "all" : v; }
    public static boolean isFilterOnlyUninstalled() { return sFilterOnlyUninstalled; }
    public static void setFilterOnlyUninstalled(boolean v) { sFilterOnlyUninstalled = v; }
    public static boolean isFilterOnlyWithPv() { return sFilterOnlyWithPv; }
    public static void setFilterOnlyWithPv(boolean v) { sFilterOnlyWithPv = v; }

    public static int getActiveExtraFilterCount() {
        int c = 0;
        if (sFilterOnlyUninstalled) c++;
        if (sFilterOnlyWithPv) c++;
        if (!"all".equals(sFilterCabinet)) c++;
        return c;
    }

    public static void resetAllFilters() {
        sFilterDiff = "all";
        sFilterSort = "default";
        sFilterCabinet = "all";
        sFilterOnlyUninstalled = false;
        sFilterOnlyWithPv = false;
    }

    private static boolean hasAnyLocalFilterOrSort() {
        return !"all".equals(sFilterDiff)
                || !"all".equals(sFilterCabinet)
                || sFilterOnlyUninstalled
                || sFilterOnlyWithPv
                || "lv_desc".equals(sFilterSort)
                || "lv_asc".equals(sFilterSort)
                || "title".equals(sFilterSort);
    }

    private static double parseNumericLevel(String lv) {
        if (lv == null) return -1.0;
        String s = lv.trim();
        if (s.isEmpty()) return -1.0;
        boolean plus = s.contains("+");
        Matcher m = Pattern.compile("(\\d+(?:\\.\\d+)?)").matcher(s);
        if (!m.find()) return -1.0;
        try {
            double v = Double.parseDouble(m.group(1));
            if (plus && Math.floor(v) == v) v += 0.7;
            return v;
        } catch (NumberFormatException ex) {
            return -1.0;
        }
    }

    private static double maxDifficultyOf(ChartEntry e) {
        double best = -1.0;
        for (String lv : e.levels) {
            double v = parseNumericLevel(lv);
            if (v > best) best = v;
        }
        return best;
    }

    private static boolean matchesDiffBucket(ChartEntry e, String bucket) {
        if ("all".equals(bucket)) return true;
        if ("utage".equals(bucket)) {
            if (e.levels.size() >= 7 && e.levels.get(6) != null && !e.levels.get(6).isEmpty()) return true;
            for (String lv : e.levels) {
                if (lv != null && (lv.contains("?") || lv.contains("宴"))) return true;
            }
            return false;
        }
        for (int i = 0; i < e.levels.size(); i++) {
            String lv = e.levels.get(i);
            double v = parseNumericLevel(lv);
            if (v < 0) continue;
            if ("le11".equals(bucket) && v <= 11.99) return true;
            if ("12".equals(bucket) && v >= 12.0 && v < 13.0) return true;
            if ("13".equals(bucket) && v >= 13.0 && v < 13.6) return true;
            if ("13p".equals(bucket) && v >= 13.6 && v < 14.0) return true;
            if ("14".equals(bucket) && v >= 14.0 && v < 14.6) return true;
            if ("14p".equals(bucket) && v >= 14.6 && v < 15.0) return true;
            if ("15p".equals(bucket) && v >= 15.0) return true;
        }
        return false;
    }

    private static boolean isChartInstalledOnDisk(ChartEntry e) {
        try {
            Activity act = WebViewSessionEngine.getUnityActivity();
            if (act == null) return false;
            String nativeDir = SpacePluginBridge.nativeGetLevelsDirectory();
            File root = (nativeDir != null && !nativeDir.trim().isEmpty())
                    ? new File(nativeDir.trim())
                    : new File(act.getExternalFilesDir(null), "levels");
            return new File(root, buildCleanFolderName(e)).isDirectory();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean matchesAllFilters(ChartEntry e) {
        if (!matchesDiffBucket(e, sFilterDiff)) return false;
        if (!"all".equals(sFilterCabinet)) {
            String cab = e.cabinet != null ? e.cabinet.toLowerCase(Locale.ROOT) : "";
            if ("dx".equals(sFilterCabinet) && !cab.contains("dx")) return false;
            if ("std".equals(sFilterCabinet) && !cab.contains("std") && !cab.contains("standard")) return false;
        }
        if (sFilterOnlyWithPv && "saop".equals(e.source) && !e.hasPv) {
            // Check specs if loaded
            JSONObject sp = SAOP_SPECS_BY_SLUG.get(e.upstreamId);
            if (sp != null && sp.optJSONArray("files") != null) {
                JSONArray fs = sp.optJSONArray("files");
                for (int i = 0; i < fs.length(); i++) {
                    JSONObject fo = fs.optJSONObject(i);
                    if (fo != null && fo.optString("name", "").toLowerCase(Locale.ROOT).endsWith(".mp4")) {
                        e.hasPv = true;
                        break;
                    }
                }
            }
            if (!e.hasPv) return false;
        }
        if (sFilterOnlyUninstalled && isChartInstalledOnDisk(e)) return false;
        return true;
    }

    private static List<ChartEntry> applyFiltersAndSort(List<ChartEntry> src) {
        List<ChartEntry> out = new ArrayList<>();
        for (ChartEntry e : src) {
            if (matchesAllFilters(e)) out.add(e);
        }
        final String sm = sFilterSort;
        if ("lv_desc".equals(sm)) {
            Collections.sort(out, new java.util.Comparator<ChartEntry>() {
                @Override
                public int compare(ChartEntry a, ChartEntry b) {
                    return Double.compare(maxDifficultyOf(b), maxDifficultyOf(a));
                }
            });
        } else if ("lv_asc".equals(sm)) {
            Collections.sort(out, new java.util.Comparator<ChartEntry>() {
                @Override
                public int compare(ChartEntry a, ChartEntry b) {
                    double da = maxDifficultyOf(a);
                    double db = maxDifficultyOf(b);
                    if (da < 0) da = 999;
                    if (db < 0) db = 999;
                    return Double.compare(da, db);
                }
            });
        } else if ("title".equals(sm)) {
            Collections.sort(out, new java.util.Comparator<ChartEntry>() {
                @Override
                public int compare(ChartEntry a, ChartEntry b) {
                    String ta = a.title != null ? a.title : "";
                    String tb = b.title != null ? b.title : "";
                    return ta.compareToIgnoreCase(tb);
                }
            });
        }
        return out;
    }

    private static final class SearchPageResult {
        final List<ChartEntry> items;
        final int totalCount;

        SearchPageResult(List<ChartEntry> items, int totalCount) {
            this.items = items;
            this.totalCount = totalCount;
        }
    }

    private static final class CachedMajPage {
        final List<ChartEntry> items;
        final long fetchedAtMs;
        CachedMajPage(List<ChartEntry> items) {
            this.items = items;
            this.fetchedAtMs = System.currentTimeMillis();
        }
    }

    private static final Map<Integer, ChartEntry> CHART_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, CachedMajPage> MAJ_PAGE_CACHE = new ConcurrentHashMap<>();
    private static volatile int sMajPageSize = 30;

    // SAOP (adxdls.saop.cc) full static catalog + specs cache
    private static final Object SAOP_LOCK = new Object();
    private static volatile List<ChartEntry> sSaopCatalog = null;
    private static volatile JSONObject sSaopSpecs = null;
    private static final Map<String, String> SAOP_SLUG_TO_ID = new ConcurrentHashMap<>();
    private static final Map<String, JSONObject> SAOP_SPECS_BY_SLUG = new ConcurrentHashMap<>();

    // ADXC (adxc.saop.cc) cached discovery/search
    private static final Map<String, CachedMajPage> ADXC_CACHE = new ConcurrentHashMap<>();

    // Track last keyword per source mode so if AstroDX forgets to reset offset on new keyword, we handle it gracefully
    private static final Map<String, String> LAST_KW_BY_MODE = new ConcurrentHashMap<>();

    // Track last displayed page's levelIds so BatchDownloadDialog can offer 1-tap multi-select on current page
    private static volatile List<Integer> sLastPageLevelIds = Collections.emptyList();
    private static volatile String sLastSearchMode = "majdata";

    public static String getLastSearchMode() {
        return sLastSearchMode;
    }

    public static List<ChartDetailInfo> getCurrentPageCharts() {
        List<Integer> ids = sLastPageLevelIds;
        List<ChartDetailInfo> out = new ArrayList<>();
        if (ids == null) return out;
        for (Integer id : ids) {
            ChartDetailInfo info = getChartDetailInfo(id);
            if (info != null) out.add(info);
        }
        return out;
    }

    /**
     * Draws up to `count` random charts matching the user's chosen source, difficulty bucket,
     * cabinet type, PV requirement, and uninstalled filter.
     */
    public static List<ChartDetailInfo> drawRandomCharts(
            String sourceMode,
            String diffBucket,
            String cabinet,
            boolean onlyWithPv,
            boolean onlyUninstalled,
            int count) {
        String mode = (sourceMode == null || sourceMode.isEmpty() || "current".equals(sourceMode))
                ? sLastSearchMode : sourceMode.toLowerCase(Locale.ROOT);
        if ("official".equals(mode)) mode = "saop";

        List<ChartEntry> pool = new ArrayList<>();
        java.util.Random rng = new java.util.Random();

        if ("saop".equals(mode) || "all".equals(mode)) {
            if (onlyWithPv) ensureSaopSpecsLoaded();
            pool.addAll(ensureSaopCatalogLoaded());
        }
        if ("majdata".equals(mode) || "all".equals(mode)) {
            // Pick 3 distinct random Majdata pages across recent & deeper pages for true variety
            int[] pages = new int[]{
                    rng.nextInt(4),
                    4 + rng.nextInt(14),
                    18 + rng.nextInt(30)
            };
            for (int p : pages) {
                List<ChartEntry> pg = fetchMajdataUpstreamPage("", p);
                if (!pg.isEmpty()) pool.addAll(pg);
            }
            if (pool.isEmpty()) {
                pool.addAll(fetchMajdataUpstreamPage("", 0));
            }
        }
        if ("adxc".equals(mode) || "all".equals(mode)) {
            SearchPageResult r = searchAdxcCommunity("", 0, 50);
            pool.addAll(r.items);
        }

        // Deduplicate & apply the user's explicit random-draw criteria (independent of SpaceFilterBar state)
        Map<Integer, ChartEntry> unique = new HashMap<>();
        for (ChartEntry e : pool) {
            if (e == null || unique.containsKey(e.levelId)) continue;
            if (!matchesDiffBucket(e, diffBucket)) continue;
            if (!"all".equals(cabinet)) {
                String cab = e.cabinet != null ? e.cabinet.toLowerCase(Locale.ROOT) : "";
                if ("dx".equals(cabinet) && !cab.contains("dx")) continue;
                if ("std".equals(cabinet) && !cab.contains("std") && !cab.contains("standard")) continue;
            }
            if (onlyWithPv) {
                if ("saop".equals(e.source)) {
                    if (!e.hasPv) {
                        JSONObject sp = SAOP_SPECS_BY_SLUG.get(e.upstreamId);
                        if (sp != null && sp.optJSONArray("files") != null) {
                            JSONArray fs = sp.optJSONArray("files");
                            for (int i = 0; i < fs.length(); i++) {
                                JSONObject fo = fs.optJSONObject(i);
                                if (fo != null && fo.optString("name", "").toLowerCase(Locale.ROOT).endsWith(".mp4")) {
                                    e.hasPv = true;
                                    break;
                                }
                            }
                        }
                    }
                    if (!e.hasPv) continue;
                }
            }
            if (onlyUninstalled && isChartInstalledOnDisk(e)) continue;
            unique.put(e.levelId, e);
        }

        List<ChartEntry> candidates = new ArrayList<>(unique.values());
        Collections.shuffle(candidates, rng);

        List<ChartDetailInfo> picked = new ArrayList<>();
        int lim = Math.min(Math.max(1, count), candidates.size());
        for (int i = 0; i < lim; i++) {
            ChartDetailInfo info = getChartDetailInfo(candidates.get(i).levelId);
            if (info != null) picked.add(info);
        }
        Log.i(TAG, "drawRandomCharts mode=" + mode + " diff=" + diffBucket + " cab=" + cabinet
                + " pv=" + onlyWithPv + " uninst=" + onlyUninstalled + " -> " + picked.size()
                + " / " + candidates.size() + " candidates");
        return picked;
    }

    public static synchronized void startOnce() {
        if (sStarted) return;
        sStarted = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                runServerLoop();
            }
        }, "AdxLocalSpaceServer");
        t.setDaemon(true);
        t.start();
    }

    private static void runServerLoop() {
        try (ServerSocket server = new ServerSocket(PORT, 32, InetAddress.getByName("127.0.0.1"))) {
            Log.i(TAG, "Embedded LocalSpaceServer listening on http://127.0.0.1:" + PORT);
            while (true) {
                final Socket client = server.accept();
                POOL.execute(new Runnable() {
                    @Override
                    public void run() {
                        handleClient(client);
                    }
                });
            }
        } catch (Throwable t) {
            Log.e(TAG, "LocalSpaceServer stopped/failed on port " + PORT, t);
            sStarted = false;
        }
    }

    private static void handleClient(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(35000);
            BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            String reqLine = br.readLine();
            if (reqLine == null || reqLine.trim().isEmpty()) return;

            int contentLen = 0;
            String line;
            while ((line = br.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                    try {
                        contentLen = Integer.parseInt(line.substring(15).trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            if (contentLen > 0 && contentLen < 65536) {
                char[] discard = new char[contentLen];
                br.read(discard, 0, contentLen);
            }

            String[] parts = reqLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String rawTarget = parts.length > 1 ? parts[1] : "/";
            String path = rawTarget;
            String query = "";
            int qIdx = rawTarget.indexOf('?');
            if (qIdx >= 0) {
                path = rawTarget.substring(0, qIdx);
                query = rawTarget.substring(qIdx + 1);
            }
            Map<String, String> params = parseQuery(query);

            String mode = "majdata";
            String subPath = path;
            if (path.startsWith("/source/")) {
                int slash = path.indexOf('/', 8);
                if (slash > 8) {
                    mode = path.substring(8, slash).toLowerCase(Locale.ROOT);
                    subPath = path.substring(slash);
                } else {
                    mode = path.substring(8).toLowerCase(Locale.ROOT);
                    subPath = "/";
                }
            }

            OutputStream out = s.getOutputStream();
            dispatch(method, mode, subPath, params, out);
        } catch (Throwable t) {
            Log.w(TAG, "HTTP handler error: " + t.getMessage());
        }
    }

    private static void dispatch(String method, String mode, String subPath, Map<String, String> q, OutputStream out)
            throws Exception {
        // 1. /status
        if (subPath.equals("/status")) {
            String name = "Majdata.net";
            String hp = "https://majdata.net/";
            if ("saop".equals(mode)) {
                name = "SAOP Charts";
                hp = "https://adxdls.saop.cc/";
            } else if ("adxc".equals(mode)) {
                name = "ADXC Comm";
                hp = "https://adxc.saop.cc/";
            } else if ("all".equals(mode)) {
                name = "ALL Sources";
                hp = "https://majdata.net/";
            }
            String base = "http://127.0.0.1:" + PORT + "/source/" + mode;
            JSONObject obj = new JSONObject();
            obj.put("serverName", name);
            obj.put("faviconUrl", base + "/favicon.png");
            obj.put("homepageUrl", hp);
            obj.put("signupUrl", hp);
            obj.put("isAuthorized", true);
            obj.put("serverApiUrl", base);
            sendJson(out, 200, obj.toString());
            return;
        }

        // 2. Auth endpoints
        if (subPath.equals("/auth/login") || subPath.equals("/auth/refresh")) {
            sendJson(out, 200, "{\"tokenType\":\"Bearer\",\"accessToken\":\"adx-local-token\",\"expiresIn\":31536000,\"refreshToken\":\"adx-local-refresh\"}");
            return;
        }
        if (subPath.equals("/user/auth/info")) {
            sendJson(out, 200, "{\"id\":\"local-user\",\"email\":\"player@local\",\"userName\":\"Player\",\"roles\":[\"User\"],\"gravatarHash\":\"00000000000000000000000000000000\",\"description\":\"AstroDX Native Plugin\",\"status\":0,\"deleteTime\":null}");
            return;
        }
        if (subPath.equals("/favicon.png")) {
            sendBytes(out, 200, "image/png", makeFallbackPng(mode.toUpperCase(Locale.ROOT), "Space"));
            return;
        }

        // 3. /level/search
        if (subPath.equals("/level/search")) {
            String kw = q.containsKey("searchKeywords") ? q.get("searchKeywords").trim() : "";
            int limit = Math.max(1, Math.min(50, parseIntOr(q.get("limit"), 10)));
            int offset = Math.max(0, parseIntOr(q.get("offset"), 0));

            // Safety net: if keyword changed while UI was on a non-zero page, reset offset to 0
            String prevKw = LAST_KW_BY_MODE.put(mode, kw);
            if (prevKw != null && !prevKw.equals(kw) && offset > 0) {
                Log.i(TAG, "Keyword changed ('" + prevKw + "' -> '" + kw + "') while offset=" + offset + "; clamping to 0");
                offset = 0;
            }

            Log.i(TAG, "Space /level/search mode=" + mode + " kw='" + kw + "' limit=" + limit + " offset=" + offset);

            SearchPageResult res;
            if ("majdata".equals(mode)) {
                res = searchMajdataExact(kw, offset, limit);
            } else if ("saop".equals(mode)) {
                res = searchSaopCatalog(kw, offset, limit);
            } else if ("adxc".equals(mode)) {
                res = searchAdxcCommunity(kw, offset, limit);
            } else {
                // "all": combine proportional slices from Majdata + SAOP + ADXC
                int half = Math.max(1, limit / 2);
                SearchPageResult rMaj = searchMajdataExact(kw, offset / 2, half);
                SearchPageResult rSaop = searchSaopCatalog(kw, offset / 2, limit - half);
                List<ChartEntry> merged = new ArrayList<>();
                merged.addAll(rMaj.items);
                merged.addAll(rSaop.items);
                if (merged.size() < limit) {
                    SearchPageResult rAdxc = searchAdxcCommunity(kw, 0, limit - merged.size());
                    merged.addAll(rAdxc.items);
                }
                res = new SearchPageResult(merged, rMaj.totalCount + rSaop.totalCount);
            }

            JSONObject resp = new JSONObject();
            JSONArray arr = new JSONArray();
            List<Integer> pageIds = new ArrayList<>(res.items.size());
            for (ChartEntry e : res.items) {
                arr.put(serializeLevelSnapshot(e, false));
                pageIds.add(e.levelId);
            }
            sLastSearchMode = mode;
            sLastPageLevelIds = pageIds;
            resp.put("count", res.totalCount);
            resp.put("levels", arr);
            int curPage1 = (offset / limit) + 1;
            int totalPages = Math.max(1, (res.totalCount + limit - 1) / limit);
            SpaceFilterBar.updatePageInfo(mode, curPage1, totalPages, res.totalCount);
            sendJson(out, 200, resp.toString());
            return;
        }

        // 4. /level/<id>/jacket
        Matcher mJacket = Pattern.compile("^/level/(\\d+)/jacket$").matcher(subPath);
        if (mJacket.matches()) {
            int id = Integer.parseInt(mJacket.group(1));
            ChartEntry e = CHART_CACHE.get(id);
            byte[] img = fetchCoverBytes(e, false);
            String mime = detectImageMime(img);
            sendBytes(out, 200, mime, img);
            return;
        }

        // 5. /level/snapshot/<id>/download or /level/<id>/download
        Matcher mDl = Pattern.compile("^/level/(?:snapshot/)?(\\d+)/download$").matcher(subPath);
        if (mDl.matches()) {
            int id = Integer.parseInt(mDl.group(1));
            ChartEntry e = CHART_CACHE.get(id);
            if (e == null) {
                sendJson(out, 404, "{\"error\":\"Chart not found in cache\"}");
                return;
            }
            Log.i(TAG, "Building live chart ZIP for id=" + id + " (" + e.source + ":" + e.upstreamId + " " + e.title + ")");
            boolean withVideo = "true".equalsIgnoreCase(q.get("withVideo"));
            byte[] zip = buildChartZipViaWebView(e, withVideo);
            if (zip == null || zip.length < 32) {
                WebViewSessionEngine.showToast("下载失败(" + e.source + "): 请点取消后重试或检查网络");
                sendJson(out, 502, "{\"error\":\"Failed to download chart assets\"}");
                return;
            }
            sendDownload(out, "level-" + id + ".zip", zip);
            return;
        }

        // 6. /level/<id>
        Matcher mGet = Pattern.compile("^/level/(\\d+)$").matcher(subPath);
        if (mGet.matches()) {
            int id = Integer.parseInt(mGet.group(1));
            ChartEntry e = CHART_CACHE.get(id);
            if (e == null) {
                sendJson(out, 404, "{\"error\":\"Level not found\"}");
                return;
            }
            sendJson(out, 200, serializeLevelSnapshot(e, "true".equalsIgnoreCase(q.get("withContent"))).toString());
            return;
        }

        // 7. /playlists/search
        if (subPath.equals("/playlists/search")) {
            JSONArray pls = new JSONArray();
            if ("majdata".equals(mode) || "all".equals(mode)) {
                SearchPageResult r = searchMajdataExact("", 0, 10);
                pls.put(serializePlaylist(900001, "Majdata.net Latest", "Latest charts from Majdata.net", r.items));
            }
            if ("saop".equals(mode) || "all".equals(mode)) {
                SearchPageResult r = searchSaopCatalog("", 0, 10);
                pls.put(serializePlaylist(900002, "SAOP Official Archive", "Charts from adxdls.saop.cc", r.items));
            }
            if ("adxc".equals(mode) || "all".equals(mode)) {
                SearchPageResult r = searchAdxcCommunity("", 0, 10);
                pls.put(serializePlaylist(900003, "ADXC Community", "Community charts from adxc.saop.cc", r.items));
            }
            JSONObject resp = new JSONObject();
            resp.put("count", pls.length());
            resp.put("playlists", pls);
            sendJson(out, 200, resp.toString());
            return;
        }

        Matcher mPlThumb = Pattern.compile("^/playlists?/(\\d+)/thumbnail$").matcher(subPath);
        if (mPlThumb.matches()) {
            int pid = Integer.parseInt(mPlThumb.group(1));
            String title = (pid == 900002) ? "SAOP Pack" : (pid == 900003 ? "ADXC Pack" : "Majdata Pack");
            sendBytes(out, 200, "image/png", makeFallbackPng(title, "Playlist"));
            return;
        }

        Matcher mPlDl = Pattern.compile("^/playlists?/(\\d+)/download$").matcher(subPath);
        if (mPlDl.matches()) {
            int pid = Integer.parseInt(mPlDl.group(1));
            List<ChartEntry> src = (pid == 900002) ? searchSaopCatalog("", 0, 5).items
                    : (pid == 900003 ? searchAdxcCommunity("", 0, 5).items : searchMajdataExact("", 0, 5).items);
            byte[] zip = buildPlaylistZip(src);
            sendDownload(out, "playlist-" + pid + ".zip", zip);
            return;
        }

        sendJson(out, 404, "{\"error\":\"Unknown route: " + subPath + "\"}");
    }

    // =========================================================================
    // 1. Majdata.net — Exact 30/page Cached Pagination & Search
    //    Official API (TeamMajdata/MajdataNet src/config/api.ts):
    //    GET /api3/api/maichart/list?sort=&page={page}&search={encodeURIComponent(kw)}
    // =========================================================================
    private static List<ChartEntry> fetchMajdataUpstreamPage(String kw, int majPage) {
        String majSort = "hot".equals(sFilterSort) ? "like" : "";
        String cacheKey = kw.toLowerCase(Locale.ROOT) + "#" + majSort + "#" + majPage;
        CachedMajPage cached = MAJ_PAGE_CACHE.get(cacheKey);
        if (cached != null && (System.currentTimeMillis() - cached.fetchedAtMs) < 60_000L) {
            return cached.items;
        }

        List<ChartEntry> list = new ArrayList<>();
        try {
            String url = "https://majdata.net/api3/api/maichart/list?sort=" + majSort + "&page=" + majPage
                    + "&search=" + URLEncoder.encode(kw, "UTF-8");
            WebViewSessionEngine.FetchResult fr = WebViewSessionEngine.fetch(
                    WebViewSessionEngine.ORIGIN_MAJDATA, url, 18, true);
            if (fr.challengeDetected || fr.status != 200 || fr.body.length == 0) {
                Log.w(TAG, "Majdata page=" + majPage + " kw='" + kw + "' failed: status=" + fr.status
                        + " cf=" + fr.challengeDetected + " err=" + fr.error);
                return list;
            }
            String txt = fr.bodyAsUtf8().trim();
            JSONArray arr;
            if (txt.startsWith("[")) {
                arr = new JSONArray(txt);
            } else {
                JSONObject root = new JSONObject(txt);
                arr = root.optJSONArray("data");
                if (arr == null) arr = root.optJSONArray("items");
                if (arr == null) arr = new JSONArray();
            }

            if (majPage == 0 && kw.isEmpty() && arr.length() >= 10) {
                sMajPageSize = arr.length();
            }

            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                String mid = item.optString("id", "").trim();
                if (mid.isEmpty()) continue;

                ChartEntry e = new ChartEntry();
                e.source = "majdata";
                e.upstreamId = mid;
                e.levelId = deterministicId("majdata", mid);
                e.title = item.optString("title", "Untitled");
                e.artist = item.optString("artist", "Unknown");
                e.designer = item.optString("designer", "Majnet");
                e.uploader = item.optString("uploader", e.designer);
                e.description = "[Majdata.net] ID: " + mid;
                e.coverUrl = "https://majdata.net/api3/api/maichart/" + mid + "/image";
                e.fullCoverUrl = "https://majdata.net/api3/api/maichart/" + mid + "/image?fullImage=true";
                e.timestampMs = System.currentTimeMillis() - (majPage * 100000L) - (i * 1000L);

                JSONArray lvs = item.optJSONArray("levels");
                if (lvs != null) {
                    for (int k = 0; k < Math.min(7, lvs.length()); k++) {
                        e.levels.add(lvs.isNull(k) ? "" : lvs.optString(k, "").trim());
                    }
                }
                JSONArray tags = item.optJSONArray("tags");
                if (tags != null) {
                    for (int k = 0; k < tags.length(); k++) {
                        String tg = tags.optString(k, "").trim();
                        if (!tg.isEmpty()) e.tags.add(tg);
                    }
                }
                e.tags.add("majdata");
                CHART_CACHE.put(e.levelId, e);
                list.add(e);
            }
            MAJ_PAGE_CACHE.put(cacheKey, new CachedMajPage(list));
            Log.i(TAG, "Majdata fetched page=" + majPage + " kw='" + kw + "' -> " + list.size() + " items (pageSize=" + sMajPageSize + ")");
        } catch (Throwable t) {
            Log.e(TAG, "fetchMajdataUpstreamPage error", t);
        }
        return list;
    }

    private static SearchPageResult searchMajdataExact(String kw, int offset, int limit) {
        if (hasAnyLocalFilterOrSort()) {
            // Pull up to 3 upstream pages (90 charts) so difficulty/uninstalled/sort filters give full pages
            List<ChartEntry> pool = new ArrayList<>();
            int basePage = Math.max(0, (offset / Math.max(10, sMajPageSize)));
            for (int p = 0; p < 3; p++) {
                List<ChartEntry> pg = fetchMajdataUpstreamPage(kw, p);
                pool.addAll(pg);
                if (pg.size() < Math.max(10, sMajPageSize)) break;
            }
            List<ChartEntry> filtered = applyFiltersAndSort(pool);
            int total = filtered.size();
            if (offset >= total) return new SearchPageResult(Collections.<ChartEntry>emptyList(), total);
            return new SearchPageResult(filtered.subList(offset, Math.min(total, offset + limit)), total);
        }

        int pageSize = Math.max(10, sMajPageSize);
        int majPage = offset / pageSize;
        int localStart = offset % pageSize;

        List<ChartEntry> page0 = fetchMajdataUpstreamPage(kw, majPage);
        List<ChartEntry> combined = new ArrayList<>();

        if (localStart < page0.size()) {
            int end0 = Math.min(page0.size(), localStart + limit);
            combined.addAll(page0.subList(localStart, end0));
        }

        boolean reachedEnd = page0.size() < pageSize;
        int totalKnown = majPage * pageSize + page0.size();

        // If the requested slice straddles into the next upstream page, fetch majPage + 1
        if (combined.size() < limit && !reachedEnd) {
            List<ChartEntry> page1 = fetchMajdataUpstreamPage(kw, majPage + 1);
            int need = limit - combined.size();
            if (!page1.isEmpty()) {
                combined.addAll(page1.subList(0, Math.min(need, page1.size())));
            }
            reachedEnd = page1.size() < pageSize;
            totalKnown = (majPage + 1) * pageSize + page1.size();
        }

        int reportedCount = reachedEnd
                ? totalKnown
                : Math.max(totalKnown + pageSize, offset + limit + pageSize);
        return new SearchPageResult(combined, reportedCount);
    }

    // =========================================================================
    // 2. SAOP Official Archive (adxdls.saop.cc) — Full Static Catalog + Chinese Aliases
    //    Official endpoints (AdingApkgg/adx-dl):
    //      - /library/catalog.json      (titles, artists, difficulties, cover_url)
    //      - /charts/search-index.json  (aliases[], title_romaji, artist_romaji)
    //      - /charts/specs.json         (per-chart asset URLs on astrodx-charts.saop.cc)
    // =========================================================================
    private static List<ChartEntry> ensureSaopCatalogLoaded() {
        if (sSaopCatalog != null && !sSaopCatalog.isEmpty()) {
            return sSaopCatalog;
        }
        synchronized (SAOP_LOCK) {
            if (sSaopCatalog != null && !sSaopCatalog.isEmpty()) {
                return sSaopCatalog;
            }
            Log.i(TAG, "Loading SAOP catalog from https://adxdls.saop.cc/library/catalog.json ...");
            WebViewSessionEngine.FetchResult catRes = WebViewSessionEngine.fetch(
                    WebViewSessionEngine.ORIGIN_SAOP, "https://adxdls.saop.cc/library/catalog.json", 25, true);
            if (catRes.challengeDetected || catRes.status != 200 || catRes.body.length < 100) {
                Log.w(TAG, "SAOP catalog.json unavailable: status=" + catRes.status + " cf=" + catRes.challengeDetected);
                return Collections.emptyList();
            }

            // Optional search-index.json for community Chinese aliases & romaji
            Map<String, String> aliasExtras = new HashMap<>();
            Map<String, String> aliasDisplay = new HashMap<>();
            Map<String, String> romajiMap = new HashMap<>();
            WebViewSessionEngine.FetchResult idxRes = WebViewSessionEngine.fetch(
                    WebViewSessionEngine.ORIGIN_SAOP, "https://adxdls.saop.cc/charts/search-index.json", 20, false);
            if (!idxRes.challengeDetected && idxRes.status == 200 && idxRes.body.length > 50) {
                try {
                    JSONArray idxArr = new JSONArray(idxRes.bodyAsUtf8().trim());
                    for (int i = 0; i < idxArr.length(); i++) {
                        JSONObject row = idxArr.optJSONObject(i);
                        if (row == null) continue;
                        String id = row.optString("id", "").trim();
                        String slug = row.optString("slug", id).trim();
                        String rom = row.optString("title_romaji", "").trim();
                        StringBuilder sb = new StringBuilder();
                        StringBuilder disp = new StringBuilder();
                        sb.append(' ').append(rom);
                        sb.append(' ').append(row.optString("artist_romaji", ""));
                        JSONArray als = row.optJSONArray("aliases");
                        if (als != null) {
                            for (int k = 0; k < als.length(); k++) {
                                String al = als.optString(k, "").trim();
                                if (!al.isEmpty()) {
                                    sb.append(' ').append(al);
                                    if (disp.length() > 0) disp.append(" / ");
                                    disp.append(al);
                                }
                            }
                        }
                        String extra = sb.toString().toLowerCase(Locale.ROOT);
                        String dispStr = disp.toString();
                        if (!id.isEmpty()) {
                            aliasExtras.put(id, extra);
                            if (!dispStr.isEmpty()) aliasDisplay.put(id, dispStr);
                            if (!rom.isEmpty()) romajiMap.put(id, rom);
                        }
                        if (!slug.isEmpty()) {
                            aliasExtras.put(slug, extra);
                            if (!dispStr.isEmpty()) aliasDisplay.put(slug, dispStr);
                            if (!rom.isEmpty()) romajiMap.put(slug, rom);
                            if (!id.isEmpty()) SAOP_SLUG_TO_ID.put(slug, id);
                        }
                    }
                    Log.i(TAG, "Loaded SAOP search-index.json aliases for " + aliasExtras.size() + " keys");
                } catch (Throwable t) {
                    Log.w(TAG, "SAOP search-index.json parse note: " + t.getMessage());
                }
            }

            List<ChartEntry> entries = new ArrayList<>();
            try {
                JSONObject catObj = new JSONObject(catRes.bodyAsUtf8().trim());
                Iterator<String> keys = catObj.keys();
                int idx = 0;
                while (keys.hasNext()) {
                    String assetKey = keys.next(); // e.g. "/adxcs/11889/maidata.txt"
                    JSONObject item = catObj.optJSONObject(assetKey);
                    if (item == null) continue;

                    String href = item.optString("href", ""); // "/charts/11889"
                    String chartId = href.replaceFirst("^/charts/", "").trim();
                    if (chartId.isEmpty()) {
                        Matcher m = Pattern.compile("/adxcs/([^/]+)/").matcher(assetKey);
                        chartId = m.find() ? m.group(1) : String.valueOf(idx + 1);
                    }

                    ChartEntry e = new ChartEntry();
                    e.source = "saop";
                    e.upstreamId = chartId;
                    int numericId = parseIntOr(chartId, -1);
                    e.levelId = (numericId > 0 && numericId < 300000)
                            ? (600000 + numericId)
                            : deterministicId("saop", chartId);
                    e.title = item.optString("title", "SAOP #" + chartId);
                    e.artist = item.optString("artist", "Unknown");
                    e.uploader = "ADX 谱面资源";
                    e.cabinet = item.optString("cabinet", "");
                    e.description = item.optString("version", "") + " | " + e.cabinet + " (#" + chartId + ")";
                    e.timestampMs = System.currentTimeMillis() - (idx * 10L);

                    JSONObject media = item.optJSONObject("media");
                    if (media != null) {
                        String cov = media.optString("cover_url", "");
                        if (cov.isEmpty()) cov = media.optString("cover_webp", "");
                        if (cov.startsWith("/")) cov = "https://adxdls.saop.cc" + cov;
                        e.coverUrl = cov;
                        e.fullCoverUrl = media.optString("cover_url", cov);
                    }

                    String[] lvSlots = new String[]{"", "", "", "", "", "", ""};
                    String firstDesigner = "SAOP";
                    StringBuilder desBlob = new StringBuilder();
                    JSONArray diffs = item.optJSONArray("difficulties");
                    if (diffs != null) {
                        for (int d = 0; d < diffs.length(); d++) {
                            JSONObject dj = diffs.optJSONObject(d);
                            if (dj == null) continue;
                            int slot = dj.optInt("slot", d + 1);
                            if (slot >= 1 && slot <= 7) {
                                lvSlots[slot - 1] = dj.optString("level", "").trim();
                            }
                            String des = dj.optString("designer", "").trim();
                            if (!des.isEmpty() && !"-".equals(des)) {
                                if ("SAOP".equals(firstDesigner)) firstDesigner = des;
                                desBlob.append(' ').append(des);
                            }
                        }
                    }
                    Collections.addAll(e.levels, lvSlots);
                    e.designer = firstDesigner;
                    e.tags.add("saop");
                    if (!item.optString("version", "").isEmpty()) e.tags.add(item.optString("version"));

                    String titleEn = item.optString("title_en", "");
                    String artistEn = item.optString("artist_en", "");
                    String romTitle = romajiMap.containsKey(chartId) ? romajiMap.get(chartId) : titleEn;
                    e.romajiTitle = (romTitle != null && !romTitle.isEmpty()) ? romTitle : titleEn;
                    String aliasStr = aliasExtras.containsKey(chartId) ? aliasExtras.get(chartId) : "";
                    e.aliasesText = aliasDisplay.containsKey(chartId) ? aliasDisplay.get(chartId) : "";
                    e.searchBlob = (chartId + " " + e.title + " " + titleEn + " " + e.artist + " "
                            + artistEn + " " + desBlob + " " + aliasStr).toLowerCase(Locale.ROOT);

                    CHART_CACHE.put(e.levelId, e);
                    entries.add(e);
                    idx++;
                }
                sSaopCatalog = entries;
                Log.i(TAG, "Loaded SAOP full catalog: " + entries.size() + " charts!");
            } catch (Throwable t) {
                Log.e(TAG, "SAOP catalog.json parse error", t);
            }
            return sSaopCatalog != null ? sSaopCatalog : Collections.<ChartEntry>emptyList();
        }
    }

    private static SearchPageResult searchSaopCatalog(String kw, int offset, int limit) {
        List<ChartEntry> all = ensureSaopCatalogLoaded();
        if (all.isEmpty()) {
            return new SearchPageResult(Collections.<ChartEntry>emptyList(), 0);
        }

        List<ChartEntry> matched;
        if (kw == null || kw.isEmpty()) {
            matched = all;
        } else {
            String[] terms = kw.toLowerCase(Locale.ROOT).split("\\s+");
            matched = new ArrayList<>();
            List<ChartEntry> exactIdMatches = new ArrayList<>();
            for (ChartEntry e : all) {
                if (e.upstreamId.equalsIgnoreCase(kw)) {
                    exactIdMatches.add(e);
                    continue;
                }
                boolean ok = true;
                for (String term : terms) {
                    if (!term.isEmpty() && !e.searchBlob.contains(term)) {
                        ok = false;
                        break;
                    }
                }
                if (ok) matched.add(e);
            }
            if (!exactIdMatches.isEmpty()) {
                exactIdMatches.addAll(matched);
                matched = exactIdMatches;
            }
        }

        if (sFilterOnlyWithPv) {
            ensureSaopSpecsLoaded();
        }
        matched = applyFiltersAndSort(matched);

        int total = matched.size();
        if (offset >= total) {
            return new SearchPageResult(Collections.<ChartEntry>emptyList(), total);
        }
        return new SearchPageResult(matched.subList(offset, Math.min(total, offset + limit)), total);
    }

    private static JSONObject ensureSaopSpecsLoaded() {
        if (sSaopSpecs != null) return sSaopSpecs;
        synchronized (SAOP_LOCK) {
            if (sSaopSpecs != null) return sSaopSpecs;
            Log.i(TAG, "Fetching SAOP download specs from https://adxdls.saop.cc/charts/specs.json ...");
            WebViewSessionEngine.FetchResult fr = WebViewSessionEngine.fetch(
                    WebViewSessionEngine.ORIGIN_SAOP, "https://adxdls.saop.cc/charts/specs.json", 25, true);
            if (!fr.challengeDetected && fr.status == 200 && fr.body.length > 50) {
                try {
                    JSONObject parsed = new JSONObject(fr.bodyAsUtf8().trim());
                    sSaopSpecs = parsed;
                    // Build reverse lookup by slug from files[].url ("/adxcs/<slug>/maidata.txt") as well as entry.id
                    Iterator<String> it = parsed.keys();
                    Pattern pSlug = Pattern.compile("/adxcs/([^/]+)/maidata\\.txt");
                    while (it.hasNext()) {
                        String entryId = it.next();
                        JSONObject sp = parsed.optJSONObject(entryId);
                        if (sp == null) continue;
                        SAOP_SPECS_BY_SLUG.put(entryId, sp);
                        JSONArray files = sp.optJSONArray("files");
                        if (files != null) {
                            for (int i = 0; i < files.length(); i++) {
                                JSONObject fo = files.optJSONObject(i);
                                if (fo == null) continue;
                                String u = fo.optString("url", "");
                                Matcher m = pSlug.matcher(u);
                                if (m.find()) {
                                    SAOP_SPECS_BY_SLUG.put(m.group(1), sp);
                                    break;
                                }
                            }
                        }
                    }
                    Log.i(TAG, "Loaded SAOP specs.json (" + parsed.length() + " specs, indexed " + SAOP_SPECS_BY_SLUG.size() + " keys)");
                } catch (Throwable t) {
                    Log.w(TAG, "SAOP specs.json parse error: " + t.getMessage());
                }
            }
            return sSaopSpecs;
        }
    }

    // =========================================================================
    // 3. ADXC Community (adxc.saop.cc) — Official Community REST API
    // =========================================================================
    private static SearchPageResult searchAdxcCommunity(String kw, int offset, int limit) {
        String cacheKey = kw.toLowerCase(Locale.ROOT);
        CachedMajPage cached = ADXC_CACHE.get(cacheKey);
        List<ChartEntry> list;
        if (cached != null && (System.currentTimeMillis() - cached.fetchedAtMs) < 60_000L) {
            list = cached.items;
        } else {
            list = new ArrayList<>();
            try {
                String[] candidateUrls = kw.isEmpty()
                        ? new String[]{
                            "https://adxc.saop.cc/api/v1/charts?page=1&limit=30",
                            "https://adxc.saop.cc/api/v1/charts",
                            "https://adxc.saop.cc/api/v1/discovery"
                        }
                        : new String[]{
                            "https://adxc.saop.cc/api/v1/charts?q=" + URLEncoder.encode(kw, "UTF-8") + "&limit=30",
                            "https://adxc.saop.cc/api/v1/search?q=" + URLEncoder.encode(kw, "UTF-8"),
                            "https://adxc.saop.cc/api/v1/search?type=charts&q=" + URLEncoder.encode(kw, "UTF-8")
                        };

                JSONArray items = new JSONArray();
                for (String url : candidateUrls) {
                    WebViewSessionEngine.FetchResult fr = WebViewSessionEngine.fetch(
                            WebViewSessionEngine.ORIGIN_ADXC, url, 18, true);
                    String rawBody = fr.bodyAsUtf8().trim();
                    Log.i(TAG, "ADXC probe " + url + " -> status=" + fr.status + " len=" + fr.body.length
                            + " head=" + (rawBody.length() > 1100 ? rawBody.substring(0, 1100) : rawBody));
                    if (fr.challengeDetected) break;
                    if (fr.status != 200 || rawBody.length() < 2) continue;
                    JSONArray extracted = null;
                    if (rawBody.startsWith("[")) {
                        extracted = new JSONArray(rawBody);
                    } else if (rawBody.startsWith("{")) {
                        extracted = extractAdxcChartsArray(new JSONObject(rawBody));
                    }
                    if (extracted != null && extracted.length() > 0) {
                        items = extracted;
                        break;
                    }
                }

                for (int i = 0; i < items.length(); i++) {
                    JSONObject ch = items.optJSONObject(i);
                    if (ch == null) continue;
                    String pubId = ch.optString("publicId", ch.optString("chartId", ch.optString("slug", ch.optString("id", "")))).trim();
                    if (pubId.isEmpty()) continue;

                    ChartEntry e = new ChartEntry();
                    e.source = "adxc";
                    e.upstreamId = pubId;
                    e.levelId = deterministicId("adxc", pubId);
                    e.title = ch.optString("title", ch.optString("name", "ADXC #" + pubId));
                    e.artist = ch.optString("artist", "Unknown");
                    JSONObject author = ch.optJSONObject("author");
                    if (author == null) author = ch.optJSONObject("uploader");
                    e.uploader = author != null
                            ? author.optString("name", author.optString("displayName", author.optString("username", "ADXC")))
                            : ch.optString("authorName", "ADXC");
                    e.designer = ch.optString("designer", e.uploader);
                    e.description = "[adxc.saop.cc] #" + pubId + " " + ch.optString("description", "");
                    e.timestampMs = System.currentTimeMillis() - (i * 1000L);
                    String cov = ch.optString("coverUrl", ch.optString("jacketUrl", ""));
                    JSONObject summary = ch.optJSONObject("summary");
                    if (cov.isEmpty() && summary != null) {
                        JSONObject covObj = summary.optJSONObject("cover");
                        if (covObj != null) {
                            cov = covObj.optString("url", covObj.optString("cdnUrl", covObj.optString("thumbUrl", "")));
                        }
                        if (cov.isEmpty()) cov = summary.optString("coverUrl", "");
                    }
                    if (cov.isEmpty()) {
                        String verId = ch.optString("versionId", "").trim();
                        if (!verId.isEmpty()) {
                            cov = "https://adxc.saop.cc/api/v1/charts/" + pubId + "/cover?v=" + verId;
                        } else {
                            cov = "https://adxc.saop.cc/api/v1/charts/" + pubId + "/cover";
                        }
                    } else if (cov.startsWith("/")) {
                        cov = "https://adxc.saop.cc" + cov;
                    }
                    e.coverUrl = cov;
                    e.fullCoverUrl = cov;

                    String[] lvSlots = new String[]{"", "", "", "", "", "", ""};
                    JSONArray diffs = ch.optJSONArray("difficulties");
                    if (diffs == null && summary != null) {
                        diffs = summary.optJSONArray("difficulties");
                    }
                    if (diffs != null) {
                        for (int d = 0; d < diffs.length(); d++) {
                            JSONObject dj = diffs.optJSONObject(d);
                            if (dj == null) continue;
                            int slot = dj.optInt("difficulty", dj.optInt("slot", d + 1));
                            if (slot >= 1 && slot <= 7) {
                                lvSlots[slot - 1] = dj.optString("level", dj.optString("value", "")).trim();
                            }
                            String des = dj.optString("designer", "").trim();
                            if (!des.isEmpty()) e.designer = des;
                        }
                    }
                    Collections.addAll(e.levels, lvSlots);
                    e.tags.add("adxc");
                    CHART_CACHE.put(e.levelId, e);
                    list.add(e);
                }
                if (!list.isEmpty()) {
                    ADXC_CACHE.put(cacheKey, new CachedMajPage(list));
                }
                Log.i(TAG, "ADXC fetched kw='" + kw + "' -> " + list.size() + " charts");
            } catch (Throwable t) {
                Log.e(TAG, "searchAdxcCommunity error", t);
            }
        }

        List<ChartEntry> filtered = applyFiltersAndSort(list);
        int total = filtered.size();
        if (offset >= total) return new SearchPageResult(Collections.<ChartEntry>emptyList(), total);
        return new SearchPageResult(filtered.subList(offset, Math.min(total, offset + limit)), total);
    }

    private static boolean isAdxcChartObject(JSONObject o) {
        if (o == null) return false;
        return o.has("publicId") || o.has("difficulties") || o.has("summary")
                || o.has("chartId") || o.has("artist") || o.has("bpm");
    }

    private static JSONArray extractAdxcChartsArray(JSONObject root) {
        String[] directKeys = {"charts", "latestCharts", "recentCharts", "trendingCharts", "items", "data", "results"};
        for (String dk : directKeys) {
            Object v = root.opt(dk);
            if (v instanceof JSONArray) {
                JSONArray arr = (JSONArray) v;
                if (arr.length() > 0 && isAdxcChartObject(arr.optJSONObject(0))) return arr;
            } else if (v instanceof JSONObject) {
                JSONObject sub = (JSONObject) v;
                for (String sk : new String[]{"items", "charts", "list", "rows", "data"}) {
                    JSONArray arr = sub.optJSONArray(sk);
                    if (arr != null && arr.length() > 0 && isAdxcChartObject(arr.optJSONObject(0))) return arr;
                }
            }
        }
        // Fallback: scan any nested array whose elements look like real chart objects (never playlists/packs!)
        Iterator<String> it = root.keys();
        while (it.hasNext()) {
            String k = it.next();
            Object v = root.opt(k);
            if (v instanceof JSONArray && ((JSONArray) v).length() > 0) {
                if (isAdxcChartObject(((JSONArray) v).optJSONObject(0))) return (JSONArray) v;
            } else if (v instanceof JSONObject) {
                JSONObject sub = (JSONObject) v;
                Iterator<String> it2 = sub.keys();
                while (it2.hasNext()) {
                    Object v2 = sub.opt(it2.next());
                    if (v2 instanceof JSONArray && ((JSONArray) v2).length() > 0) {
                        if (isAdxcChartObject(((JSONArray) v2).optJSONObject(0))) return (JSONArray) v2;
                    }
                }
            }
        }
        return new JSONArray();
    }

    // =========================================================================
    // Chart Detail Dialog Helpers (Rich Metadata, Clean Folder Names, Collections)
    // =========================================================================
    public static String collectionNameForSource(String source) {
        if ("saop".equals(source)) return "SAOP 谱库";
        if ("adxc".equals(source)) return "ADXC 社区";
        return "Majdata.net";
    }

    public static String sourceDisplayName(String source) {
        if ("saop".equals(source)) return "SAOP 官谱归档 (adxdls.saop.cc)";
        if ("adxc".equals(source)) return "ADXC 社区 (adxc.saop.cc)";
        return "Majdata.net";
    }

    /**
     * Produces a strictly ASCII-safe [A-Za-z0-9_-] folder segment.
     * Unity's ImageLoader (bg.png/jpg) & Android VideoPlayer (pv.mp4) fail to resolve
     * local file:// URLs containing unescaped CJK/Japanese/space/special characters.
     */
    private static String sanitizeAsciiFolderPart(String s, int maxLen) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        boolean prevUnderscore = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-') {
                sb.append(c);
                prevUnderscore = false;
            } else if (!prevUnderscore && sb.length() > 0) {
                sb.append('_');
                prevUnderscore = true;
            }
            if (sb.length() >= maxLen) break;
        }
        String res = sb.toString();
        while (res.endsWith("_") || res.endsWith("-")) {
            res = res.substring(0, res.length() - 1);
        }
        return res;
    }

    public static String buildCleanFolderName(ChartEntry e) {
        String prefix;
        String shortId;
        if ("saop".equals(e.source)) {
            prefix = "SAOP";
            shortId = sanitizeAsciiFolderPart(e.upstreamId, 16);
        } else if ("adxc".equals(e.source)) {
            prefix = "ADXC";
            shortId = sanitizeAsciiFolderPart(e.upstreamId, 16);
        } else {
            prefix = "Majdata";
            String rawId = e.upstreamId != null ? e.upstreamId.replace("-", "") : String.valueOf(e.levelId);
            shortId = sanitizeAsciiFolderPart(rawId.length() > 8 ? rawId.substring(0, 8) : rawId, 12);
        }
        if (shortId.isEmpty()) shortId = String.valueOf(e.levelId);
        String safeTitle = sanitizeAsciiFolderPart(e.title, 32);
        if (safeTitle.isEmpty() && e.romajiTitle != null) {
            safeTitle = sanitizeAsciiFolderPart(e.romajiTitle, 32);
        }
        return safeTitle.isEmpty() ? (prefix + "_" + shortId) : (prefix + "_" + shortId + "_" + safeTitle);
    }

    public static ChartDetailInfo getChartDetailInfo(int levelId) {
        ChartEntry e = CHART_CACHE.get(levelId);
        if (e == null) return null;
        ChartDetailInfo info = new ChartDetailInfo();
        info.levelId = e.levelId;
        info.source = e.source;
        info.sourceDisplay = sourceDisplayName(e.source);
        info.upstreamId = e.upstreamId;
        info.title = e.title;
        info.artist = e.artist;
        info.designer = e.designer;
        info.uploader = e.uploader;
        info.description = e.description;
        info.aliases = e.aliasesText != null ? e.aliasesText : "";
        info.collectionName = collectionNameForSource(e.source);
        info.folderName = buildCleanFolderName(e);
        info.levels = new ArrayList<>(e.levels);
        info.tags = new ArrayList<>(e.tags);
        return info;
    }

    public static byte[] fetchCoverForLevel(int levelId, boolean fullRes) {
        ChartEntry e = CHART_CACHE.get(levelId);
        return fetchCoverBytes(e, fullRes);
    }

    private static String fmtBytes(long b) {
        if (b <= 0) return "";
        if (b >= 1024L * 1024L) return String.format(Locale.US, "%.2f MB", b / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.1f KB", b / 1024.0);
    }

    public static String fetchExtendedMetadataText(int levelId) {
        ChartEntry e = CHART_CACHE.get(levelId);
        if (e == null) return "";
        StringBuilder sb = new StringBuilder();
        try {
            if ("majdata".equals(e.source)) {
                String url = "https://majdata.net/api3/api/maichart/" + e.upstreamId + "/summary";
                WebViewSessionEngine.FetchResult fr = WebViewSessionEngine.fetch(
                        WebViewSessionEngine.ORIGIN_MAJDATA, url, 12, false);
                if (!fr.challengeDetected && fr.status == 200 && fr.body.length > 5) {
                    JSONObject o = new JSONObject(fr.bodyAsUtf8().trim());
                    sb.append("【Majdata.net 实时详情】\n");
                    if (o.has("timestamp")) sb.append("上传时间：").append(o.optString("timestamp", "")).append("\n");
                    if (o.has("hash")) sb.append("谱面校验 Hash：").append(o.optString("hash", "")).append("\n");
                    JSONArray likes = o.optJSONArray("likes");
                    JSONArray comments = o.optJSONArray("comments");
                    int likeCnt = likes != null ? likes.length() : o.optInt("likeCount", 0);
                    int commentCnt = comments != null ? comments.length() : o.optInt("commentCount", 0);
                    sb.append("点赞数：").append(likeCnt).append("    评论数：").append(commentCnt);
                    if (o.has("plays")) sb.append("    游玩次数：").append(o.optInt("plays", 0));
                    if (comments != null && comments.length() > 0) {
                        sb.append("\n\n【最新评论】");
                        int maxC = Math.min(3, comments.length());
                        for (int i = 0; i < maxC; i++) {
                            JSONObject c = comments.optJSONObject(i);
                            if (c == null) continue;
                            String sender = c.optString("sender", "Player");
                            String content = c.optString("content", "").trim();
                            if (!content.isEmpty()) {
                                sb.append("\n• ").append(sender).append("：").append(content);
                            }
                        }
                    }
                } else {
                    sb.append("【Majdata.net 远端链接】https://majdata.net/song?id=").append(e.upstreamId);
                }
            } else if ("saop".equals(e.source)) {
                JSONObject specs = ensureSaopSpecsLoaded();
                JSONObject spec = SAOP_SPECS_BY_SLUG.get(e.upstreamId);
                if (spec == null && specs != null) {
                    String mappedId = SAOP_SLUG_TO_ID.get(e.upstreamId);
                    if (mappedId != null) spec = specs.optJSONObject(mappedId);
                    if (spec == null) spec = specs.optJSONObject(e.upstreamId);
                }
                sb.append("【SAOP 谱面资源包详情】\n");
                sb.append("页面链接：https://adxdls.saop.cc/charts/").append(e.upstreamId).append("\n");
                if (spec != null && spec.optJSONArray("files") != null) {
                    JSONArray files = spec.optJSONArray("files");
                    boolean hasPv = false;
                    sb.append("包含文件 (").append(files.length()).append(" 个)：");
                    for (int i = 0; i < files.length(); i++) {
                        JSONObject fo = files.optJSONObject(i);
                        if (fo == null) continue;
                        String fn = fo.optString("name", fo.optString("path", ""));
                        long bytes = fo.optLong("bytes", fo.optLong("size", 0L));
                        if (fn.toLowerCase(Locale.ROOT).endsWith(".mp4")) hasPv = true;
                        sb.append("\n  • ").append(fn);
                        if (bytes > 0) sb.append("  (").append(fmtBytes(bytes)).append(")");
                    }
                    sb.append("\nPV/BGA 视频支持：").append(hasPv ? "✓ 有 (可勾选包含 PV 下载)" : "无");
                } else {
                    sb.append("资源清单将在下载时自动解析。");
                }
            } else if ("adxc".equals(e.source)) {
                sb.append("【ADXC 社区谱面】\n");
                sb.append("页面链接：https://adxc.saop.cc/charts/").append(e.upstreamId);
            }
        } catch (Throwable t) {
            Log.w(TAG, "fetchExtendedMetadataText note: " + t.getMessage());
        }
        return sb.toString();
    }

    private static void writeFileBytes(File f, byte[] data) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
        }
    }

    private static String decodeMaidataText(byte[] raw) {
        if (raw == null || raw.length == 0) return "";
        if (raw.length >= 2) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            if (b0 == 0xFF && b1 == 0xFE) {
                return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE);
            }
            if (b0 == 0xFE && b1 == 0xFF) {
                return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16BE);
            }
        }
        String s = new String(raw, StandardCharsets.UTF_8);
        if (s.startsWith("\uFEFF")) s = s.substring(1);
        return s;
    }

    private static boolean looksLikeHtmlOrError(byte[] raw) {
        if (raw == null || raw.length == 0) return true;
        int n = Math.min(raw.length, 512);
        String head = new String(raw, 0, n, StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT);
        return head.startsWith("<!doctype html") || head.startsWith("<html")
                || head.contains("<title>just a moment") || head.contains("cf-turnstile")
                || head.contains("challenge-platform");
    }

    private static boolean isValidMaidataBytes(byte[] raw) {
        if (raw == null || raw.length < 16 || looksLikeHtmlOrError(raw)) return false;
        String txt = decodeMaidataText(raw).toLowerCase(Locale.ROOT);
        return txt.contains("&inote_");
    }

    private static String sanitizeSimaiNoteLine(String line) {
        if (line == null || line.isEmpty()) return "";
        // 1. Strip MajdataEdit inline bookmark/comments starting with "||" (e.g. "\t\t||这是一个标记|")
        //    AstroDX's strict SimaiSharp.SimaiDeserializer throws UndefinedNotationException on "||"!
        int cmt = line.indexOf("||");
        if (cmt >= 0) {
            line = line.substring(0, cmt);
        }
        // 2. Strip MajdataPlay hi-speed tags like "<HS*1.5>" or "<HS*0.5>" unsupported by SimaiSharp
        if (line.indexOf("<HS") >= 0 || line.indexOf("<hs") >= 0) {
            line = line.replaceAll("(?i)<HS\\*[^>]*>", "");
        }
        // 3. Strip tabs/control chars/zero-width chars (AstroDX SimaiSharp throws UndefinedNotationException on '\t'!)
        //    and normalize accidental fullwidth punctuation inside note blocks.
        if (line.length() > 0) {
            StringBuilder sb = new StringBuilder(line.length());
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                if (c < 0x20 || c == '\u007F' || c == '\uFEFF' || c == '\u200B' || c == '\u200C' || c == '\u200D') {
                    continue; // drop '\t', CR, control & zero-width chars
                }
                if (c == '\u00A0' || c == '\u3000') {
                    sb.append(' ');
                    continue;
                }
                switch (c) {
                    case '，': sb.append(','); break;
                    case '（': sb.append('('); break;
                    case '）': sb.append(')'); break;
                    case '｛': sb.append('{'); break;
                    case '｝': sb.append('}'); break;
                    case '［': sb.append('['); break;
                    case '］': sb.append(']'); break;
                    case '：': sb.append(':'); break;
                    case '／': sb.append('/'); break;
                    default: sb.append(c); break;
                }
            }
            line = sb.toString().trim();
        }
        return line;
    }

    /**
     * Cleans MajdataEdit/MajdataPlay syntax extensions so AstroDX's strict SimaiSharp parser loads
     * every chart cleanly without UndefinedNotationException or LevelTitleMissingError.
     */
    private static byte[] cleanMaidataBytes(byte[] raw, ChartEntry fallbackMeta) {
        String mai = decodeMaidataText(raw).replace("\r\n", "\n").replace("\r", "\n");
        String[] lines = mai.split("\n", -1);
        boolean hasTitle = false;
        boolean hasArtist = false;
        boolean inNoteBlock = false;
        StringBuilder out = new StringBuilder(mai.length() + 128);

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.startsWith("&")) {
                String lower = trimmed.toLowerCase(Locale.ROOT);
                if (lower.startsWith("&title=") && trimmed.length() > 7) {
                    hasTitle = true;
                } else if (lower.startsWith("&artist=") && trimmed.length() > 8) {
                    hasArtist = true;
                }
                if (lower.startsWith("&inote_")) {
                    inNoteBlock = true;
                    int eq = line.indexOf('=');
                    if (eq >= 0) {
                        String keyPart = line.substring(0, eq + 1);
                        String valPart = sanitizeSimaiNoteLine(line.substring(eq + 1));
                        line = keyPart + valPart;
                    }
                } else {
                    inNoteBlock = false;
                }
            } else if (inNoteBlock) {
                line = sanitizeSimaiNoteLine(line);
            }
            if (i > 0) out.append('\n');
            out.append(line);
        }

        StringBuilder prefix = new StringBuilder();
        if (!hasTitle && fallbackMeta != null && fallbackMeta.title != null && !fallbackMeta.title.trim().isEmpty()) {
            prefix.append("&title=").append(fallbackMeta.title.replace("\r", "").replace("\n", " ").trim()).append('\n');
        }
        if (!hasArtist && fallbackMeta != null && fallbackMeta.artist != null && !fallbackMeta.artist.trim().isEmpty()) {
            prefix.append("&artist=").append(fallbackMeta.artist.replace("\r", "").replace("\n", " ").trim()).append('\n');
        }
        String finalTxt = prefix.length() > 0 ? (prefix.toString() + out.toString()) : out.toString();
        return finalTxt.getBytes(StandardCharsets.UTF_8);
    }

    private static String detectTrackExt(byte[] trackBytes) {
        if (trackBytes != null && trackBytes.length >= 4) {
            if (trackBytes[0] == 'O' && trackBytes[1] == 'g' && trackBytes[2] == 'g' && trackBytes[3] == 'S') {
                // Distinguish .opus inside Ogg container if OpusHead is present in first 64 bytes
                int scanLen = Math.min(trackBytes.length, 64);
                String h = new String(trackBytes, 0, scanLen, StandardCharsets.ISO_8859_1);
                if (h.contains("OpusHead")) return ".opus";
                return ".ogg";
            }
            if (trackBytes[0] == 'R' && trackBytes[1] == 'I' && trackBytes[2] == 'F' && trackBytes[3] == 'F') return ".wav";
            if (trackBytes[0] == 'f' && trackBytes[1] == 'L' && trackBytes[2] == 'a' && trackBytes[3] == 'C') return ".flac";
        }
        return ".mp3";
    }

    private static boolean isValidAudioBytes(byte[] trackBytes) {
        if (trackBytes == null || trackBytes.length < 1024 || looksLikeHtmlOrError(trackBytes)) return false;
        // Reject plain JSON error bodies accidentally returned as HTTP 200
        if (trackBytes[0] == '{' || trackBytes[0] == '[') return false;
        return true;
    }

    private static String fmtSpeed(double bps) {
        if (bps <= 0) return "";
        if (bps >= 1024.0 * 1024.0) return String.format(Locale.US, " · %.2f MB/s", bps / (1024.0 * 1024.0));
        return String.format(Locale.US, " · %.0f KB/s", bps / 1024.0);
    }

    private static WebViewSessionEngine.ByteProgressListener makeRangeProgress(
            final ProgressCallback cb, final int pctStart, final int pctEnd, final String stageLabel) {
        return new WebViewSessionEngine.ByteProgressListener() {
            @Override
            public void onBytes(long done, long total, double bps) {
                if (cb == null) return;
                int pct;
                String msg;
                if (total > 0) {
                    double frac = Math.min(1.0, Math.max(0.0, (double) done / (double) total));
                    pct = pctStart + (int) Math.round((pctEnd - pctStart) * frac);
                    msg = stageLabel + " (" + fmtBytes(done) + " / " + fmtBytes(total) + fmtSpeed(bps) + ")";
                } else {
                    // Smooth asymptotic advance when server omits Content-Length so bar never appears frozen
                    double frac = 1.0 - Math.exp(-done / (3.0 * 1024.0 * 1024.0));
                    pct = pctStart + (int) Math.round((pctEnd - pctStart) * frac);
                    msg = stageLabel + " (已下载 " + fmtBytes(done) + fmtSpeed(bps) + ")";
                }
                cb.onProgress(Math.min(pctEnd, Math.max(pctStart, pct)), msg);
            }
        };
    }

    private static byte[] fetchAdxcAssetWithProgress(
            String url, int timeoutSec, WebViewSessionEngine.ByteProgressListener pl) {
        WebViewSessionEngine.FetchResult fr = WebViewSessionEngine.fetchBinaryWithProgress(
                WebViewSessionEngine.ORIGIN_ADXC, url, timeoutSec, false, pl);
        if (fr.status == 200 && fr.body.length > 0 && !fr.challengeDetected) {
            return fr.body;
        }
        if (url.contains("astrodx-charts.saop.cc")) {
            String mirror = url.replace("astrodx-charts.saop.cc", "astrodx-charts-b2.saop.cc");
            WebViewSessionEngine.FetchResult fr2 = WebViewSessionEngine.fetchBinaryWithProgress(
                    WebViewSessionEngine.ORIGIN_ADXC, mirror, timeoutSec, false, pl);
            if (fr2.status == 200 && fr2.body.length > 0 && !fr2.challengeDetected) {
                return fr2.body;
            }
        }
        return null;
    }

    private static byte[] fetchSaopAssetWithMirrorProgress(
            String url, int timeoutSec, WebViewSessionEngine.ByteProgressListener pl) {
        WebViewSessionEngine.FetchResult fr = WebViewSessionEngine.fetchBinaryWithProgress(
                WebViewSessionEngine.ORIGIN_SAOP, url, timeoutSec, false, pl);
        if (fr.status == 200 && fr.body.length > 0 && !fr.challengeDetected) {
            return fr.body;
        }
        if (url.contains("astrodx-charts.saop.cc")) {
            String mirror = url.replace("astrodx-charts.saop.cc", "astrodx-charts-b2.saop.cc");
            WebViewSessionEngine.FetchResult fr2 = WebViewSessionEngine.fetchBinaryWithProgress(
                    WebViewSessionEngine.ORIGIN_SAOP, mirror, timeoutSec, false, pl);
            if (fr2.status == 200 && fr2.body.length > 0 && !fr2.challengeDetected) {
                return fr2.body;
            }
        }
        return null;
    }

    public static boolean downloadChartFilesToDir(int levelId, File destDir, boolean withVideo, ProgressCallback cb) {
        ChartEntry e = CHART_CACHE.get(levelId);
        if (e == null) return false;
        try {
            if (!destDir.exists()) destDir.mkdirs();

            if ("majdata".equals(e.source)) {
                String base = "https://majdata.net/api3/api/maichart/" + e.upstreamId;
                if (cb != null) cb.onProgress(5, "正在下载 Majdata 谱面 (maidata.txt)...");
                WebViewSessionEngine.FetchResult chartRes = WebViewSessionEngine.fetchBinaryWithProgress(
                        WebViewSessionEngine.ORIGIN_MAJDATA, base + "/chart", 25, true,
                        makeRangeProgress(cb, 5, 16, "正在下载 Majdata 谱面"));
                if (chartRes.challengeDetected || chartRes.status != 200 || !isValidMaidataBytes(chartRes.body)) return false;
                writeFileBytes(new File(destDir, "maidata.txt"), cleanMaidataBytes(chartRes.body, e));

                int trackEnd = withVideo ? 60 : 80;
                if (cb != null) cb.onProgress(18, "正在连接音频服务器 (track)...");
                WebViewSessionEngine.FetchResult trackRes = WebViewSessionEngine.fetchBinaryWithProgress(
                        WebViewSessionEngine.ORIGIN_MAJDATA, base + "/track", 90, false,
                        makeRangeProgress(cb, 18, trackEnd, "正在下载 Majdata 音频"));
                if (trackRes.status != 200 || !isValidAudioBytes(trackRes.body)) return false;
                writeFileBytes(new File(destDir, "track" + detectTrackExt(trackRes.body)), trackRes.body);

                if (cb != null) cb.onProgress(trackEnd + 2, "正在下载高清曲绘 (bg)...");
                byte[] coverBytes = fetchCoverBytes(e, true);
                if (coverBytes != null && coverBytes.length > 0) {
                    String covExt = detectImageMime(coverBytes).equals("image/png") ? ".png" : ".jpg";
                    writeFileBytes(new File(destDir, "bg" + covExt), coverBytes);
                }

                if (withVideo) {
                    if (cb != null) cb.onProgress(68, "正在下载 PV 视频 (pv.mp4)...");
                    WebViewSessionEngine.FetchResult pvRes = WebViewSessionEngine.fetchBinaryWithProgress(
                            WebViewSessionEngine.ORIGIN_MAJDATA, base + "/video", 120, false,
                            makeRangeProgress(cb, 68, 90, "正在下载 PV 视频"));
                    if (pvRes.status == 200 && pvRes.body.length > 4096 && !pvRes.challengeDetected) {
                        writeFileBytes(new File(destDir, "pv.mp4"), pvRes.body);
                    }
                }
                return true;
            }

            if ("saop".equals(e.source)) {
                if (cb != null) cb.onProgress(6, "正在解析 SAOP 资源清单...");
                JSONObject specs = ensureSaopSpecsLoaded();
                JSONObject spec = SAOP_SPECS_BY_SLUG.get(e.upstreamId);
                if (spec == null && specs != null) {
                    String mappedId = SAOP_SLUG_TO_ID.get(e.upstreamId);
                    if (mappedId != null) spec = specs.optJSONObject(mappedId);
                    if (spec == null) spec = specs.optJSONObject(e.upstreamId);
                }

                byte[] maidataBytes = null;
                byte[] trackBytes = null;
                byte[] coverBytes = null;
                byte[] pvBytes = null;
                int trackEnd = withVideo ? 58 : 78;

                if (spec != null && spec.optJSONArray("files") != null) {
                    JSONArray files = spec.optJSONArray("files");
                    for (int i = 0; i < files.length(); i++) {
                        JSONObject fobj = files.optJSONObject(i);
                        if (fobj == null) continue;
                        String fname = fobj.optString("name", fobj.optString("path", "")).toLowerCase(Locale.ROOT);
                        String furl = fobj.optString("url", "");
                        if (furl.startsWith("/")) furl = "https://adxdls.saop.cc" + furl;
                        if (furl.isEmpty()) continue;

                        if (fname.endsWith("maidata.txt") && maidataBytes == null) {
                            if (cb != null) cb.onProgress(12, "正在下载 SAOP 谱面 (maidata.txt)...");
                            maidataBytes = fetchSaopAssetWithMirrorProgress(
                                    furl, 25, makeRangeProgress(cb, 12, 20, "正在下载 SAOP 谱面"));
                        } else if ((fname.endsWith("track.mp3") || fname.endsWith("track.ogg") || fname.endsWith("track.wav"))
                                && trackBytes == null) {
                            if (cb != null) cb.onProgress(22, "正在下载 SAOP 音频 (" + fname + ")...");
                            trackBytes = fetchSaopAssetWithMirrorProgress(
                                    furl, 90, makeRangeProgress(cb, 22, trackEnd, "正在下载 SAOP 音频"));
                        } else if ((fname.endsWith("bg.png") || fname.endsWith("bg.jpg") || fname.endsWith("bg.jpeg"))
                                && coverBytes == null) {
                            if (cb != null) cb.onProgress(trackEnd + 2, "正在下载 SAOP 曲绘 (" + fname + ")...");
                            coverBytes = fetchSaopAssetWithMirrorProgress(
                                    furl, 25, makeRangeProgress(cb, trackEnd + 2, trackEnd + 10, "正在下载 SAOP 曲绘"));
                        } else if (withVideo && fname.endsWith("pv.mp4") && pvBytes == null) {
                            if (cb != null) cb.onProgress(70, "正在下载 SAOP PV 视频 (pv.mp4)...");
                            pvBytes = fetchSaopAssetWithMirrorProgress(
                                    furl, 150, makeRangeProgress(cb, 70, 90, "正在下载 SAOP PV 视频"));
                        }
                    }
                }
                if (maidataBytes == null) {
                    maidataBytes = fetchSaopAssetWithMirrorProgress(
                            "https://adxdls.saop.cc/adxcs/" + e.upstreamId + "/maidata.txt", 25, null);
                }
                if (coverBytes == null) {
                    coverBytes = fetchCoverBytes(e, true);
                }
                if (!isValidMaidataBytes(maidataBytes) || !isValidAudioBytes(trackBytes)) {
                    return false;
                }
                writeFileBytes(new File(destDir, "maidata.txt"), cleanMaidataBytes(maidataBytes, e));
                writeFileBytes(new File(destDir, "track" + detectTrackExt(trackBytes)), trackBytes);
                if (coverBytes != null && coverBytes.length > 0) {
                    String covExt = detectImageMime(coverBytes).equals("image/png") ? ".png" : ".jpg";
                    writeFileBytes(new File(destDir, "bg" + covExt), coverBytes);
                }
                if (pvBytes != null && pvBytes.length > 4096) {
                    writeFileBytes(new File(destDir, "pv.mp4"), pvBytes);
                }
                return true;
            }

            if ("adxc".equals(e.source)) {
                if (cb != null) cb.onProgress(10, "正在请求 ADXC 下载计划...");
                String dlUrl = "";
                JSONArray planFiles = null;
                String body = "{\"publicIds\":[\"" + e.upstreamId + "\"]}";
                WebViewSessionEngine.FetchResult planRes = WebViewSessionEngine.postJson(
                        WebViewSessionEngine.ORIGIN_ADXC, "https://adxc.saop.cc/api/v1/download-plans", body, 20, true);
                String planTxt = planRes.bodyAsUtf8().trim();
                Log.i(TAG, "ADXC download-plans(" + e.upstreamId + ") status=" + planRes.status
                        + " body=" + (planTxt.length() > 1400 ? planTxt.substring(0, 1400) : planTxt));
                if (planRes.status == 200 && planTxt.startsWith("{")) {
                    JSONObject planJson = new JSONObject(planTxt);
                    JSONArray items = planJson.optJSONArray("items");
                    if (items == null) items = planJson.optJSONArray("plans");
                    if (items != null && items.length() > 0) {
                        JSONObject item = items.optJSONObject(0);
                        if (item != null) {
                            planFiles = item.optJSONArray("files");
                            dlUrl = item.optString("cdnUrl", item.optString("downloadUrl",
                                    item.optString("archiveUrl", item.optString("url", ""))));
                        }
                    }
                    if (dlUrl.isEmpty()) {
                        dlUrl = planJson.optString("cdnUrl", planJson.optString("downloadUrl", planJson.optString("url", "")));
                    }
                }

                // Prefer direct per-file download from download-plans items[0].files[] (matches ADXC v1 CDN layout!)
                if (planFiles != null && planFiles.length() > 0) {
                    byte[] maidataBytes = null;
                    byte[] trackBytes = null;
                    byte[] coverBytes = null;
                    byte[] pvBytes = null;
                    int trackEnd = withVideo ? 60 : 80;
                    for (int i = 0; i < planFiles.length(); i++) {
                        JSONObject fo = planFiles.optJSONObject(i);
                        if (fo == null) continue;
                        String fpath = fo.optString("name", fo.optString("path", "")).toLowerCase(Locale.ROOT);
                        String furl = fo.optString("cdnUrl", fo.optString("url", fo.optString("downloadUrl", "")));
                        if (furl.startsWith("/")) furl = "https://adxc.saop.cc" + furl;
                        if (furl.isEmpty()) continue;

                        if (fpath.endsWith("maidata.txt") && maidataBytes == null) {
                            if (cb != null) cb.onProgress(14, "正在下载 ADXC 谱面 (maidata.txt)...");
                            maidataBytes = fetchAdxcAssetWithProgress(furl, 25, makeRangeProgress(cb, 14, 22, "正在下载 ADXC 谱面"));
                        } else if ((fpath.endsWith(".mp3") || fpath.endsWith(".ogg") || fpath.endsWith(".wav")
                                || fpath.endsWith(".flac") || fpath.endsWith(".opus")) && trackBytes == null) {
                            if (cb != null) cb.onProgress(24, "正在下载 ADXC 音频...");
                            trackBytes = fetchAdxcAssetWithProgress(furl, 90, makeRangeProgress(cb, 24, trackEnd, "正在下载 ADXC 音频"));
                        } else if ((fpath.endsWith(".png") || fpath.endsWith(".jpg") || fpath.endsWith(".jpeg")) && coverBytes == null) {
                            if (cb != null) cb.onProgress(trackEnd + 2, "正在下载 ADXC 曲绘...");
                            coverBytes = fetchAdxcAssetWithProgress(furl, 25, makeRangeProgress(cb, trackEnd + 2, trackEnd + 10, "正在下载 ADXC 曲绘"));
                        } else if (withVideo && fpath.endsWith(".mp4") && pvBytes == null) {
                            if (cb != null) cb.onProgress(70, "正在下载 ADXC PV 视频...");
                            pvBytes = fetchAdxcAssetWithProgress(furl, 150, makeRangeProgress(cb, 70, 90, "正在下载 ADXC PV 视频"));
                        }
                    }
                    if (isValidMaidataBytes(maidataBytes) && isValidAudioBytes(trackBytes)) {
                        writeFileBytes(new File(destDir, "maidata.txt"), cleanMaidataBytes(maidataBytes, e));
                        writeFileBytes(new File(destDir, "track" + detectTrackExt(trackBytes)), trackBytes);
                        if (coverBytes != null && coverBytes.length > 64) {
                            String covExt = detectImageMime(coverBytes).equals("image/png") ? ".png" : ".jpg";
                            writeFileBytes(new File(destDir, "bg" + covExt), coverBytes);
                        }
                        if (pvBytes != null && pvBytes.length > 4096) {
                            writeFileBytes(new File(destDir, "pv.mp4"), pvBytes);
                        }
                        return true;
                    }
                }

                if (dlUrl.isEmpty()) {
                    dlUrl = "https://adxc.saop.cc/api/v1/charts/" + e.upstreamId + "/download";
                }
                if (dlUrl.startsWith("/")) dlUrl = "https://adxc.saop.cc" + dlUrl;

                if (cb != null) cb.onProgress(16, "正在下载 ADXC 谱面包...");
                WebViewSessionEngine.FetchResult rawZip = WebViewSessionEngine.fetchBinaryWithProgress(
                        WebViewSessionEngine.ORIGIN_ADXC, dlUrl, 90, false,
                        makeRangeProgress(cb, 16, 82, "正在下载 ADXC 谱面包"));
                Log.i(TAG, "ADXC archive download(" + dlUrl + ") status=" + rawZip.status + " len=" + rawZip.body.length
                        + " body=" + (rawZip.body.length < 300 ? rawZip.bodyAsUtf8() : "<bin>"));
                if (rawZip.status != 200 || rawZip.body.length <= 64) return false;

                if (cb != null) cb.onProgress(84, "正在解压谱面文件...");
                try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(rawZip.body))) {
                    ZipEntry ze;
                    byte[] buf = new byte[16384];
                    while ((ze = zis.getNextEntry()) != null) {
                        if (ze.isDirectory()) continue;
                        String baseName = new File(ze.getName()).getName();
                        if (baseName.isEmpty() || baseName.startsWith(".")) continue;
                        if (!withVideo && baseName.toLowerCase(Locale.ROOT).endsWith(".mp4")) continue;
                        File outF = new File(destDir, baseName);
                        try (FileOutputStream fos = new FileOutputStream(outF)) {
                            int n;
                            while ((n = zis.read(buf)) > 0) fos.write(buf, 0, n);
                        }
                    }
                }
                File adxcMai = new File(destDir, "maidata.txt");
                if (adxcMai.isFile()) {
                    byte[] rawMai = readAllBytes(adxcMai);
                    if (isValidMaidataBytes(rawMai)) {
                        writeFileBytes(adxcMai, cleanMaidataBytes(rawMai, e));
                        return true;
                    }
                }
                return false;
            }
        } catch (Throwable t) {
            Log.e(TAG, "downloadChartFilesToDir error", t);
        }
        return false;
    }

    // =========================================================================
    // Covers & Live ZIP Downloads
    // =========================================================================
    private static byte[] fetchCoverBytes(ChartEntry e, boolean fullRes) {
        if (e == null) return makeFallbackPng("AstroDX", "Space");
        File cacheFile = getJacketCacheFile(e.levelId, fullRes);
        if (cacheFile != null && cacheFile.isFile() && cacheFile.length() > 100) {
            try {
                return readAllBytes(cacheFile);
            } catch (IOException ignored) {
            }
        }
        String url = (fullRes && e.fullCoverUrl != null && !e.fullCoverUrl.isEmpty()) ? e.fullCoverUrl : e.coverUrl;
        if (url != null && !url.isEmpty()) {
            String origin = "saop".equals(e.source) ? WebViewSessionEngine.ORIGIN_SAOP
                    : ("adxc".equals(e.source) ? WebViewSessionEngine.ORIGIN_ADXC : WebViewSessionEngine.ORIGIN_MAJDATA);
            WebViewSessionEngine.FetchResult fr = WebViewSessionEngine.fetch(origin, url, 12, false);
            if (fr.status == 200 && fr.body.length > 100 && !fr.challengeDetected) {
                if (cacheFile != null) {
                    try (FileOutputStream fos = new FileOutputStream(cacheFile)) {
                        fos.write(fr.body);
                    } catch (IOException ignored) {
                    }
                }
                return fr.body;
            }
        }
        return makeFallbackPng(e.title, e.artist);
    }

    private static byte[] buildChartZipViaWebView(ChartEntry e, boolean withVideo) {
        try {
            if ("majdata".equals(e.source)) {
                String base = "https://majdata.net/api3/api/maichart/" + e.upstreamId;
                WebViewSessionEngine.FetchResult chartRes = WebViewSessionEngine.fetch(
                        WebViewSessionEngine.ORIGIN_MAJDATA, base + "/chart", 20, true);
                Log.i(TAG, "Majdata /chart status=" + chartRes.status + " len=" + chartRes.body.length);
                if (chartRes.challengeDetected || chartRes.status != 200 || chartRes.body.length == 0) return null;

                WebViewSessionEngine.FetchResult trackRes = WebViewSessionEngine.fetch(
                        WebViewSessionEngine.ORIGIN_MAJDATA, base + "/track", 45, false);
                Log.i(TAG, "Majdata /track status=" + trackRes.status + " len=" + trackRes.body.length);
                if (trackRes.status != 200 || trackRes.body.length == 0) return null;

                byte[] coverBytes = fetchCoverBytes(e, true);
                return packAstroDxZip(e.levelId, chartRes.body, trackRes.body, coverBytes, null);
            }

            if ("saop".equals(e.source)) {
                JSONObject specs = ensureSaopSpecsLoaded();
                JSONObject spec = SAOP_SPECS_BY_SLUG.get(e.upstreamId);
                if (spec == null && specs != null) {
                    String mappedId = SAOP_SLUG_TO_ID.get(e.upstreamId);
                    if (mappedId != null) spec = specs.optJSONObject(mappedId);
                    if (spec == null) spec = specs.optJSONObject(e.upstreamId);
                }
                byte[] maidataBytes = null;
                byte[] trackBytes = null;
                byte[] coverBytes = null;
                byte[] pvBytes = null;

                if (spec != null && spec.optJSONArray("files") != null) {
                    JSONArray files = spec.optJSONArray("files");
                    for (int i = 0; i < files.length(); i++) {
                        JSONObject fobj = files.optJSONObject(i);
                        if (fobj == null) continue;
                        String fname = fobj.optString("name", fobj.optString("path", "")).toLowerCase(Locale.ROOT);
                        String furl = fobj.optString("url", "");
                        if (furl.startsWith("/")) furl = "https://adxdls.saop.cc" + furl;
                        if (furl.isEmpty()) continue;

                        if (fname.endsWith("maidata.txt") && maidataBytes == null) {
                            maidataBytes = fetchSaopAssetWithMirrorFallback(furl, 20);
                        } else if ((fname.endsWith("track.mp3") || fname.endsWith("track.ogg") || fname.endsWith("track.wav"))
                                && trackBytes == null) {
                            trackBytes = fetchSaopAssetWithMirrorFallback(furl, 45);
                        } else if ((fname.endsWith("bg.png") || fname.endsWith("bg.jpg") || fname.endsWith("bg.jpeg"))
                                && coverBytes == null) {
                            coverBytes = fetchSaopAssetWithMirrorFallback(furl, 15);
                        } else if (withVideo && fname.endsWith("pv.mp4") && pvBytes == null) {
                            pvBytes = fetchSaopAssetWithMirrorFallback(furl, 60);
                        }
                    }
                }
                if (maidataBytes == null) {
                    maidataBytes = fetchSaopAssetWithMirrorFallback("https://adxdls.saop.cc/adxcs/" + e.upstreamId + "/maidata.txt", 20);
                }
                if (coverBytes == null) {
                    coverBytes = fetchCoverBytes(e, true);
                }
                Log.i(TAG, "SAOP #" + e.upstreamId + " assets -> mai=" + (maidataBytes != null ? maidataBytes.length : 0)
                        + " trk=" + (trackBytes != null ? trackBytes.length : 0)
                        + " cov=" + (coverBytes != null ? coverBytes.length : 0));
                if (maidataBytes == null || maidataBytes.length == 0 || trackBytes == null || trackBytes.length == 0) {
                    return null;
                }
                return packAstroDxZip(e.levelId, maidataBytes, trackBytes, coverBytes, pvBytes);
            }

            if ("adxc".equals(e.source)) {
                String body = "{\"publicIds\":[\"" + e.upstreamId + "\"]}";
                WebViewSessionEngine.FetchResult planRes = WebViewSessionEngine.postJson(
                        WebViewSessionEngine.ORIGIN_ADXC, "https://adxc.saop.cc/api/v1/download-plans", body, 20, true);
                if (planRes.status != 200 || planRes.body.length == 0) return null;
                JSONObject planJson = new JSONObject(planRes.bodyAsUtf8().trim());
                JSONArray items = planJson.optJSONArray("items");
                if (items == null || items.length() == 0) return null;
                JSONObject item = items.optJSONObject(0);
                String dlUrl = item.optString("cdnUrl", item.optString("url", ""));
                if (dlUrl.startsWith("/")) dlUrl = "https://adxc.saop.cc" + dlUrl;
                if (dlUrl.isEmpty()) return null;
                WebViewSessionEngine.FetchResult rawZip = WebViewSessionEngine.fetch(
                        WebViewSessionEngine.ORIGIN_ADXC, dlUrl, 60, false);
                if (rawZip.status == 200 && rawZip.body.length > 64) {
                    return normalizeZipToLevelFolder(e.levelId, rawZip.body);
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "buildChartZipViaWebView error", t);
        }
        return null;
    }

    private static byte[] fetchSaopAssetWithMirrorFallback(String url, int timeoutSec) {
        WebViewSessionEngine.FetchResult fr = WebViewSessionEngine.fetch(
                WebViewSessionEngine.ORIGIN_SAOP, url, timeoutSec, false);
        if (fr.status == 200 && fr.body.length > 0 && !fr.challengeDetected) {
            return fr.body;
        }
        if (url.contains("astrodx-charts.saop.cc")) {
            String mirror = url.replace("astrodx-charts.saop.cc", "astrodx-charts-b2.saop.cc");
            WebViewSessionEngine.FetchResult fr2 = WebViewSessionEngine.fetch(
                    WebViewSessionEngine.ORIGIN_SAOP, mirror, timeoutSec, false);
            if (fr2.status == 200 && fr2.body.length > 0 && !fr2.challengeDetected) {
                return fr2.body;
            }
        }
        return null;
    }

    private static byte[] normalizeZipToLevelFolder(int levelId, byte[] rawZip) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(rawZip));
             ZipOutputStream zos = new ZipOutputStream(baos)) {
            ZipEntry ze;
            byte[] buf = new byte[16384];
            String prefix = levelId + "/";
            while ((ze = zis.getNextEntry()) != null) {
                if (ze.isDirectory()) continue;
                String baseName = new File(ze.getName()).getName();
                if (baseName.isEmpty() || baseName.startsWith(".")) continue;
                zos.putNextEntry(new ZipEntry(prefix + baseName));
                int n;
                while ((n = zis.read(buf)) > 0) zos.write(buf, 0, n);
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static byte[] packAstroDxZip(int levelId, byte[] maidataBytes, byte[] trackBytes, byte[] coverBytes, byte[] pvBytes)
            throws IOException {
        ChartEntry e = CHART_CACHE.get(levelId);
        String folder = (e != null) ? buildCleanFolderName(e) : String.valueOf(levelId);
        byte[] finalMai = cleanMaidataBytes(maidataBytes, e);

        String trackExt = detectTrackExt(trackBytes);
        String covExt = detectImageMime(coverBytes).equals("image/png") ? ".png" : ".jpg";

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            String prefix = folder + "/";
            writeZipEntry(zos, prefix + "maidata.txt", finalMai);
            writeZipEntry(zos, prefix + "track" + trackExt, trackBytes);
            if (coverBytes != null && coverBytes.length > 0) {
                writeZipEntry(zos, prefix + "bg" + covExt, coverBytes);
            }
            if (pvBytes != null && pvBytes.length > 1024) {
                writeZipEntry(zos, prefix + "pv.mp4", pvBytes);
            }
        }
        return baos.toByteArray();
    }

    private static byte[] buildPlaylistZip(List<ChartEntry> entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (ChartEntry e : entries) {
                byte[] single = buildChartZipViaWebView(e, false);
                if (single != null && single.length > 32) {
                    try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(single))) {
                        ZipEntry ze;
                        byte[] buf = new byte[16384];
                        while ((ze = zis.getNextEntry()) != null) {
                            zos.putNextEntry(new ZipEntry(ze.getName()));
                            int n;
                            while ((n = zis.read(buf)) > 0) zos.write(buf, 0, n);
                            zos.closeEntry();
                        }
                    }
                }
            }
        }
        return baos.toByteArray();
    }

    private static void writeZipEntry(ZipOutputStream zos, String name, byte[] data) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(data);
        zos.closeEntry();
    }

    // --- AstroDX DTO Serializers ---
    private static JSONObject serializeUser(String name, String uid) throws Exception {
        JSONObject u = new JSONObject();
        u.put("id", uid);
        u.put("userName", name != null ? name : "Community");
        u.put("avatarHash", "00000000000000000000000000000000");
        u.put("description", "AstroDX Native WebView Space Bridge");
        u.put("status", 0);
        return u;
    }

    private static JSONObject serializeLevelSnapshot(ChartEntry e, boolean withContent) throws Exception {
        JSONArray diffs = new JSONArray();
        for (int i = 0; i < Math.min(7, e.levels.size()); i++) {
            String lv = e.levels.get(i);
            if (lv == null || lv.isEmpty()) continue;
            int slot = i + 1;
            JSONObject d = new JSONObject();
            d.put("id", e.levelId * 10 + slot);
            d.put("index", slot);
            d.put("alias", DIFF_ALIASES[slot]);
            d.put("value", lv);
            d.put("designer", e.designer != null ? e.designer : "Charter");
            d.put("colorCode", DIFF_COLORS[slot]);
            d.put("first", 0.0);
            d.put("versionIntroduced", 1);
            d.put("versionAbolished", JSONObject.NULL);
            d.put("levelId", e.levelId);
            d.put("content", "");
            d.put("noteCounts", 100);
            d.put("dxCounts", 300);
            d.put("tapCount", 100);
            d.put("holdCount", 0);
            d.put("touchCount", 0);
            d.put("slideCount", 0);
            d.put("breakCount", 0);
            diffs.put(d);
        }

        JSONObject parent = new JSONObject();
        parent.put("id", e.levelId);
        parent.put("snapshots", new JSONArray());
        parent.put("publishStatus", 2);
        parent.put("createTime", e.timestampMs);

        JSONObject jacket = new JSONObject();
        jacket.put("id", e.levelId);
        jacket.put("blobId", "jacket-" + e.levelId);
        jacket.put("illustrator", e.uploader != null ? e.uploader : "Community");
        jacket.put("sourceUrl", "");

        JSONObject track = new JSONObject();
        track.put("id", e.levelId);
        track.put("blobId", "track-" + e.levelId);
        track.put("source", e.source);
        track.put("sourceUrl", "");

        JSONObject preview = new JSONObject();
        preview.put("id", e.levelId);
        preview.put("blobId", "preview-" + e.levelId);

        JSONArray tags = new JSONArray();
        for (String tg : e.tags) tags.put(tg);

        JSONObject o = new JSONObject();
        o.put("id", e.levelId);
        o.put("parentLevelId", e.levelId);
        o.put("parentLevel", parent);
        o.put("version", 1);
        o.put("title", e.title);
        o.put("titleRomanized", e.title);
        o.put("artist", e.artist);
        o.put("artistRomanized", e.artist);
        o.put("description", e.description);
        o.put("uploader", serializeUser(e.uploader, "user-" + e.source));
        o.put("difficulties", diffs);
        o.put("jacket", jacket);
        o.put("video", JSONObject.NULL);
        o.put("track", track);
        o.put("preview", preview);
        o.put("previewId", e.levelId);
        o.put("tags", tags);
        o.put("dateCreated", e.timestampMs);
        o.put("updateNotes", "Live via " + e.source);
        return o;
    }

    private static JSONObject serializePlaylist(int pid, String title, String desc, List<ChartEntry> charts) throws Exception {
        JSONArray ids = new JSONArray();
        JSONArray snaps = new JSONArray();
        for (ChartEntry c : charts) {
            ids.put(c.levelId);
            snaps.put(serializeLevelSnapshot(c, false));
        }
        JSONObject thumb = new JSONObject();
        thumb.put("id", pid);
        thumb.put("blobId", "pl-" + pid);
        thumb.put("illustrator", "AstroDXPlugin");
        thumb.put("sourceUrl", "");

        JSONObject p = new JSONObject();
        p.put("id", pid);
        p.put("title", title + " (" + charts.size() + ")");
        p.put("description", desc);
        p.put("tags", new JSONArray().put("webview-bridge"));
        p.put("levelIds", ids);
        p.put("levelSnapshots", snaps);
        p.put("visibilityStatus", 0);
        p.put("maintainerIds", new JSONArray().put("plugin"));
        p.put("ownerId", "plugin");
        p.put("owner", serializeUser("WebViewBridge", "plugin"));
        p.put("thumbnailId", pid);
        p.put("thumbnail", thumb);
        p.put("createdOnTimestamp", System.currentTimeMillis());
        return p;
    }

    // --- Utilities ---
    private static int deterministicId(String source, String key) {
        CRC32 crc = new CRC32();
        crc.update((source + ":" + key).getBytes(StandardCharsets.UTF_8));
        long v = crc.getValue() & 0xFFFFFFFFL;
        int base = "majdata".equals(source) ? 200000 : ("adxc".equals(source) ? 900000 : 600000);
        return base + (int) (v % 250000L);
    }

    private static String detectImageMime(byte[] img) {
        if (img != null && img.length >= 4 && img[0] == (byte) 0x89 && img[1] == 0x50) return "image/png";
        if (img != null && img.length >= 12 && img[0] == 'R' && img[1] == 'I' && img[8] == 'W' && img[9] == 'E') return "image/webp";
        return "image/jpeg";
    }

    private static File getJacketCacheFile(int levelId, boolean fullRes) {
        Activity act = WebViewSessionEngine.getUnityActivity();
        if (act == null) return null;
        File base = act.getExternalCacheDir();
        if (base == null) base = act.getCacheDir();
        File dir = new File(base, "space_jackets");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, levelId + (fullRes ? "_full.img" : "_thumb.img"));
    }

    private static byte[] readAllBytes(File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f); ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) > 0) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }

    private static byte[] makeFallbackPng(String title, String subtitle) {
        Bitmap bmp = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.parseColor("#182038"));
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.parseColor("#4EA1FF"));
        p.setTextSize(26f);
        String t = title != null && title.length() > 16 ? title.substring(0, 16) : (title != null ? title : "Chart");
        c.drawText(t, 16f, 118f, p);
        p.setColor(Color.parseColor("#A5B6D4"));
        p.setTextSize(18f);
        String s = subtitle != null && subtitle.length() > 20 ? subtitle.substring(0, 20) : (subtitle != null ? subtitle : "");
        c.drawText(s, 16f, 152f, p);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.PNG, 90, baos);
        bmp.recycle();
        return baos.toByteArray();
    }

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> map = new HashMap<>();
        if (q == null || q.isEmpty()) return map;
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            try {
                if (eq > 0) {
                    map.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                            URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                } else if (!pair.isEmpty()) {
                    map.put(URLDecoder.decode(pair, "UTF-8"), "");
                }
            } catch (Exception ignored) {
            }
        }
        return map;
    }

    private static int parseIntOr(String s, int def) {
        if (s == null || s.isEmpty()) return def;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static void sendJson(OutputStream out, int code, String json) throws IOException {
        sendBytes(out, code, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendBytes(OutputStream out, int code, String mime, byte[] body) throws IOException {
        String statusText = (code == 200) ? "OK" : (code == 404 ? "Not Found" : "Error");
        String hdr = "HTTP/1.1 " + code + " " + statusText + "\r\n"
                + "Content-Type: " + mime + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static void sendDownload(OutputStream out, String fileName, byte[] body) throws IOException {
        String hdr = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Content-Disposition: attachment; filename=\"" + fileName + "\"\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }
}
