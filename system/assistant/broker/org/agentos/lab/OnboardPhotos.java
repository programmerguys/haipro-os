package org.agentos.lab;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.SystemClock;
import android.text.Html;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Locale;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONObject;

/** In-memory Commons search. Only called on a worker thread for a query supplied by the agent. */
final class OnboardPhotos {
    private static final String USER_AGENT =
            "HaiProOS-OnboardPhotoBot/1.0 (https://github.com/programmerguys/haipro-os)";
    private static final String SEARCH = "https://commons.wikimedia.org/w/api.php"
            + "?action=query&format=json&formatversion=2&generator=search&gsrnamespace=6&gsrlimit=10"
            + "&prop=imageinfo&iiprop=url%7Cmime%7Cextmetadata&iiurlwidth=960"
            + "&iiextmetadatafilter=Artist%7CLicenseShortName%7CLicenseUrl%7CRestrictions&gsrsearch=";
    private static final String JPEG = "data:image/jpeg;base64,";
    private static final int MAX_CHARS = 130_000;

    private OnboardPhotos() {}

    static JSONArray search(String query) throws Exception {
        JSONArray result = new JSONArray();
        if (query == null || query.isBlank() || query.length() > 240) return result;
        long deadline = SystemClock.elapsedRealtime() + 20_000;
        URI api = URI.create(SEARCH + URLEncoder.encode(query.trim() + " filetype:bitmap", "UTF-8"));
        JSONObject response = request(api, deadline);
        if (response.has("error")) {
            JSONObject error = response.optJSONObject("error");
            if (error != null && "cirrussearch-too-busy-error".equals(error.optString("code"))) {
                Thread.sleep(1500);
                response = request(api, deadline);
            }
            if (response.has("error")) throw new IOException("Commons search unavailable");
        }
        JSONObject data = response.optJSONObject("query");
        JSONArray pages = data == null ? null : data.optJSONArray("pages");
        if (pages == null) return result;
        var candidates = new ArrayList<JSONObject>();
        for (int i = 0; i < pages.length(); i++) {
            JSONObject page = pages.optJSONObject(i);
            if (page != null) candidates.add(page);
        }
        candidates.sort(Comparator.comparingInt(OnboardPhotos::licenseRank)
                .thenComparingInt(page -> page.optInt("index", Integer.MAX_VALUE)));
        for (JSONObject page : candidates) {
            if (result.length() == 5 || SystemClock.elapsedRealtime() >= deadline
                    || Thread.currentThread().isInterrupted()) break;
            JSONObject info = info(page);
            int rank = licenseRank(page);
            if (info == null || rank == 3 || !"image/jpeg".equals(info.optString("mime"))
                    || !field(info, "Restrictions").isEmpty()) continue;
            String author = field(info, "Artist");
            String license = field(info, "LicenseShortName");
            String licenseUrl = field(info, "LicenseUrl").replaceFirst("^http://", "https://");
            String expected;
            if (rank > 0) {
                if (author.isEmpty()) continue;
                expected = "https://creativecommons.org/licenses/"
                        + license.substring(3).toLowerCase(Locale.ROOT).replace(' ', '/');
            } else {
                expected = "https://creativecommons.org/publicdomain/"
                        + (license.startsWith("CC0") ? "zero" : "mark") + "/1.0";
            }
            if (!licenseUrl.equals(expected) && !licenseUrl.equals(expected + "/")) continue;
            String source = info.optString("descriptionurl");
            String title = plain(page.optString("title").replaceFirst("^File:", ""));
            if (!source.startsWith("https://commons.wikimedia.org/wiki/File:") || source.length() > 1024
                    || title.isEmpty() || title.length() > 240 || author.length() > 180) continue;
            try {
                URI thumb = URI.create(info.optString("thumburl"));
                if (!"https".equals(thumb.getScheme()) || thumb.getRawPath() == null
                        || !("thumb.wikimedia.org".equals(thumb.getRawAuthority())
                        || ("upload.wikimedia.org".equals(thumb.getRawAuthority())
                        && thumb.getRawPath().startsWith("/wikipedia/commons/thumb/")))) continue;
                JSONObject photo = encode(download(thumb, 1_500_000, deadline));
                if (photo == null) continue;
                result.put(photo.put("id", "p" + (result.length() + 1)).put("title", title)
                        .put("source", source).put("author", author).put("license", license)
                        .put("licenseUrl", licenseUrl));
            } catch (IOException | IllegalArgumentException unavailable) {
                // A missing thumbnail must not invalidate other results.
            }
        }
        return result;
    }

    private static JSONObject request(URI api, long deadline) throws Exception {
        return new JSONObject(new String(download(api, 512_000, deadline), StandardCharsets.UTF_8));
    }

    private static JSONObject info(JSONObject page) {
        JSONArray images = page.optJSONArray("imageinfo");
        return images == null ? null : images.optJSONObject(0);
    }

    private static int licenseRank(JSONObject page) {
        String license = field(info(page), "LicenseShortName");
        if (license.matches("CC0( 1\\.0)?|PDM( 1\\.0)?|Public domain")) return 0;
        if (license.matches("CC BY(-SA)? (1\\.0|2\\.0|2\\.5|3\\.0|4\\.0)")) {
            return license.startsWith("CC BY-SA") ? 2 : 1;
        }
        return 3;
    }

    private static String field(JSONObject info, String name) {
        JSONObject metadata = info == null ? null : info.optJSONObject("extmetadata");
        JSONObject field = metadata == null ? null : metadata.optJSONObject(name);
        return field == null ? "" : plain(field.optString("value"));
    }

    private static String plain(String value) {
        if (value.length() > 8192) return "";
        if (value.indexOf('<') >= 0 || value.indexOf('&') >= 0) {
            value = Html.fromHtml(value, Html.FROM_HTML_MODE_COMPACT).toString();
        }
        return value.replaceAll("[\\p{Cc}\\p{Cf}\\s<>]+", " ").trim();
    }

    private static byte[] download(URI uri, int limit, long deadline) throws IOException {
        long remaining = deadline - SystemClock.elapsedRealtime();
        if (remaining <= 0) throw new IOException("Commons search timed out");
        HttpsURLConnection conn = (HttpsURLConnection) uri.toURL().openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setUseCaches(false);
        conn.setConnectTimeout((int) Math.min(4000, remaining));
        conn.setReadTimeout((int) Math.min(5000, remaining));
        conn.setRequestProperty("User-Agent", USER_AGENT);
        try {
            int status = conn.getResponseCode();
            if (status != 200) throw new IOException("Commons HTTP " + status);
            if (conn.getContentLengthLong() > limit) throw new IOException("Commons response too large");
            try (InputStream input = conn.getInputStream()) {
                var bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[16384];
                for (int n; (n = input.read(buffer)) != -1;) {
                    if (SystemClock.elapsedRealtime() >= deadline || Thread.currentThread().isInterrupted()
                            || bytes.size() + n > limit) throw new IOException("Commons response limit exceeded");
                    bytes.write(buffer, 0, n);
                }
                return bytes.toByteArray();
            }
        } finally {
            conn.disconnect();
        }
    }

    private static JSONObject encode(byte[] bytes) throws Exception {
        var bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (!"image/jpeg".equals(bounds.outMimeType) || bounds.outWidth <= 0 || bounds.outHeight <= 0
                || bounds.outWidth > 2048 || bounds.outHeight > 3072
                || (long) bounds.outWidth * bounds.outHeight > 3_200_000) return null;
        Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        if (bitmap == null) return null;
        try {
            String preview = jpeg(bitmap, 256, 22_000);
            String image = jpeg(bitmap, 960, MAX_CHARS - preview.length());
            if (image.isEmpty()) image = jpeg(bitmap, 800, MAX_CHARS - preview.length());
            return image.isEmpty() ? null : new JSONObject().put("preview", preview).put("image", image);
        } finally {
            bitmap.recycle();
        }
    }

    private static String jpeg(Bitmap original, int edge, int budget) {
        float scale = Math.min(1f, (float) edge / Math.max(original.getWidth(), original.getHeight()));
        Bitmap resized = Bitmap.createScaledBitmap(original, Math.max(1, Math.round(original.getWidth() * scale)),
                Math.max(1, Math.round(original.getHeight() * scale)), true);
        try {
            var bytes = new ByteArrayOutputStream();
            for (int quality = 82; quality >= 34; quality -= 12) {
                bytes.reset();
                if (resized.compress(Bitmap.CompressFormat.JPEG, quality, bytes)
                        && JPEG.length() + 4 * ((bytes.size() + 2) / 3) <= budget) {
                    return JPEG + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP);
                }
            }
            return "";
        } finally {
            if (resized != original) resized.recycle();
        }
    }
}
