package com.hypper.tv;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a link (YouTube / direct mp4) into a real video stream URL and can
 * download it into the app cache so frames are read from disk.
 *
 * YouTube: android/ios youtubei/v1/player clients return DASH mp4 URLs
 * (muxed itag 18 when available, otherwise adaptive video-only mp4); the
 * visionos client additionally returns an HLS master playlist, which is used
 * as a fallback when the DASH URLs are rejected (403) by googlevideo.
 */
public final class VideoResolver {

    public interface Log {
        void line(String msg);
    }

    public static final class Candidate {
        public final String url;
        public final String userAgent;
        public final String label;
        /** Expected file size for DASH formats (0 = unknown). */
        public final long contentLength;
        /** True if url is an HLS master playlist (m3u8). */
        public final boolean hls;
        /** Video duration in seconds (for HLS variant size estimation, 0 = unknown). */
        public final long durationSec;

        Candidate(String url, String userAgent, String label, long contentLength, boolean hls,
                  long durationSec) {
            this.url = url;
            this.userAgent = userAgent;
            this.label = label;
            this.contentLength = contentLength;
            this.hls = hls;
            this.durationSec = durationSec;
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
    /** HLS fallback client (returns hlsManifestUrl). */
    private static final String VISIONOS_VER = "1.02";
    private static final String VISIONOS_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 "
                    + "(KHTML, like Gecko) Version/26.0 Safari/605.1.15";
    /** Second HLS fallback client (H.264/mp4a only, returns hlsManifestUrl). */
    private static final String PRODUCER_VER = "0.147.945";
    private static final String PRODUCER_UA =
            "com.google.ios.youtubeproducer/" + PRODUCER_VER
                    + " (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)";
    /** Browser UA for the watch page (returns muxed itag 18 with a direct URL). */
    private static final String IOS_SAFARI_UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_3_2 like Mac OS X) "
                    + "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.3 Mobile/15E148 Safari/604.1";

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
        String lower = s.toLowerCase();
        boolean looksYouTube = s.contains("youtu");
        String videoId = youTubeId(s);
        if (videoId == null) {
            if (looksYouTube) {
                // YouTube link without a video ID (playlist/channel/page):
                // downloading it as a "direct mp4" would just fetch HTML.
                log.line("YouTube: could not extract video ID from link");
                return out;
            }
            if (lower.contains(".m3u8")) {
                log.line("direct HLS link");
                out.add(new Candidate(input, "Mozilla/5.0", "direct hls", 0, true, 0));
                return out;
            }
            log.line("direct link, downloading as is");
            out.add(new Candidate(input, "Mozilla/5.0", "direct link", 0, false, 0));
            return out;
        }
        log.line("YouTube id: " + videoId + " - resolving direct stream");
        // Collect from all clients: if one client's URLs are rejected (403),
        // the other clients' URLs are still tried. Muxed formats go first,
        // HLS last (it works when DASH URLs are limited to a partial range).
        List<Candidate> muxed = new ArrayList<>();
        List<Candidate> adaptive = new ArrayList<>();
        List<Candidate> hls = new ArrayList<>();
        // visitorData from the watch page first: the player API is less likely
        // to answer LOGIN_REQUIRED ("confirm you're not a bot") when it is sent.
        String visitorData = fetchVisitorData(videoId, log);
        long durationSec = 0;
        boolean botCheck = false;
        for (String client : new String[]{"android", "ios", "visionos", "ios_producer"}) {
            try {
                boolean hlsClient = "visionos".equals(client) || "ios_producer".equals(client);
                String body = playerResponse(videoId, client, visitorData, log);
                if (body == null) {
                    continue;
                }
                JSONObject j = new JSONObject(body);
                JSONObject rc = j.optJSONObject("responseContext");
                if (rc != null) {
                    String vd = rc.optString("visitorData");
                    if (vd != null && !vd.isEmpty()) {
                        visitorData = vd;
                    }
                }
                JSONObject vdet = j.optJSONObject("videoDetails");
                if (vdet != null) {
                    long d = vdet.optLong("lengthSeconds", 0);
                    if (d > 0) {
                        durationSec = d;
                    }
                }
                JSONObject ps = j.optJSONObject("playabilityStatus");
                String status = ps == null ? "" : ps.optString("status");
                if (!"OK".equals(status)) {
                    String reason = ps == null ? "" : ps.optString("reason");
                    if ("LOGIN_REQUIRED".equals(status) && reason.contains("not a bot")) {
                        botCheck = true;
                    }
                    log.line("YouTube (" + client + "): " + status + " " + reason);
                    continue;
                }
                JSONObject sd = j.optJSONObject("streamingData");
                if (sd == null) {
                    continue;
                }
                if (hlsClient) {
                    String hlsUrl = sd.optString("hlsManifestUrl");
                    if (hlsUrl != null && !hlsUrl.isEmpty()) {
                        String hlsUa = "visionos".equals(client) ? VISIONOS_UA : PRODUCER_UA;
                        hls.add(new Candidate(hlsUrl, hlsUa, "hls [" + client + "]", 0, true,
                                durationSec));
                        log.line("stream: hls [" + client + "]");
                    }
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
        out.addAll(hls);
        if (out.isEmpty()) {
            if (botCheck) {
                log.line("YouTube: this network is flagged by YouTube (bot check); "
                        + "switch network (mobile data / VPN) or try again later");
            } else {
                log.line("YouTube: no mp4 stream found");
            }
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
            long clen = f.optLong("contentLength", 0);
            String label = kind + " [" + client + "] itag=" + f.optInt("itag")
                    + " " + f.optString("qualityLabel", "?");
            out.add(new Candidate(url, ua, label, clen, false, 0));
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

    /** visitorData from the watch page (needed by the visionos client). */
    private static String fetchVisitorData(String videoId, Log log) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("https://www.youtube.com/watch?v=" + videoId)
                    .openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", VISIONOS_UA);
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
            if (c.getResponseCode() != 200) {
                return null;
            }
            String html = readAll(c.getInputStream());
            Matcher m = Pattern.compile("\"visitorData\":\"([^\"]+)\"").matcher(html);
            if (m.find()) {
                return m.group(1);
            }
        } catch (Throwable e) {
            log.line("YouTube: visitorData fetch failed (" + e + ")");
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
        return null;
    }

    private static String playerResponse(String videoId, String client, String visitorData,
                                         Log log) {
        boolean ios = "ios".equals(client);
        boolean visionos = "visionos".equals(client);
        boolean producer = "ios_producer".equals(client);
        String ver = visionos ? VISIONOS_VER
                : (producer ? PRODUCER_VER : (ios ? IOS_VER : ANDROID_VER));
        String ua = visionos ? VISIONOS_UA
                : (producer ? PRODUCER_UA : (ios ? IOS_UA : ANDROID_UA));
        HttpURLConnection c = null;
        try {
            JSONObject ctx = new JSONObject()
                    .put("clientName", visionos ? "VISIONOS"
                            : (producer ? "IOS_PRODUCER" : (ios ? "IOS" : "ANDROID")))
                    .put("clientVersion", ver)
                    .put("hl", "en")
                    .put("gl", "US")
                    .put("userAgent", ua);
            if (visitorData != null && !visitorData.isEmpty()) {
                ctx.put("visitorData", visitorData);
            }
            if (visionos) {
                ctx.put("deviceMake", "Apple").put("deviceModel", "RealityDevice17,1")
                        .put("osName", "visionOS").put("osVersion", "26.5.23O471");
            } else if (ios || producer) {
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
            if (visionos) {
                c.setRequestProperty("X-YouTube-Client-Name", "101");
                c.setRequestProperty("X-YouTube-Client-Version", VISIONOS_VER);
            } else if (producer) {
                c.setRequestProperty("X-YouTube-Client-Name", "92");
                c.setRequestProperty("X-YouTube-Client-Version", PRODUCER_VER);
            } else if (!ios) {
                c.setRequestProperty("X-Goog-Api-Format-Version", "1");
                c.setRequestProperty("X-YouTube-Client-Name", "3");
                c.setRequestProperty("X-YouTube-Client-Version", ANDROID_VER);
            }
            if (visitorData != null && !visitorData.isEmpty()) {
                c.setRequestProperty("X-Goog-Visitor-Id", visitorData);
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
            String text = readAll(in);
            log.line("YouTube (" + client + "): response " + code + " (" + text.length() + " chars)");
            return text;
        } catch (Throwable e) {
            log.line("YouTube (" + client + "): network unavailable (" + e + ")");
            return null;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    private static String readAll(InputStream in) throws Exception {
        try {
            StringBuilder sb = new StringBuilder();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                sb.append(new String(buf, 0, n, "UTF-8"));
            }
            return sb.toString();
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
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
     * DASH: one plain GET without Range first (some googlevideo edges reject
     * Range requests with 403); if that fails for a YouTube DASH URL the
     * candidate is dropped quickly (googlevideo may only serve a partial byte
     * range for it) and the next candidate (HLS) is tried. Direct links fall
     * back to explicit Range chunks.
     * HLS: master playlist -> best avc1 variant -> all segments concatenated.
     */
    public static File download(Candidate cand, File dir, long maxBytes, String source, Log log,
                                int gen) {
        lastHttpCode = 0;
        File tmp = new File(dir, "stream.mp4.part");
        File dst = new File(dir, "stream.mp4");
        final long chunk = 2L * 1024 * 1024;
        long pos = 0;
        long total = cand.contentLength > 0 ? cand.contentLength : -1;
        long nextLog = 8L * 1024 * 1024;
        final byte[] buf = new byte[65536];
        try {
            if (tmp.exists()) {
                tmp.delete();
            }
            if (total > maxBytes) {
                log.line("download: file " + (total / 1048576)
                        + " MB exceeds limit, streaming instead");
                return null;
            }
            try (OutputStream os = new FileOutputStream(tmp)) {
                boolean complete = false;
                if (cand.hls) {
                    long n = downloadHls(cand, os, maxBytes, log, gen);
                    if (n < 0) {
                        return null;
                    }
                    pos = n;
                    complete = true;
                } else {
                    boolean fullBodyRead = false;
                    boolean got200 = false;

                    // ---- Phase 1: single GET, no Range ----
                    HttpURLConnection c0 = null;
                    try {
                        c0 = openFollowing(cand.url, cand.userAgent, null);
                        int code = c0.getResponseCode();
                        if (code == 200) {
                            got200 = true;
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
                                    if (!MainActivity.isPumping(gen)
                                            || !MainActivity.isWorkerRunning()) {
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
                                    + (body.isEmpty() ? "" : " (" + body + ")"));
                        }
                    } catch (Throwable e) {
                        log.line("download: single GET error " + e);
                    } finally {
                        if (c0 != null) {
                            c0.disconnect();
                        }
                    }

                    // YouTube DASH URLs that reject a plain GET are usually
                    // limited to a partial byte range: don't waste time on
                    // Range chunks, move on to the next candidate (HLS).
                    if (!got200 && cand.contentLength > 0) {
                        log.line("download: DASH URL rejected, next candidate");
                        return null;
                    }

                    // ---- Phase 2: Range chunks from current pos (direct links / resume) ----
                    while (!complete) {
                        if (!MainActivity.isPumping(gen) || !MainActivity.isWorkerRunning()) {
                            log.line("download: cancelled (session ended)");
                            return null;
                        }
                        if (total > 0 && pos >= total) {
                            complete = true;
                            break;
                        }
                        long end = total > 0 ? Math.min(pos + chunk - 1, total - 1)
                                : (pos + chunk - 1);
                        HttpURLConnection c = null;
                        try {
                            c = openFollowing(cand.url, cand.userAgent,
                                    "bytes=" + pos + "-" + end);
                            int code = c.getResponseCode();
                            if (code == 200 && pos > 0) {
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
                                    if (!MainActivity.isPumping(gen)
                                            || !MainActivity.isWorkerRunning()) {
                                        log.line("download: cancelled (session ended)");
                                        return null;
                                    }
                                }
                            } finally {
                                in.close();
                            }
                            if (got == 0) {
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

    /**
     * HLS download: master playlist -> best H.264 variant -> all segments
     * concatenated into the output stream. Returns bytes written or -1.
     */
    private static long downloadHls(Candidate cand, OutputStream os, long maxBytes, Log log,
                                    int gen) {
        String master = fetchText(cand.url, cand.userAgent, log);
        if (master == null) {
            return -1;
        }
        String bestUrl = null;
        int bestHeight = -1;
        long bestBandwidth = -1;
        long bestEst = Long.MAX_VALUE;
        boolean haveEligible = false;
        boolean bestIsAvc = false;
        String[] lines = master.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.startsWith("#EXT-X-STREAM-INF:")) {
                continue;
            }
            String url = null;
            for (int k = i + 1; k < lines.length; k++) {
                String l = lines[k].trim();
                if (l.isEmpty()) {
                    continue;
                }
                if (!l.startsWith("#")) {
                    url = l;
                    break;
                }
            }
            if (url == null) {
                continue;
            }
            int h = 0;
            Matcher rm = Pattern.compile("RESOLUTION=(\\d+)x(\\d+)").matcher(line);
            if (rm.find()) {
                try {
                    h = Integer.parseInt(rm.group(2));
                } catch (Exception ignored) {
                }
            }
            long bw = 0;
            Matcher bm = Pattern.compile("BANDWIDTH=(\\d+)").matcher(line);
            if (bm.find()) {
                try {
                    bw = Long.parseLong(bm.group(1));
                } catch (Exception ignored) {
                }
            }
            boolean avc = line.contains("avc1");
            // Estimated size from the playlist bandwidth and video duration.
            long est = (cand.durationSec > 0 && bw > 0)
                    ? bw * cand.durationSec / 8 : -1;
            boolean fits;
            if (est >= 0) {
                fits = est <= maxBytes * 95 / 100;
            } else {
                // Unknown duration: prefer moderate bitrate variants.
                fits = bw > 0 && bw <= 1500000;
            }
            boolean eligible = avc && fits;
            boolean better;
            if (eligible != haveEligible) {
                better = eligible;
            } else if (eligible) {
                better = h > bestHeight || (h == bestHeight && bw > bestBandwidth);
            } else {
                // No eligible variant yet: keep the smallest avc1 one.
                long myEst = est >= 0 ? est : bw;
                better = bestUrl == null
                        || (avc && !bestIsAvc)
                        || (avc && bestIsAvc && myEst < bestEst);
            }
            if (better) {
                haveEligible = eligible;
                bestUrl = resolveUrl(cand.url, url);
                bestHeight = h;
                bestBandwidth = bw;
                bestEst = est >= 0 ? est : bw;
                bestIsAvc = avc;
            }
        }
        String media;
        if (bestUrl == null) {
            // Direct media playlist (no master variants).
            bestUrl = cand.url;
            media = master;
        } else {
            log.line("hls: variant " + bestHeight + "p"
                    + (bestEst > 0 ? " ~" + (bestEst / 1048576) + " MB" : ""));
            media = fetchText(bestUrl, cand.userAgent, log);
            if (media == null) {
                return -1;
            }
        }
        List<String> segs = new ArrayList<>();
        for (String raw : media.split("\n")) {
            String l = raw.trim();
            if (l.isEmpty()) {
                continue;
            }
            if (l.startsWith("#")) {
                if (l.startsWith("#EXT-X-MAP:")) {
                    Matcher mm = Pattern.compile("URI=\"([^\"]+)\"").matcher(l);
                    if (mm.find()) {
                        segs.add(resolveUrl(bestUrl, mm.group(1)));
                    }
                }
                continue;
            }
            segs.add(resolveUrl(bestUrl, l));
        }
        if (segs.isEmpty()) {
            log.line("hls: no segments in variant playlist");
            return -1;
        }
        log.line("hls: " + segs.size() + " segments");
        long pos = 0;
        long nextLog = 8L * 1024 * 1024;
        byte[] buf = new byte[65536];
        try {
            for (int i = 0; i < segs.size(); i++) {
                if (!MainActivity.isPumping(gen) || !MainActivity.isWorkerRunning()) {
                    log.line("download: cancelled (session ended)");
                    return -1;
                }
                HttpURLConnection c = null;
                try {
                    c = openFollowing(segs.get(i), cand.userAgent, null);
                    int code = c.getResponseCode();
                    if (code != 200 && code != 206) {
                        lastHttpCode = code;
                        String body = readErrorSnippet(c);
                        log.line("hls: HTTP " + code + " on segment " + (i + 1) + "/"
                                + segs.size() + (body.isEmpty() ? "" : " (" + body + ")"));
                        return -1;
                    }
                    InputStream in = c.getInputStream();
                    try {
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            os.write(buf, 0, n);
                            pos += n;
                            if (pos > maxBytes) {
                                log.line("download: size limit exceeded");
                                return -1;
                            }
                            if (pos >= nextLog) {
                                log.line("download: " + (pos / 1048576) + " MB");
                                nextLog += 8L * 1024 * 1024;
                            }
                            if (!MainActivity.isPumping(gen) || !MainActivity.isWorkerRunning()) {
                                log.line("download: cancelled (session ended)");
                                return -1;
                            }
                        }
                    } finally {
                        in.close();
                    }
                } finally {
                    if (c != null) {
                        c.disconnect();
                    }
                }
            }
        } catch (Throwable e) {
            log.line("hls: segment error " + e);
            return -1;
        }
        return pos;
    }

    private static String fetchText(String url, String userAgent, Log log) {
        HttpURLConnection c = null;
        try {
            c = openFollowing(url, userAgent, null);
            int code = c.getResponseCode();
            if (code != 200) {
                lastHttpCode = code;
                String body = readErrorSnippet(c);
                log.line("hls: HTTP " + code + " on playlist"
                        + (body.isEmpty() ? "" : " (" + body + ")"));
                return null;
            }
            return readAll(c.getInputStream());
        } catch (Throwable e) {
            log.line("hls: playlist error " + e);
            return null;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    private static String resolveUrl(String base, String ref) {
        try {
            return new URL(new URL(base), ref).toString();
        } catch (Throwable e) {
            return ref;
        }
    }

    /**
     * Own YouTube parser: watch page HTML -> ytInitialPlayerResponse ->
     * player JS -> solve n/sig challenges (YtSolver/WebView) -> direct URLs.
     * Works when the player API is bot-checked, because the watch page is a
     * normal web request. Returns candidates (muxed first, then adaptive mp4).
     */
    public static List<Candidate> resolveOwn(String input, File cacheDir, Log log) {
        List<Candidate> out = new ArrayList<>();
        String videoId = youTubeId(input);
        if (videoId == null) {
            return out;
        }
        long t0 = System.currentTimeMillis();
        String html;
        HttpURLConnection c = null;
        try {
            c = openFollowing("https://www.youtube.com/watch?v=" + videoId + "&hl=en&gl=US",
                    IOS_SAFARI_UA, null);
            int code = c.getResponseCode();
            if (code != 200) {
                log.line("own parser: watch page HTTP " + code);
                return out;
            }
            html = readAll(c.getInputStream());
        } catch (Throwable e) {
            log.line("own parser: watch page error " + e);
            return out;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
        log.line("own parser: watch page " + (html.length() / 1024) + " KB in "
                + (System.currentTimeMillis() - t0) + " ms");
        String prJson = extractJsonAfter(html, "ytInitialPlayerResponse");
        if (prJson == null) {
            log.line("own parser: ytInitialPlayerResponse not found");
            return out;
        }
        JSONObject pr;
        try {
            pr = new JSONObject(prJson);
        } catch (Throwable e) {
            log.line("own parser: player response parse error " + e);
            return out;
        }
        JSONObject ps = pr.optJSONObject("playabilityStatus");
        String status = ps == null ? "" : ps.optString("status");
        if (!"OK".equals(status)) {
            log.line("own parser: playability " + status + " "
                    + (ps == null ? "" : ps.optString("reason")));
            return out;
        }
        JSONObject sd = pr.optJSONObject("streamingData");
        if (sd == null) {
            log.line("own parser: no streamingData");
            return out;
        }
        String jsUrl = null;
        Matcher jm = Pattern.compile("\"jsUrl\":\"([^\"]+)\"").matcher(html);
        if (jm.find()) {
            jsUrl = jm.group(1).replace("\\/", "/");
            if (jsUrl.startsWith("/")) {
                jsUrl = "https://www.youtube.com" + jsUrl;
            }
        }
        List<JSONObject> fmts = new ArrayList<>();
        fmts.addAll(collect(sd.optJSONArray("formats")));
        fmts.addAll(collect(sd.optJSONArray("adaptiveFormats")));
        List<String> nList = new ArrayList<>();
        List<String> sigList = new ArrayList<>();
        for (JSONObject f : fmts) {
            String sc = f.optString("signatureCipher");
            if (!sc.isEmpty()) {
                Map<String, String> q = parseQuery(sc);
                String s = q.get("s");
                if (s != null && !s.isEmpty() && !sigList.contains(s)) {
                    sigList.add(s);
                }
            }
            String u = f.optString("url");
            if (!u.isEmpty()) {
                String n = parseQuery(queryOf(u)).get("n");
                if (n != null && !n.isEmpty() && !nList.contains(n)) {
                    nList.add(n);
                }
            }
        }
        Map<String, String> nMap = new HashMap<>();
        Map<String, String> sigMap = new HashMap<>();
        if ((!nList.isEmpty() || !sigList.isEmpty()) && jsUrl != null) {
            long t1 = System.currentTimeMillis();
            String playerJs = loadPlayerJs(jsUrl, cacheDir, log);
            if (playerJs == null) {
                log.line("own parser: player JS unavailable");
                return out;
            }
            StringBuilder req = new StringBuilder("[");
            if (!nList.isEmpty()) {
                req.append("{\"type\":\"n\",\"challenges\":").append(toJsonArray(nList)).append("}");
            }
            if (!sigList.isEmpty()) {
                if (req.length() > 1) {
                    req.append(",");
                }
                req.append("{\"type\":\"sig\",\"challenges\":").append(toJsonArray(sigList)).append("}");
            }
            req.append("]");
            String reqStr = req.toString();
            String preName = "player_" + Integer.toHexString(jsUrl.hashCode()) + ".pre.js";
            String pre = readCache(cacheDir, preName);
            String res = null;
            if (pre != null) {
                long tp = System.currentTimeMillis();
                res = YtSolver.solve(MainActivity.currentActivity(), jsUrl, "", pre, reqStr);
                if (res != null) {
                    try {
                        JSONObject rj = new JSONObject(res);
                        if ("error".equals(rj.optString("type"))) {
                            res = null;
                        }
                    } catch (Throwable e) {
                        res = null;
                    }
                }
                if (res != null) {
                    log.line("own parser: solved with cached player in "
                            + (System.currentTimeMillis() - tp) + " ms");
                }
            }
            if (res == null) {
                res = YtSolver.solve(MainActivity.currentActivity(), jsUrl, playerJs, null, reqStr);
            }
            if (res == null) {
                log.line("own parser: JS solver unavailable");
                return out;
            }
            try {
                JSONObject rj = new JSONObject(res);
                if ("error".equals(rj.optString("type"))) {
                    log.line("own parser: solver error " + rj.optString("error"));
                    return out;
                }
                String pp = rj.optString("preprocessed_player");
                if (pp != null && pp.length() > 100000) {
                    writeCache(cacheDir, preName, pp);
                }
                org.json.JSONArray responses = rj.optJSONArray("responses");
                if (responses != null) {
                    for (int i = 0; i < responses.length(); i++) {
                        JSONObject r = responses.optJSONObject(i);
                        if (r == null) {
                            continue;
                        }
                        JSONObject data = r.optJSONObject("data");
                        if (data == null) {
                            continue;
                        }
                        Map<String, String> target = "sig".equals(r.optString("type"))
                                ? sigMap : nMap;
                        java.util.Iterator<String> it = data.keys();
                        while (it.hasNext()) {
                            String k = it.next();
                            target.put(k, data.optString(k));
                        }
                    }
                }
            } catch (Throwable e) {
                log.line("own parser: solver result parse error " + e);
                return out;
            }
            log.line("own parser: solved n=" + nMap.size() + " sig=" + sigMap.size()
                    + " in " + (System.currentTimeMillis() - t1) + " ms");
        }
        List<JSONObject> muxed = new ArrayList<>();
        List<JSONObject> adaptive = new ArrayList<>();
        Map<JSONObject, String> finalUrl = new HashMap<>();
        for (JSONObject f : fmts) {
            String mime = f.optString("mimeType");
            if (!mime.startsWith("video/mp4")) {
                continue;
            }
            String u;
            String sc = f.optString("signatureCipher");
            if (!sc.isEmpty()) {
                Map<String, String> q = parseQuery(sc);
                String base = q.get("url");
                String s = q.get("s");
                String sp = q.get("sp");
                if (base == null || s == null || sp == null) {
                    continue;
                }
                String sig = sigMap.get(s);
                if (sig == null) {
                    continue;
                }
                u = base + (base.contains("?") ? "&" : "?") + sp + "=" + enc(sig);
            } else {
                u = f.optString("url");
                if (u.isEmpty()) {
                    continue;
                }
            }
            String n = parseQuery(queryOf(u)).get("n");
            if (n != null && nMap.containsKey(n)) {
                u = replaceQueryParam(u, "n", nMap.get(n));
            }
            finalUrl.put(f, u);
            if (mime.contains("mp4a")) {
                muxed.add(f);
            } else {
                adaptive.add(f);
            }
        }
        adaptive.sort((a, b) -> score(b) - score(a));
        for (JSONObject f : muxed) {
            addOwn(out, f, finalUrl.get(f), log);
        }
        for (JSONObject f : adaptive) {
            addOwn(out, f, finalUrl.get(f), log);
        }
        return out;
    }

    private static void addOwn(List<Candidate> out, JSONObject f, String url, Log log) {
        if (url == null) {
            return;
        }
        long clen = f.optLong("contentLength", 0);
        String label = "watch [own] itag=" + f.optInt("itag") + " "
                + f.optString("qualityLabel", "?");
        out.add(new Candidate(url, IOS_SAFARI_UA, label, clen, false, 0));
        log.line("stream: " + label);
    }

    private static String loadPlayerJs(String jsUrl, File cacheDir, Log log) {
        String name = "player_" + Integer.toHexString(jsUrl.hashCode()) + ".js";
        File f = cacheDir == null ? null : new File(cacheDir, name);
        if (f != null && f.isFile() && f.length() > 100000) {
            try (InputStream in = new FileInputStream(f)) {
                return readAll(in);
            } catch (Throwable ignored) {
            }
        }
        HttpURLConnection c = null;
        try {
            c = openFollowing(jsUrl, IOS_SAFARI_UA, null);
            if (c.getResponseCode() != 200) {
                log.line("own parser: player JS HTTP " + c.getResponseCode());
                return null;
            }
            String js = readAll(c.getInputStream());
            if (f != null && js.length() > 100000) {
                try (OutputStream os = new FileOutputStream(f)) {
                    os.write(js.getBytes("UTF-8"));
                } catch (Throwable ignored) {
                }
            }
            return js;
        } catch (Throwable e) {
            log.line("own parser: player JS error " + e);
            return null;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    private static String readCache(File dir, String name) {
        if (dir == null) {
            return null;
        }
        File f = new File(dir, name);
        if (!f.isFile() || f.length() < 1000) {
            return null;
        }
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        } catch (Throwable e) {
            return null;
        }
    }

    private static void writeCache(File dir, String name, String data) {
        if (dir == null) {
            return;
        }
        try (OutputStream os = new FileOutputStream(new File(dir, name))) {
            os.write(data.getBytes("UTF-8"));
        } catch (Throwable ignored) {
        }
    }

    private static String toJsonArray(List<String> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(",");
            }
            sb.append(JSONObject.quote(list.get(i)));
        }
        return sb.append("]").toString();
    }

    /** Extracts the JSON object assigned to marker (e.g. ytInitialPlayerResponse = {...}). */
    private static String extractJsonAfter(String html, String marker) {
        int from = 0;
        while (true) {
            int m = html.indexOf(marker, from);
            if (m < 0) {
                return null;
            }
            int i = m + marker.length();
            while (i < html.length() && Character.isWhitespace(html.charAt(i))) {
                i++;
            }
            if (i < html.length() && (html.charAt(i) == '=' || html.charAt(i) == ':')) {
                i++;
                while (i < html.length() && Character.isWhitespace(html.charAt(i))) {
                    i++;
                }
            }
            if (i < html.length() && html.charAt(i) == '{') {
                String obj = scanBalanced(html, i);
                if (obj != null) {
                    return obj;
                }
            }
            from = m + marker.length();
        }
    }

    private static String scanBalanced(String html, int start) {
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = start; i < html.length(); i++) {
            char ch = html.charAt(i);
            if (inStr) {
                if (esc) {
                    esc = false;
                } else if (ch == '\\') {
                    esc = true;
                } else if (ch == '"') {
                    inStr = false;
                }
                continue;
            }
            if (ch == '"') {
                inStr = true;
            } else if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth == 0) {
                    return html.substring(start, i + 1);
                }
            }
        }
        return null;
    }

    private static String queryOf(String url) {
        int q = url.indexOf('?');
        if (q < 0) {
            return "";
        }
        String s = url.substring(q + 1);
        int h = s.indexOf('#');
        return h >= 0 ? s.substring(0, h) : s;
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> out = new HashMap<>();
        if (query == null) {
            return out;
        }
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                out.put(URLDecoder.decode(k, "UTF-8"), URLDecoder.decode(v, "UTF-8"));
            } catch (Throwable ignored) {
                out.put(k, v);
            }
        }
        return out;
    }

    private static String replaceQueryParam(String url, String key, String newVal) {
        int q = url.indexOf('?');
        if (q < 0) {
            return url;
        }
        String base = url.substring(0, q);
        String query = url.substring(q + 1);
        String[] parts = query.split("&");
        StringBuilder sb = new StringBuilder();
        boolean replaced = false;
        for (String p : parts) {
            if (sb.length() > 0) {
                sb.append("&");
            }
            int eq = p.indexOf('=');
            String k = eq >= 0 ? p.substring(0, eq) : p;
            if (k.equals(key)) {
                sb.append(k).append("=").append(enc(newVal));
                replaced = true;
            } else {
                sb.append(p);
            }
        }
        if (!replaced) {
            sb.append("&").append(key).append("=").append(enc(newVal));
        }
        return base + "?" + sb;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Throwable e) {
            return s;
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
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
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
