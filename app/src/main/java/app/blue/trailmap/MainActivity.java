package app.blue.trailmap;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class MainActivity extends Activity {

    static final String ASSET_HOST = "appassets.androidplatform.net";
    static final String HOME = "https://" + ASSET_HOST + "/app/www/2026-12-06-blue-trailscope-v1.html";
    static final String UA = "TrailMapAndroid/1.0 (personal offline hiking map)";
    static final String[] CACHE_FIRST = {
            "tile.opentopomap.org", "tile.openstreetmap.org", "server.arcgisonline.com",
            "s3.amazonaws.com", "upload.wikimedia.org", "static.inaturalist.org", "staticflickr.com", "images.pexels.com", "fbcdn.net"
    };

    private WebView web;
    private WebViewAssetLoader assets;
    private File netDir;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicInteger fails = new AtomicInteger();
    private volatile long nativeOffUntil = 0;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        netDir = new File(getFilesDir(), "net");
        netDir.mkdirs();

        assets = new WebViewAssetLoader.Builder()
                .setDomain(ASSET_HOST)
                .addPathHandler("/app/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setUserAgentString(s.getUserAgentString() + " " + UA);

        web.addJavascriptInterface(new Bridge(), "Native");

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
                cb.invoke(origin, true, true);
            }
        });

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return intercept(r);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (ASSET_HOST.equals(u.getHost())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) {
                }
                return true;
            }
        });

        askPermissions();

        if (state != null) web.restoreState(state);
        if (web.getUrl() == null) web.loadUrl(HOME);
    }

    private void askPermissions() {
        List<String> need = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
            need.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 7);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        web.evaluateJavascript("(window.__back&&window.__back())?1:0", v -> {
            if (!"1".equals(v)) finish();
        });
    }

    /* ---------------- network layer: everything that comes in gets saved ---------------- */

    private boolean cacheFirst(String host) {
        for (String h : CACHE_FIRST) if (host.equals(h) || host.endsWith("." + h)) return true;
        return false;
    }

    private boolean online() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            return c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return true;
        }
    }

    private WebResourceResponse intercept(WebResourceRequest r) {
        Uri u = r.getUrl();
        String host = u.getHost();
        if (host == null) return null;
        if (ASSET_HOST.equals(host)) return assets.shouldInterceptRequest(u);
        String scheme = u.getScheme();
        if (!"https".equals(scheme) && !"http".equals(scheme)) return null;
        if (!"GET".equalsIgnoreCase(r.getMethod())) return null;

        String url = u.toString();
        boolean cached = has(url);
        if (cacheFirst(host) && cached) return serve(url);
        if (!online()) return cached ? serve(url) : null;
        if (System.currentTimeMillis() < nativeOffUntil) return cached ? serve(url) : null;
        try {
            int code = download(url, r.getRequestHeaders());
            if (code == 200) {
                fails.set(0);
                return serve(url);
            }
            return cached ? serve(url) : null;
        } catch (Exception e) {
            if (fails.incrementAndGet() >= 6) {
                nativeOffUntil = System.currentTimeMillis() + 60000;
                fails.set(0);
            }
            return cached ? serve(url) : null;
        }
    }

    private static String hash(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] b = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format(Locale.US, "%02x", x));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    private File bodyFile(String url) {
        return new File(netDir, hash(url));
    }

    private File metaFile(String url) {
        return new File(netDir, hash(url) + ".m");
    }

    private boolean has(String url) {
        return bodyFile(url).exists() && metaFile(url).exists();
    }

    private int download(String url, Map<String, String> hdr) throws Exception {
        String reqUrl = url;
        String auth = null;
        Uri pu = Uri.parse(url);
        if ("api.pexels.com".equals(pu.getHost()) && pu.getQueryParameter("__key") != null) {
            auth = pu.getQueryParameter("__key");
            Uri.Builder nb = pu.buildUpon().clearQuery();
            for (String name : pu.getQueryParameterNames()) {
                if (name.equals("__key")) continue;
                for (String v : pu.getQueryParameters(name)) nb.appendQueryParameter(name, v);
            }
            reqUrl = nb.build().toString();
        }
        HttpURLConnection c = (HttpURLConnection) new URL(reqUrl).openConnection();
        if (auth != null) c.setRequestProperty("Authorization", auth);
        c.setConnectTimeout(8000);
        c.setReadTimeout(url.contains("overpass") ? 120000 : 30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", UA);
        if (hdr != null) {
            for (Map.Entry<String, String> e : hdr.entrySet()) {
                String k = e.getKey();
                if (k == null) continue;
                String lk = k.toLowerCase(Locale.US);
                if (lk.equals("accept") || lk.equals("accept-language")) c.setRequestProperty(k, e.getValue());
            }
        }
        int code;
        try {
            code = c.getResponseCode();
            if (code != 200) return code;
            String ct = c.getContentType();
            if (ct == null) ct = "application/octet-stream";
            if (url.contains("/interpreter") && !ct.toLowerCase(Locale.US).contains("json")) return 502;
            File tmp = File.createTempFile("dl", ".tmp", netDir);
            try (InputStream in = new BufferedInputStream(c.getInputStream());
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } catch (Exception e) {
                tmp.delete();
                throw e;
            }
            try (OutputStream mo = new FileOutputStream(metaFile(url))) {
                mo.write(ct.getBytes(StandardCharsets.UTF_8));
            }
            File body = bodyFile(url);
            if (!tmp.renameTo(body)) {
                body.delete();
                if (!tmp.renameTo(body)) {
                    tmp.delete();
                    return 500;
                }
            }
            return 200;
        } finally {
            c.disconnect();
        }
    }

    private WebResourceResponse serve(String url) {
        try {
            String ct = "application/octet-stream";
            File m = metaFile(url);
            if (m.exists()) {
                byte[] b = new byte[(int) Math.min(m.length(), 512)];
                try (InputStream in = new FileInputStream(m)) {
                    int n = in.read(b);
                    if (n > 0) ct = new String(b, 0, n, StandardCharsets.UTF_8).trim();
                }
            }
            String mime = ct, enc = null;
            int i = ct.indexOf(';');
            if (i >= 0) {
                mime = ct.substring(0, i).trim();
                int j = ct.toLowerCase(Locale.US).indexOf("charset=");
                if (j >= 0) enc = ct.substring(j + 8).trim().replace("\"", "");
            }
            Map<String, String> h = new HashMap<>();
            h.put("Access-Control-Allow-Origin", "*");
            h.put("Cache-Control", "no-store");
            return new WebResourceResponse(mime, enc, 200, "OK", h, new FileInputStream(bodyFile(url)));
        } catch (Exception e) {
            return error(504);
        }
    }

    private WebResourceResponse error(int code) {
        int c = (code < 100 || code > 599 || (code >= 300 && code < 400)) ? 504 : code;
        Map<String, String> h = new HashMap<>();
        h.put("Access-Control-Allow-Origin", "*");
        return new WebResourceResponse("text/plain", "utf-8", c, "Unavailable", h, new ByteArrayInputStream(new byte[0]));
    }

    private void report(int done, int total, int failed) {
        ui.post(() -> web.evaluateJavascript("window.__pf&&window.__pf(" + done + "," + total + "," + failed + ")", null));
    }

    /* ---------------- bridge to the page ---------------- */

    class Bridge {
        @JavascriptInterface
        public void keepAwake(boolean on) {
            ui.post(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        @JavascriptInterface
        public double cacheBytes() {
            long t = 0;
            File[] fs = netDir.listFiles();
            if (fs != null) for (File f : fs) t += f.length();
            return t;
        }

        @JavascriptInterface
        public void clearCache() {
            File[] fs = netDir.listFiles();
            if (fs != null) for (File f : fs) f.delete();
        }

        @JavascriptInterface
        public void prefetch(String json) {
            new Thread(() -> {
                List<String> urls = new ArrayList<>();
                try {
                    JSONArray a = new JSONArray(json);
                    for (int i = 0; i < a.length(); i++) urls.add(a.getString(i));
                } catch (Exception ignored) {
                }
                final int total = urls.size();
                if (total == 0) {
                    report(0, 0, 0);
                    return;
                }
                AtomicInteger done = new AtomicInteger();
                AtomicInteger failed = new AtomicInteger();
                ExecutorService ex = Executors.newFixedThreadPool(6);
                for (String url : urls) {
                    ex.execute(() -> {
                        try {
                            if (!has(url)) {
                                int code = -1;
                                for (int t = 0; t < 2 && code != 200; t++) {
                                    try {
                                        code = download(url, null);
                                    } catch (Exception e) {
                                        code = -1;
                                    }
                                }
                                if (code != 200) failed.incrementAndGet();
                            }
                        } finally {
                            int d = done.incrementAndGet();
                            if (d % 10 == 0 || d == total) report(d, total, failed.get());
                        }
                    });
                }
                ex.shutdown();
                try {
                    ex.awaitTermination(6, TimeUnit.HOURS);
                } catch (InterruptedException ignored) {
                }
            }).start();
        }

        @JavascriptInterface
        public void startTrack() {
            ui.post(() -> {
                TrackService.POINTS.clear();
                Intent i = new Intent(MainActivity.this, TrackService.class);
                startForegroundService(i);
            });
        }

        @JavascriptInterface
        public void stopTrack() {
            ui.post(() -> stopService(new Intent(MainActivity.this, TrackService.class)));
        }

        @JavascriptInterface
        public boolean trackRunning() {
            return TrackService.running;
        }

        @JavascriptInterface
        public void resumeTrack() {
            if (TrackService.running) return;
            ui.post(() -> startForegroundService(new Intent(MainActivity.this, TrackService.class)));
        }

        @JavascriptInterface
        public String trackSince(int from) {
            try {
                JSONObject o = new JSONObject();
                JSONArray p = new JSONArray();
                int n;
                synchronized (TrackService.POINTS) {
                    n = TrackService.POINTS.size();
                    for (int i = Math.max(0, from); i < n; i++) {
                        double[] q = TrackService.POINTS.get(i);
                        JSONArray a = new JSONArray();
                        a.put(q[0]);
                        a.put(q[1]);
                        a.put(Double.isNaN(q[2]) ? JSONObject.NULL : q[2]);
                        a.put(q[3]);
                        a.put((long) q[4]);
                        p.put(a);
                    }
                }
                o.put("n", n);
                o.put("p", p);
                return o.toString();
            } catch (Exception e) {
                return "{\"n\":0,\"p\":[]}";
            }
        }
    }
}
