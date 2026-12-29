package com.astrodx.plugin;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Reusable Chromium WebView Session Engine for AstroDX Native Space UI.
 *
 * Supports 3 origins:
 *  - majdata : https://majdata.net/
 *  - saop    : https://adxdls.saop.cc/
 *  - adxc    : https://adxc.saop.cc/
 *
 * Keeps WebViews hidden in the background during normal native-UI browsing (zero Unity lag).
 * Strictly compliant: NEVER solves, clicks, or bypasses Cloudflare challenges. When any request
 * receives a challenge (HTTP 403/503, Cf-Mitigated: challenge, or challenge HTML), opens the
 * visible verification dialog so the human user completes it directly in the UI.
 */
public final class WebViewSessionEngine {
    private static final String TAG = "AstroDXPlugin";

    public static final String ORIGIN_MAJDATA = "majdata";
    public static final String ORIGIN_SAOP = "saop";
    public static final String ORIGIN_ADXC = "adxc";

    private static final String URL_MAJDATA = "https://majdata.net/";
    private static final String URL_SAOP = "https://adxdls.saop.cc/";
    private static final String URL_ADXC = "https://adxc.saop.cc/";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicInteger REQ_SEQ = new AtomicInteger(1);

    private static final Map<String, OriginSession> SESSIONS = new ConcurrentHashMap<>();
    private static final Map<String, PendingFetch> PENDING = new ConcurrentHashMap<>();

    private static volatile ImmersiveUiHelper.OverlayHandle sVerifyOverlay;
    private static volatile View sVerifyRoot;
    private static volatile FrameLayout sDialogWebSlot;
    private static volatile TextView sDialogTitle;
    private static volatile ProgressBar sDialogProgress;
    private static volatile String sDialogOriginKey;
    private static volatile long sLastAutoPopupMs = 0L;
    private static volatile String sLastUserAgent = "";

    public interface ByteProgressListener {
        void onBytes(long downloadedBytes, long totalBytes, double bytesPerSec);
    }

    public static final class FetchResult {
        public final int status;
        public final String contentType;
        public final byte[] body;
        public final String error;
        public final boolean challengeDetected;

        FetchResult(int status, String contentType, byte[] body, String error, boolean challengeDetected) {
            this.status = status;
            this.contentType = contentType != null ? contentType : "";
            this.body = body != null ? body : new byte[0];
            this.error = error;
            this.challengeDetected = challengeDetected;
        }

        public String bodyAsUtf8() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    private static final class OriginSession {
        final String key;
        final String baseUrl;
        volatile WebView webView;
        volatile boolean pageReady;
        volatile CountDownLatch readyLatch = new CountDownLatch(1);

        OriginSession(String key, String baseUrl) {
            this.key = key;
            this.baseUrl = baseUrl;
        }
    }

    private static final class PendingFetch {
        final CountDownLatch latch = new CountDownLatch(1);
        final ByteArrayOutputStream baos = new ByteArrayOutputStream();
        volatile int status = 0;
        volatile String contentType = "";
        volatile String error = null;
        volatile boolean challenge = false;
    }

    public static Activity getUnityActivity() {
        try {
            Class<?> upCls = Class.forName("com.unity3d.player.UnityPlayer");
            Field f = upCls.getDeclaredField("currentActivity");
            f.setAccessible(true);
            Object obj = f.get(null);
            if (obj instanceof Activity) {
                return (Activity) obj;
            }
        } catch (Throwable t) {
            Log.e(TAG, "getUnityActivity failed", t);
        }
        return null;
    }

    public static void showToast(final String msg) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                Activity act = getUnityActivity();
                if (act != null && !act.isFinishing()) {
                    Toast.makeText(act, msg, Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    public static String baseUrlForOrigin(String originKey) {
        if (ORIGIN_SAOP.equals(originKey)) return URL_SAOP;
        if (ORIGIN_ADXC.equals(originKey)) return URL_ADXC;
        return URL_MAJDATA;
    }

    public static String displayNameForOrigin(String originKey) {
        if (ORIGIN_SAOP.equals(originKey)) return "SAOP (adxdls.saop.cc)";
        if (ORIGIN_ADXC.equals(originKey)) return "ADXC (adxc.saop.cc)";
        return "Majdata.net";
    }

    private static OriginSession ensureSession(final String originKey, boolean waitUntilReady) {
        final String baseUrl = baseUrlForOrigin(originKey);
        OriginSession sess = SESSIONS.get(originKey);
        if (sess == null) {
            sess = new OriginSession(originKey, baseUrl);
            OriginSession prev = SESSIONS.putIfAbsent(originKey, sess);
            if (prev != null) sess = prev;
        }
        final OriginSession target = sess;
        if (target.webView == null) {
            final CountDownLatch created = new CountDownLatch(1);
            MAIN.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (target.webView == null) {
                            Activity act = getUnityActivity();
                            if (act != null && !act.isFinishing()) {
                                target.webView = createOriginWebView(act, target);
                                target.webView.loadUrl(target.baseUrl);
                            }
                        }
                    } catch (Throwable t) {
                        Log.e(TAG, "createOriginWebView failed for " + originKey, t);
                    } finally {
                        created.countDown();
                    }
                }
            });
            try {
                created.await(6, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        }
        if (waitUntilReady && !target.pageReady) {
            try {
                target.readyLatch.await(12, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        }
        return target;
    }

    public static void prewarmOrigin(final String originKey) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                ensureSession(originKey, false);
            }
        }, "AdxPrewarm-" + originKey).start();
    }

    public static FetchResult fetch(final String originKey, final String url, int timeoutSeconds, boolean autoPopOnChallenge) {
        return executeFetch(originKey, "GET", url, null, timeoutSeconds, autoPopOnChallenge);
    }

    public static FetchResult postJson(final String originKey, final String url, String jsonBody, int timeoutSeconds, boolean autoPopOnChallenge) {
        return executeFetch(originKey, "POST", url, jsonBody, timeoutSeconds, autoPopOnChallenge);
    }

    private static FetchResult executeFetch(
            final String originKey,
            final String method,
            final String url,
            final String jsonBody,
            int timeoutSeconds,
            boolean autoPopOnChallenge) {
        final OriginSession sess = ensureSession(originKey, true);
        if (sess.webView == null) {
            return new FetchResult(0, "", null, "WebView unavailable", false);
        }

        final String reqId = "r" + REQ_SEQ.getAndIncrement();
        final PendingFetch pf = new PendingFetch();
        PENDING.put(reqId, pf);

        final String escUrl = escapeJsString(url);
        final String optsJs;
        if ("POST".equalsIgnoreCase(method) && jsonBody != null) {
            optsJs = "{method:'POST',credentials:'same-origin',headers:{'content-type':'application/json'},body:'"
                    + escapeJsString(jsonBody) + "'}";
        } else {
            optsJs = "{method:'GET',credentials:'same-origin'}";
        }

        final String js = "(function(){"
                + "var rid='" + reqId + "';"
                + "fetch('" + escUrl + "'," + optsJs + ").then(function(resp){"
                + "  var ct = resp.headers.get('content-type') || '';"
                + "  var cf = resp.headers.get('cf-mitigated') || '';"
                + "  return resp.arrayBuffer().then(function(buf){"
                + "    var bytes = new Uint8Array(buf);"
                + "    var isChallenge = (resp.status === 403 || resp.status === 503 || cf.toLowerCase() === 'challenge');"
                + "    if(!isChallenge && ct.toLowerCase().indexOf('text/html') !== -1 && bytes.length < 300000){"
                + "      try{"
                + "        var head = new TextDecoder('utf-8').decode(bytes.subarray(0, Math.min(bytes.length, 4096)));"
                + "        if(head.indexOf('Just a moment') !== -1 || head.indexOf('cf-turnstile') !== -1 || head.indexOf('challenge-platform') !== -1){"
                + "          isChallenge = true;"
                + "        }"
                + "      }catch(e){}"
                + "    }"
                + "    AdxApiBridge.onHead(rid, resp.status, ct, isChallenge);"
                + "    if(!isChallenge){"
                + "      var chunk = 48 * 1024;"
                + "      for(var off=0; off<bytes.length; off+=chunk){"
                + "        var slice = bytes.subarray(off, Math.min(off+chunk, bytes.length));"
                + "        var bin = '';"
                + "        for(var i=0; i<slice.length; i++) bin += String.fromCharCode(slice[i]);"
                + "        AdxApiBridge.onChunk(rid, btoa(bin));"
                + "      }"
                + "    }"
                + "    AdxApiBridge.onDone(rid);"
                + "  });"
                + "}).catch(function(err){"
                + "  AdxApiBridge.onError(rid, String(err));"
                + "});"
                + "})();";

        MAIN.post(new Runnable() {
            @Override
            public void run() {
                WebView wv = sess.webView;
                if (wv == null) {
                    pf.error = "WebView disposed";
                    pf.latch.countDown();
                    return;
                }
                wv.evaluateJavascript(js, null);
            }
        });

        boolean completed = false;
        try {
            completed = pf.latch.await(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        PENDING.remove(reqId);

        if (!completed) {
            return new FetchResult(504, "", null, "WebView fetch timeout", false);
        }

        // Cross-origin CDN redirect fallback (e.g., astrodx-charts.saop.cc / R2 / OSS without CORS headers)
        if (pf.status == 0 && pf.error != null) {
            FetchResult direct = fetchDirectWithSessionCookies(method, url, jsonBody, sess.baseUrl, timeoutSeconds);
            if (direct.challengeDetected && autoPopOnChallenge) {
                maybePopVerifyDialog(originKey, sess.baseUrl);
            }
            return direct;
        }

        if (pf.challenge && autoPopOnChallenge) {
            maybePopVerifyDialog(originKey, sess.baseUrl);
        }
        return new FetchResult(pf.status, pf.contentType, pf.baos.toByteArray(), pf.error, pf.challenge);
    }

    private static void maybePopVerifyDialog(String originKey, String url) {
        long now = System.currentTimeMillis();
        if (now - sLastAutoPopupMs > 4000L) {
            sLastAutoPopupMs = now;
            openVerifyDialog(originKey, url, true);
        }
    }

    /**
     * Streams a potentially large binary asset (audio/video/zip) directly over HttpURLConnection
     * reusing the live Chromium WebView cookies & User-Agent so the UI progress bar updates
     * continuously every ~80ms with real byte count & download speed.
     * Falls back to JS fetch / human verify dialog if Cloudflare returns a challenge.
     */
    public static FetchResult fetchBinaryWithProgress(
            final String originKey,
            final String url,
            int timeoutSeconds,
            boolean autoPopOnChallenge,
            ByteProgressListener progressListener) {
        final OriginSession sess = ensureSession(originKey, true);
        FetchResult direct = fetchDirectWithSessionCookies(
                "GET", url, null, sess.baseUrl, timeoutSeconds, progressListener);
        if (direct.status == 200 && direct.body.length > 0 && !direct.challengeDetected) {
            return direct;
        }
        if (direct.challengeDetected) {
            // Try once via live WebView JS fetch in case cf_clearance is only visible inside WebView
            FetchResult wvRes = executeFetch(originKey, "GET", url, null, timeoutSeconds, autoPopOnChallenge);
            if (!wvRes.challengeDetected && wvRes.status == 200 && wvRes.body.length > 0) {
                if (progressListener != null) {
                    progressListener.onBytes(wvRes.body.length, wvRes.body.length, 0.0);
                }
                return wvRes;
            }
            if (autoPopOnChallenge) {
                maybePopVerifyDialog(originKey, sess.baseUrl);
            }
            return wvRes;
        }
        // Network/TLS fallback to WebView fetch
        return executeFetch(originKey, "GET", url, null, timeoutSeconds, autoPopOnChallenge);
    }

    public static FetchResult fetchDirectWithSessionCookies(
            String method, String urlStr, String jsonBody, String referer, int timeoutSeconds) {
        return fetchDirectWithSessionCookies(method, urlStr, jsonBody, referer, timeoutSeconds, null);
    }

    public static FetchResult fetchDirectWithSessionCookies(
            String method,
            String urlStr,
            String jsonBody,
            String referer,
            int timeoutSeconds,
            ByteProgressListener progressListener) {
        HttpURLConnection conn = null;
        try {
            String curUrl = urlStr;
            int redirects = 0;
            while (redirects < 6) {
                URL u = new URL(curUrl);
                conn = (HttpURLConnection) u.openConnection();
                conn.setRequestMethod(method != null ? method : "GET");
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(Math.max(15000, timeoutSeconds * 1000));
                if (sLastUserAgent != null && !sLastUserAgent.isEmpty()) {
                    conn.setRequestProperty("User-Agent", sLastUserAgent);
                }
                String ck = CookieManager.getInstance().getCookie(curUrl);
                if (ck != null && !ck.isEmpty()) {
                    conn.setRequestProperty("Cookie", ck);
                }
                if (referer != null && !referer.isEmpty()) {
                    conn.setRequestProperty("Referer", referer);
                }
                if ("POST".equalsIgnoreCase(method) && jsonBody != null) {
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    byte[] payload = jsonBody.getBytes(StandardCharsets.UTF_8);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(payload);
                    }
                }
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null || loc.isEmpty()) break;
                    curUrl = new URL(u, loc).toString();
                    redirects++;
                    continue;
                }
                String ct = conn.getContentType();
                String cf = conn.getHeaderField("Cf-Mitigated");
                boolean isChallenge = (code == 403 || code == 503 || (cf != null && cf.equalsIgnoreCase("challenge")));
                if (isChallenge) {
                    return new FetchResult(code, ct, null, "Cloudflare challenge", true);
                }
                long totalLen = conn.getContentLengthLong();
                InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
                ByteArrayOutputStream baos = new ByteArrayOutputStream(
                        totalLen > 0 && totalLen < 64 * 1024 * 1024 ? (int) totalLen : 65536);
                if (is != null) {
                    byte[] buf = new byte[16384];
                    long done = 0;
                    long startMs = System.currentTimeMillis();
                    long lastEmitMs = 0;
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        baos.write(buf, 0, n);
                        done += n;
                        if (progressListener != null) {
                            long now = System.currentTimeMillis();
                            if (now - lastEmitMs >= 80L) {
                                lastEmitMs = now;
                                double elapsedSec = Math.max(0.05, (now - startMs) / 1000.0);
                                progressListener.onBytes(done, totalLen, done / elapsedSec);
                            }
                        }
                    }
                    if (progressListener != null) {
                        long now = System.currentTimeMillis();
                        double elapsedSec = Math.max(0.05, (now - startMs) / 1000.0);
                        progressListener.onBytes(done, totalLen > 0 ? totalLen : done, done / elapsedSec);
                    }
                    is.close();
                }
                byte[] bodyBytes = baos.toByteArray();
                // Also detect HTTP 200 Cloudflare HTML interstitials so HTML is never saved as maidata.txt / track.mp3
                if (code == 200 && ct != null && ct.toLowerCase(java.util.Locale.ROOT).contains("text/html")
                        && bodyBytes.length < 300000) {
                    String head = new String(bodyBytes, 0, Math.min(bodyBytes.length, 4096), StandardCharsets.UTF_8);
                    if (head.contains("Just a moment") || head.contains("cf-turnstile")
                            || head.contains("challenge-platform")) {
                        return new FetchResult(403, ct, null, "Cloudflare HTML challenge", true);
                    }
                }
                return new FetchResult(code, ct, bodyBytes, null, false);
            }
            return new FetchResult(502, "", null, "Too many redirects", false);
        } catch (Throwable t) {
            return new FetchResult(0, "", null, t.getMessage(), false);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static void openVerifyDialog(final String originKey, final String optionalUrl, final boolean triggeredByChallenge) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                Activity act = getUnityActivity();
                if (act == null || act.isFinishing()) return;
                try {
                    OriginSession sess = SESSIONS.get(originKey);
                    if (sess == null) {
                        sess = new OriginSession(originKey, baseUrlForOrigin(originKey));
                        SESSIONS.put(originKey, sess);
                    }
                    if (sess.webView == null) {
                        sess.webView = createOriginWebView(act, sess);
                        sess.webView.loadUrl(optionalUrl != null && !optionalUrl.isEmpty() ? optionalUrl : sess.baseUrl);
                    } else if (triggeredByChallenge) {
                        sess.webView.reload();
                    }

                    if (sVerifyRoot == null || sVerifyRoot.getContext() != act) {
                        buildVerifyOverlayView(act);
                    }
                    sDialogOriginKey = originKey;
                    if (sDialogTitle != null) {
                        String prefix = triggeredByChallenge ? "需要人机验证: " : "浏览器会话管理: ";
                        sDialogTitle.setText(prefix + displayNameForOrigin(originKey) + "（验证通过后点右侧返回原版 UI）");
                    }

                    WebView wv = sess.webView;
                    if (wv.getParent() instanceof ViewGroup) {
                        ((ViewGroup) wv.getParent()).removeView(wv);
                    }
                    sDialogWebSlot.removeAllViews();
                    wv.setLayoutParams(new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                    sDialogWebSlot.addView(wv);

                    if (sVerifyOverlay == null || !sVerifyOverlay.isShowing()) {
                        sVerifyOverlay = ImmersiveUiHelper.showOverlay(act, sVerifyRoot, true, new Runnable() {
                            @Override
                            public void run() {
                                CookieManager.getInstance().flush();
                                if (sDialogWebSlot != null) sDialogWebSlot.removeAllViews();
                            }
                        });
                    }
                    wv.onResume();
                    wv.requestFocus();
                } catch (Throwable t) {
                    Log.e(TAG, "openVerifyDialog error", t);
                }
            }
        });
    }

    private static int dp(Context ctx, int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics()));
    }

    private static Button makeBtn(Context ctx, String text, int color, View.OnClickListener l) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setPadding(dp(ctx, 12), dp(ctx, 4), dp(ctx, 12), dp(ctx, 4));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(dp(ctx, 32));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(ctx, 6));
        b.setBackground(gd);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, 32));
        lp.setMargins(dp(ctx, 4), 0, dp(ctx, 4), 0);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    private static void buildVerifyOverlayView(final Activity act) {
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0D111A"));
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ImmersiveUiHelper.applySafeAreaPadding(root, 0, 0, 0, 0);

        LinearLayout bar = new LinearLayout(act);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.parseColor("#161D2E"));
        bar.setPadding(dp(act, 8), dp(act, 4), dp(act, 8), dp(act, 4));
        bar.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 44)));

        TextView title = new TextView(act);
        title.setTextColor(Color.parseColor("#D8E6FF"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        title.setSingleLine(true);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        bar.addView(title);
        sDialogTitle = title;

        bar.addView(makeBtn(act, "刷新页面", Color.parseColor("#28395C"), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                OriginSession s = sDialogOriginKey != null ? SESSIONS.get(sDialogOriginKey) : null;
                if (s != null && s.webView != null) s.webView.reload();
            }
        }));
        bar.addView(makeBtn(act, "✓ 验证完成，返回游戏 UI", Color.parseColor("#1E7A56"), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                CookieManager.getInstance().flush();
                if (sVerifyOverlay != null) sVerifyOverlay.dismiss();
                showToast("✓ 会话已就绪，请在原版空间 UI 中浏览/搜索曲目");
            }
        }));
        root.addView(bar);

        ProgressBar pb = new ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        pb.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 3)));
        root.addView(pb);
        sDialogProgress = pb;

        FrameLayout slot = new FrameLayout(act);
        slot.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
        root.addView(slot);
        sDialogWebSlot = slot;

        sVerifyRoot = root;
    }

    private static WebView createOriginWebView(Activity act, final OriginSession sess) {
        WebView wv = new WebView(act);
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        }
        sLastUserAgent = ws.getUserAgentString();

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            cm.setAcceptThirdPartyCookies(wv, true);
        }

        wv.addJavascriptInterface(new JsApiBridge(), "AdxApiBridge");
        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (sDialogProgress != null && sDialogOriginKey != null && sDialogOriginKey.equals(sess.key)) {
                    sDialogProgress.setProgress(newProgress);
                    sDialogProgress.setVisibility(newProgress >= 100 ? View.INVISIBLE : View.VISIBLE);
                }
            }
        });
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                CookieManager.getInstance().flush();
                sess.pageReady = true;
                sess.readyLatch.countDown();
                Log.i(TAG, "Origin WebView ready [" + sess.key + "]: " + url);
            }
        });
        return wv;
    }

    private static String escapeJsString(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n").replace("\r", "");
    }

    private static final class JsApiBridge {
        @JavascriptInterface
        public void onHead(String reqId, int status, String contentType, boolean isChallenge) {
            PendingFetch pf = PENDING.get(reqId);
            if (pf == null) return;
            pf.status = status;
            pf.contentType = contentType != null ? contentType : "";
            pf.challenge = isChallenge;
        }

        @JavascriptInterface
        public void onChunk(String reqId, String b64) {
            PendingFetch pf = PENDING.get(reqId);
            if (pf == null || b64 == null) return;
            try {
                byte[] chunk = Base64.decode(b64, Base64.DEFAULT);
                pf.baos.write(chunk);
            } catch (Throwable t) {
                Log.e(TAG, "JsApiBridge onChunk decode error", t);
            }
        }

        @JavascriptInterface
        public void onDone(String reqId) {
            PendingFetch pf = PENDING.get(reqId);
            if (pf != null) pf.latch.countDown();
        }

        @JavascriptInterface
        public void onError(String reqId, String err) {
            PendingFetch pf = PENDING.get(reqId);
            if (pf != null) {
                pf.error = err;
                pf.latch.countDown();
            }
        }
    }
}
