package com.hypper.tv;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a link (YouTube / direct mp4) into a real video stream URL and can
 * download it into the app cache so frames are read from disk.
 *
 * YouTube: the android/ios youtubei/v1/player clients return plain mp4
 * (muxed itag 18 when available, otherwise adaptive video-only mp4).
 */
public final class VideoResolver {

    public interface Log {
        void line(String msg);
    }

    public static final class Candidate {
        public final String url;
        public final String userAgent;
        public final String label;

        Candidate(String url, String userAgent, String label) {
            this.url = url;
            this.userAgent = userAgent;
            this.label = label;
        }
    }

    /** HTTP status of the last failed download attempt (0 = none / not HTTP). */
    public static volatile int lastHttpCode = 0;

    /** YouTube client that returns mp4 without byte limits. */
    private static final String ANDROID_VER = "20.10.38";
    private static final String ANDROID_UA =
            "com.google.android.youtube/" + ANDROID_VER + " (Linux; U; Android 11) gzip";
    /** Fallback client (mp4-DASH, readable only from the start). */
    private static final String IOS_VER = "20.10.4";
    private static final String IOS_UA =
            "com.google.ios.youtube/" + IOS_VER + " (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)";

    private static final String PLAYER_URL =
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false";

    private static final Pattern[] ID_PATTERNS = {
            Pattern.compile("[?&]v=([A-Za-z0-9_-]{11})"),
            Pattern.compile("youtu\\.be/([A-Za-z0-9_-]{11})"),
            Pattern.compile("youtube\\.com/shorts/([A-Za-z0-9_-]{11})"),
            Pattern.compile("youtube\\.com/embed/([A-Za-z0-9_-]{11})"),
            Pattern.compile("youtube\\.com/live/([A-Za-z0-9_-]{11})"),
    };

    private VideoResolver() {
    }

    /** Returns candidates in preference order (first = best). */
    public static List<Candidate> resolve(String input, Log log) {
        List<Candidate> out = new ArrayList<>();
        String s = input == null ? "" : input.trim();
        boolean looksYouTube = s.contains("youtu");
        String videoId = youTubeId(s);
        if (videoId == null) {
            if (looksYouTube) {
                // YouTube link without a video ID (playlist/channel/page):
                // downloading it as a "direct mp4" would just fetch HTML.
                log.line("YouTube: could not extract video ID from link");
                return out;
            }
            log.line("direct link, downloading as is");
            out.add(new Candidate(input, "Mozilla/5.0", "direct link"));
            return out;
        }
        log.line("YouTube id: " + videoId + " - resolving direct stream");
        // Collect from both clients: if one client's URLs are rejected (403),
        // the other client's URLs are still tried. Muxed formats go first.
        List<Candidate> muxed = new ArrayList<>();
        List<Candidate> adaptive = new ArrayList<>();
        for (String client : new String[]{"android", "ios"}) {
            try {
                String body = playerResponse(videoId, client, log);
                if (body == null) {
                    continue;
                }
                JSONObject j = new JSONObject(body);
                JSONObject ps = j.optJSONObject("playabilityStatus");
                String status = ps == null ? "" : ps.optString("status");
                if (!"OK".equals(status)) {
                    log.line("YouTube (" + client + "): " + status + " "
                            + (ps == null ? "" : ps.optString("reason")));
                    continue;
                }
                JSONObject sd = j.optJSONObject("streamingData");
                if (sd == null) {
                    continue;
                }
                String ua = "android".equals(client) ? ANDROID_UA : IOS_UA;
                addAll(muxed, collect(sd.optJSONArray("formats")), ua, "mp4", client, log);
                addAll(adaptive, mp4Only(collect(sd.optJSONArray("adaptiveFormats"))),
                        ua, "mp4 (video)", client, log);
            } catch (Throwable e) {
                log.line("YouTube (" + client + "): parse error " + e);
            }
        }
        out.addAll(muxed);
        out.addAll(adaptive);
        if (out.isEmpty()) {
            log.line("YouTube: no mp4 stream found");
        }
        return out;
    }

    private static List<JSONObject> collect(JSONArray arr) {
        List<JSONObject> out = new ArrayList<>();
        if (arr == null) {
            return out;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && o.optString("url").length() > 0) {
                out.add(o);
            }
        }
        return out;
    }

    private static List<JSONObject> mp4Only(List<JSONObject> list) {
        List<JSONObject> out = new ArrayList<>();
        for (JSONObject f : list) {
            if (f.optString("mimeType").startsWith("video/mp4")) {
                out.add(f);
            }
        }
        return out;
    }

    private static void addAll(List<Candidate> out, List<JSONObject> list, String ua, String kind,
                               String client, Log log) {
        List<JSONObject> sorted = new ArrayList<>(list);
        sorted.sort((a, b) -> score(b) - score(a));
        for (JSONObject f : sorted) {
            String url = f.optString("url");
            if (url.isEmpty()) {
                continue;
            }
            boolean dup = false;
            for (Candidate c : out) {
                if (c.url.equals(url)) {
                    dup = true;
                    break;
                }
            }
            if (dup) {
                continue;
            }
            String label = kind + " [" + client + "] itag=" + f.optInt("itag")
                    + " " + f.optString("qualityLabel", "?");
            out.add(new Candidate(url, ua, label));
            log.line("stream: " + label);
        }
    }

    private static int score(JSONObject f) {
        Matcher m = Pattern.compile("(\\d+)p").matcher(f.optString("qualityLabel"));
        int h = 0;
        if (m.find()) {
            try {
                h = Integer.parseInt(m.group(1));
            } catch (Exception ignored) {
            }
        }
        // muxed mp4 (regular, with audio) goes first
        if (f.optString("mimeType").contains("mp4a")) {
            return 200 + (h == 360 ? 10 : 0);
        }
        if (h == 360) {
            return 100;
        }
        if (h == 480) {
            return 90;
        }
        if (h == 240) {
            return 80;
        }
        if (h == 144) {
            return 70;
        }
        return 10;
    }

    public static String youTubeId(String input) {
        if (input == null) {
            return null;
        }
        String s = input.trim();
        if (!s.contains("youtu")) {
            return null;
        }
        for (Pattern p : ID_PATTERNS) {
            Matcher m = p.matcher(s);
            if (m.find()) {
                return m.group(1);
            }
        }
        return null;
    }

    private static String playerResponse(String videoId, String client, Log log) {
        boolean ios = "ios".equals(client);
        String ver = ios ? IOS_VER : ANDROID_VER;
        String ua = ios ? IOS_UA : ANDROID_UA;
        HttpURLConnection c = null;
        try {
            JSONObject ctx = new JSONObject()
                    .put("clientName", ios ? "IOS" : "ANDROID")
                    .put("clientVersion", ver)
                    .put("hl", "en")
                    .put("gl", "US")
                    .put("userAgent", ua);
            if (ios) {
                ctx.put("deviceMake", "Apple").put("deviceModel", "iPhone16,2")
                        .put("osName", "iPhone").put("osVersion", "18.3.2.22D82");
            } else {
                ctx.put("androidSdkVersion", 33).put("osName", "Android").put("osVersion", "13")
                        .put("deviceMake", "Google").put("deviceModel", "Pixel 7");
            }
            JSONObject body = new JSONObject()
                    .put("context", new JSONObject().put("client", ctx))
                    .put("videoId", videoId)
                    .put("contentCheckOk", true)
                    .put("racyCheckOk", true);

            c = (HttpURLConnection) new URL(PLAYER_URL).openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(15000);
            c.setReadTimeout(25000);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("User-Agent", ua);
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
            if (!ios) {
                c.setRequestProperty("X-Goog-Api-Format-Version", "1");
                c.setRequestProperty("X-YouTube-Client-Name", "3");
                c.setRequestProperty("X-YouTube-Client-Version", ANDROID_VER);
            }
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.toString().getBytes("UTF-8"));
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) {
                log.line("YouTube: HTTP " + code);
                return null;
            }
            StringBuilder sb = new StringBuilder();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                sb.append(new String(buf, 0, n, "UTF-8"));
            }
            in.close();
            log.line("YouTube (" + client + "): response " + code + " (" + sb.length() + " chars)");
            return sb.toString();
        } catch (Throwable e) {
            log.line("YouTube (" + client + "): network unavailable (" + e + ")");
            return null;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    /** Reuse a complete cached download only when it belongs to this exact input URL. */
    public static File cached(File dir, String source, Log log) {
        File dst = new File(dir, "stream.mp4");
        File marker = new File(dir, "stream.source");
        if (!dst.isFile() || dst.length() < 65536 || !marker.isFile()) {
            return null;
        }
        try (InputStream in = new FileInputStream(marker)) {
            byte[] bytes = new byte[(int) Math.min(marker.length(), 8192)];
            int total = 0;
            int n;
            while (total < bytes.length
                    && (n = in.read(bytes, total, bytes.length - total)) > 0) {
                total += n;
            }
            String saved = total <= 0 ? "" : new String(bytes, 0, total, "UTF-8");
            if (saved.equals(source.trim())) {
                log.line("video: using cache (" + (dst.length() / 1048576) + " MB)");
                return dst;
            }
        } catch (Throwable e) {
            log.line("video: cache check failed: " + e);
        }
        return null;
    }

    /**
     * Downloads the stream into the cache.
     * Phase 1: one plain GET without Range (some googlevideo edges reject Range
     * requests with 403). Phase 2: if that failed or was cut short, resume with
     * explicit Range chunks. Returns null if the file is too big or incomplete.
     */
    public static File download(Candidate cand, File dir, long maxBytes, String source, Log log,
                                int gen) {
        lastHttpCode = 0;
        File tmp = new File(dir, "stream.mp4.part");
        File dst = new File(dir, "stream.mp4");
        final long chunk = 2L * 1024 * 1024;
        long pos = 0;
        long total = -1;
        long nextLog = 8L * 1024 * 1024;
        final byte[] buf = new byte[65536];
        try {
            if (tmp.exists()) {
                tmp.delete();
            }
            try (OutputStream os = new FileOutputStream(tmp)) {
                boolean complete = false;
                boolean fullBodyRead = false;

                // ---- Phase 1: single GET, no Range ----
                HttpURLConnection c0 = null;
                try {
                    c0 = openFollowing(cand.url, cand.userAgent, null);
                    int code = c0.getResponseCode();
                    if (code == 200) {
                        total = c0.getContentLengthLong();
                        if (total > maxBytes) {
                            log.line("download: file " + (total / 1048576)
                                    + " MB exceeds limit, streaming instead");
                            return null;
                        }
                        if (total > 0) {
                            log.line("download: total " + (total / 1048576) + " MB");
                        }
                        InputStream in = c0.getInputStream();
                        try {
                            int n;
                            while ((n = in.read(buf)) > 0) {
                                os.write(buf, 0, n);
                                pos += n;
                                if (pos > maxBytes) {
                                    log.line("download: size limit exceeded");
                                    return null;
                                }
                                if (pos >= nextLog) {
                                    log.line("download: " + (pos / 1048576) + " MB"
                                            + (total > 0 ? " of " + (total / 1048576) : ""));
                                    nextLog += 8L * 1024 * 1024;
                                }
                                if (!MainActivity.isPumping(gen) || !MainActivity.isWorkerRunning()) {
                                    log.line("download: cancelled (session ended)");
                                    return null;
                                }
                            }
                        } finally {
                            in.close();
                        }
                        if (total > 0) {
                            complete = pos >= total;
                        } else {
                            complete = pos > 0; // unknown length, read to EOF
                        }
                    } else {
                        lastHttpCode = code;
                        String body = readErrorSnippet(c0);
                        log.line("download: single GET HTTP " + code
                                + (body.isEmpty() ? "" : " (" + body + ")")
                                + ", trying Range chunks");
                    }
                } catch (Throwable e) {
                    log.line("download: single GET error " + e + ", trying Range chunks");
                } finally {
                    if (c0 != null) {
                        c0.disconnect();
                    }
                }

                // ---- Phase 2: Range chunks from current pos ----
                while (!complete) {
                    if (!MainActivity.isPumping(gen) || !MainActivity.isWorkerRunning()) {
                        log.line("download: cancelled (session ended)");
                        return null;
                    }
                    HttpURLConnection c = null;
                    try {
                        c = openFollowing(cand.url, cand.userAgent,
                                "bytes=" + pos + "-" + (pos + chunk - 1));
                        int code = c.getResponseCode();
                        if (code == 200 && pos > 0) {
                            // Server ignores Range and sends the file from byte 0.
                            // Safe only if the first response was already the full
                            // body (200 from byte 0); otherwise the file is cut.
                            if (fullBodyRead) {
                                complete = true;
                                break;
                            }
                            lastHttpCode = code;
                            log.line("download: server ignores Range, file incomplete");
                            return null;
                        }
                        if (code != 200 && code != 206) {
                            lastHttpCode = code;
                            String body = readErrorSnippet(c);
                            log.line("download: HTTP " + code + " at byte " + pos
                                    + (body.isEmpty() ? "" : " (" + body + ")"));
                            return null;
                        }
                        if (code == 200 && pos == 0) {
                            fullBodyRead = true;
                        }
                        if (total < 0) {
                            total = parseTotal(c.getHeaderField("Content-Range"),
                                    c.getContentLengthLong());
                            if (total > maxBytes) {
                                log.line("download: file " + (total / 1048576)
                                        + " MB exceeds limit, streaming instead");
                                return null;
                            }
                            if (total > 0) {
                                log.line("download: total " + (total / 1048576) + " MB");
                            }
                        }
                        InputStream in = c.getInputStream();
                        int n;
                        long got = 0;
                        try {
                            while ((n = in.read(buf)) > 0) {
                                os.write(buf, 0, n);
                                pos += n;
                                got += n;
                                if (pos > maxBytes) {
                                    log.line("download: size limit exceeded");
                                    return null;
                                }
                                if (pos >= nextLog) {
                                    log.line("download: " + (pos / 1048576) + " MB"
                                            + (total > 0 ? " of " + (total / 1048576) : ""));
                                    nextLog += 8L * 1024 * 1024;
                                }
                                if (!MainActivity.isPumping(gen) || !MainActivity.isWorkerRunning()) {
                                    log.line("download: cancelled (session ended)");
                                    return null;
                                }
                            }
                        } finally {
                            in.close();
                        }
                        if (got == 0) {
                            // Connection closed without new bytes.
                            break;
                        }
                    } finally {
                        if (c != null) {
                            c.disconnect();
                        }
                    }
                    if (total > 0 && pos >= total) {
                        complete = true;
                        break;
                    }
                }
                if (total > 0 && pos < total) {
                    log.line("download: truncated at " + pos + " of " + total
                            + " bytes - file incomplete");
                    return null;
                }
                if (!complete && total <= 0 && pos <= 0) {
                    return null;
                }
                log.line("download: done " + (pos / 1024) + " KB");
                if (pos < 65536) {
                    return null;
                }
            }
            if (dst.exists() && !dst.delete()) {
                log.line("download: could not replace cache file");
            }
            if (!tmp.renameTo(dst)) {
                log.line("download: rename failed");
                return null;
            }
            File markerTmp = new File(dir, "stream.source.part");
            File marker = new File(dir, "stream.source");
            try (OutputStream out = new FileOutputStream(markerTmp)) {
                out.write(source.trim().getBytes("UTF-8"));
            } catch (Throwable e) {
                log.line("cache: failed to save source marker: " + e);
                return dst;
            }
            if (marker.exists()) {
                marker.delete();
            }
            if (!markerTmp.renameTo(marker)) {
                log.line("cache: failed to save source marker");
            }
            return dst;
        } catch (Throwable e) {
            log.line("download: error " + e);
            tmp.delete();
            return null;
        }
    }

    private static String readErrorSnippet(HttpURLConnection c) {
        try {
            InputStream es = c.getErrorStream();
            if (es == null) {
                return "";
            }
            return readSnippet(es, 300);
        } catch (Throwable e) {
            return "";
        }
    }

    private static String readSnippet(InputStream in, int max) {
        try {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[512];
            int n;
            while (bo.size() < max && (n = in.read(b)) > 0) {
                bo.write(b, 0, Math.min(n, max - bo.size()));
            }
            String s = bo.toString("UTF-8").replace('\n', ' ').replace('\r', ' ').trim();
            return s.length() > max ? s.substring(0, max) : s;
        } catch (Throwable e) {
            return "";
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * HttpURLConnection does not follow redirects between http and https, so
     * 301/302/303/307/308 are handled manually (up to 5 hops).
     * range == null means no Range header.
     */
    private static HttpURLConnection openFollowing(String url, String userAgent, String range)
            throws Exception {
        String current = url;
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", userAgent);
            c.setRequestProperty("Referer", "https://www.youtube.com/");
            if (range != null) {
                c.setRequestProperty("Range", range);
            }
            int code = c.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new java.io.IOException("redirect without Location");
                }
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            return c;
        }
        throw new java.io.IOException("too many redirects");
    }

    private static long parseTotal(String contentRange, long contentLength) {
        if (contentRange != null) {
            int slash = contentRange.lastIndexOf('/');
            if (slash > 0) {
                try {
                    return Long.parseLong(contentRange.substring(slash + 1).trim());
                } catch (Exception ignored) {
                }
            }
        }
        return contentLength;
    }
}
