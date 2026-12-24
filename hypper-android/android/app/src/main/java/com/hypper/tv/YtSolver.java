package com.hypper.tv;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * Runs the bundled yt-dlp EJS challenge solver (meriyah + astring + solver core)
 * inside the system WebView (V8) to transform YouTube's "n" and "sig" URL
 * parameters. The solver scripts live in assets/yt.solver.*.min.js.
 */
final class YtSolver {

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static WebView webView;
    private static boolean initStarted = false;
    private static boolean ready = false;
    private static String initError;

    private static volatile String pendingPlayerUrl;
    private static volatile String pendingPlayerJs;
    private static volatile String pendingPreprocessed;
    private static volatile String pendingRequests;
    private static String result;

    private YtSolver() {
    }

    /** Solves n/sig challenges. Returns the solver JSON or null on failure. */
    static String solve(Activity act, String playerUrl, String playerJs, String preprocessed,
                        String requestsJson) {
        if (act == null) {
            return null;
        }
        ensureInit(act);
        synchronized (LOCK) {
            long deadline = System.currentTimeMillis() + 20000;
            while (!ready && System.currentTimeMillis() < deadline) {
                try {
                    LOCK.wait(200);
                } catch (InterruptedException e) {
                    return null;
                }
            }
            if (!ready || webView == null) {
                return null;
            }
        }
        pendingPlayerUrl = playerUrl;
        pendingPlayerJs = playerJs;
        pendingPreprocessed = preprocessed;
        pendingRequests = requestsJson;
        synchronized (LOCK) {
            result = null;
        }
        MAIN.post(() -> {
            try {
                webView.evaluateJavascript("solveYt()", null);
            } catch (Throwable e) {
                synchronized (LOCK) {
                    result = "{\"type\":\"error\",\"error\":\"evaluateJavascript: " + e + "\"}";
                    LOCK.notifyAll();
                }
            }
        });
        synchronized (LOCK) {
            long deadline = System.currentTimeMillis() + 45000;
            while (result == null && System.currentTimeMillis() < deadline) {
                try {
                    LOCK.wait(200);
                } catch (InterruptedException e) {
                    return null;
                }
            }
            return result;
        }
    }

    private static void ensureInit(Activity act) {
        synchronized (LOCK) {
            if (initStarted) {
                return;
            }
            initStarted = true;
        }
        MAIN.post(() -> {
            try {
                WebView wv = new WebView(act);
                wv.getSettings().setJavaScriptEnabled(true);
                wv.getSettings().setAllowFileAccess(true);
                wv.addJavascriptInterface(new Bridge(), "YtBridge");
                String lib = readAsset(act, "yt.solver.lib.min.js");
                String core = readAsset(act, "yt.solver.core.min.js");
                String html = "<!doctype html><html><head><meta charset=\"utf-8\"></head><body>"
                        + "<script>" + lib + "</script>"
                        + "<script>"
                        + "function require(name){var r=(typeof lib!=='undefined'&&lib.lib)?lib.lib:lib;"
                        + "var x=r[name];if(!x)throw 'Missing library: '+name;return x;}"
                        + "if(typeof structuredClone!=='function'){function structuredClone(x){"
                        + "return JSON.parse(JSON.stringify(x));}}"
                        + "</script>"
                        + "<script>" + core + "</script>"
                        + "<script>"
                        + "function solveYt(){try{"
                        + "var pre=YtBridge.getPreprocessed();var data;"
                        + "if(pre&&pre.length>0){data={type:'preprocessed',preprocessed_player:pre,"
                        + "requests:JSON.parse(YtBridge.getRequests())};}"
                        + "else{data={type:'player',player:YtBridge.getPlayerJs(),"
                        + "requests:JSON.parse(YtBridge.getRequests()),output_preprocessed:true};}"
                        + "var out=jsc.default(data);"
                        + "YtBridge.onResult(JSON.stringify(out));"
                        + "}catch(e){YtBridge.onResult(JSON.stringify({type:'error',"
                        + "error:String(e&&e.stack||e)}));}}"
                        + "</script></body></html>";
                wv.setWebViewClient(new WebViewClient() {
                    @Override
                    public void onPageFinished(WebView view, String url) {
                        synchronized (LOCK) {
                            ready = true;
                            LOCK.notifyAll();
                        }
                    }
                });
                wv.loadDataWithBaseURL("https://www.youtube.com/", html, "text/html", "utf-8", null);
                webView = wv;
            } catch (Throwable e) {
                synchronized (LOCK) {
                    initError = String.valueOf(e);
                    ready = true;
                    LOCK.notifyAll();
                }
            }
        });
    }

    private static String readAsset(Activity act, String name) throws Exception {
        try (InputStream in = act.getAssets().open(name)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
            }
            return bo.toString("UTF-8");
        }
    }

    private static final class Bridge {
        @JavascriptInterface
        public String getPlayerUrl() {
            return pendingPlayerUrl == null ? "" : pendingPlayerUrl;
        }

        @JavascriptInterface
        public String getPlayerJs() {
            return pendingPlayerJs == null ? "" : pendingPlayerJs;
        }

        @JavascriptInterface
        public String getPreprocessed() {
            return pendingPreprocessed == null ? "" : pendingPreprocessed;
        }

        @JavascriptInterface
        public String getRequests() {
            return pendingRequests == null ? "[]" : pendingRequests;
        }

        @JavascriptInterface
        public void onResult(String s) {
            synchronized (LOCK) {
                result = s;
                LOCK.notifyAll();
            }
        }
    }
}
