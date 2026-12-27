package dev.voxlumen;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves the latest official NVIDIA-signed NGX model binary URL from NVIDIA's NGX CDN,
 * following the Super Resolution mod's NgxDlssLatestProvider mechanism for DLSS, DLSS-D (RR) and DLSS-G (FG).
 */
final class NgxLatestProvider {
    enum Model {
        DLSS("dlss"),
        DLSSD("dlssd"),
        DLSSG("dlssg");

        final String section;
        final Pattern keyPattern;

        Model(String name) {
            this.section = name;
            this.keyPattern = Pattern.compile(
                    "org/nvidia/team/ngx/models/" + name + "/versions/(\\d+)/files/160_([0-9A-Fa-f]+)\\.bin$");
        }
    }

    private static final String BASE_URL = "https://ngx.download.nvidia.com/";
    private static final String CONFIG_URL = BASE_URL
            + "dev-models/org/nvidia/team/ngx/models/config/versions/2/files/nvngx_server_config.txt";
    private static final int MAX_PAGES = 100;

    private static final Pattern INI_SECTION = Pattern.compile("^\\s*\\[(.+?)]");
    private static final Pattern INI_APP_ENTRY = Pattern.compile("^\\s*app_([0-9A-Fa-f]+)\\s*=\\s*([0-9]+(?:\\.[0-9]+)*)");
    private static final Pattern XML_KEY = Pattern.compile("<Key>([^<]+)</Key>");
    private static final Pattern XML_TRUNCATED = Pattern.compile("<IsTruncated>(true|false)</IsTruncated>");

    private static final EnumMap<Model, NgxLatestProvider> INSTANCES = new EnumMap<>(Model.class);
    static {
        for (Model m : Model.values()) INSTANCES.put(m, new NgxLatestProvider(m));
    }

    private final Model model;
    private volatile String cachedUrl;

    private NgxLatestProvider(Model model) {
        this.model = model;
    }

    static NgxLatestProvider of(Model model) {
        return INSTANCES.get(model);
    }

    void clearCache() {
        cachedUrl = null;
    }

    String resolveUrl() throws IOException {
        String url = cachedUrl;
        if (url != null) return url;
        synchronized (this) {
            if (cachedUrl == null) {
                cachedUrl = resolve();
            }
            return cachedUrl;
        }
    }

    private String resolve() throws IOException {
        Map<String, String> apps = fetchAppVersions();
        if (apps.isEmpty()) {
            throw new IOException("No entries found in [" + model.section + "] section of NVIDIA NGX config");
        }
        List<String> candidates = new ArrayList<>(apps.keySet());
        candidates.sort((a, b) -> compareSemver(apps.get(b), apps.get(a)));
        Map<String, NgxObject> objects = fetchObjects();
        for (String appId : candidates) {
            NgxObject object = objects.get(appId);
            if (object != null) {
                String url = BASE_URL + object.key;
                Config.LOG.info("Resolved latest NVIDIA NGX [{}]: app_{} = {} -> {}",
                        model.section, appId, apps.get(appId), url);
                return url;
            }
        }
        throw new IOException("No " + model.section + " binary found on NVIDIA NGX server");
    }

    private Map<String, String> fetchAppVersions() throws IOException {
        String config = httpGet(CONFIG_URL);
        Map<String, String> apps = new HashMap<>();
        String section = null;
        for (String line : config.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith(";") || trimmed.startsWith("#")) continue;
            Matcher sectionMatcher = INI_SECTION.matcher(line);
            if (sectionMatcher.find()) {
                section = sectionMatcher.group(1).trim();
                continue;
            }
            if (!model.section.equalsIgnoreCase(section)) continue;
            Matcher entryMatcher = INI_APP_ENTRY.matcher(line);
            if (entryMatcher.find()) {
                apps.put(entryMatcher.group(1).toUpperCase(Locale.ROOT), entryMatcher.group(2));
            }
        }
        return apps;
    }

    private Map<String, NgxObject> fetchObjects() throws IOException {
        Map<String, NgxObject> objects = new HashMap<>();
        String marker = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException("Download cancelled");
            }
            String url = marker == null
                    ? BASE_URL
                    : BASE_URL + "?marker=" + URLEncoder.encode(marker, StandardCharsets.UTF_8);
            String xml = httpGet(url);
            String lastKey = null;
            Matcher keyMatcher = XML_KEY.matcher(xml);
            while (keyMatcher.find()) {
                String key = unescapeXml(keyMatcher.group(1));
                lastKey = key;
                Matcher objectMatcher = model.keyPattern.matcher(key);
                if (objectMatcher.find()) {
                    long version = Long.parseLong(objectMatcher.group(1));
                    String appId = objectMatcher.group(2).toUpperCase(Locale.ROOT);
                    NgxObject existing = objects.get(appId);
                    if (existing == null || version > existing.version) {
                        objects.put(appId, new NgxObject(version, key));
                    }
                }
            }
            Matcher truncatedMatcher = XML_TRUNCATED.matcher(xml);
            boolean truncated = truncatedMatcher.find() && Boolean.parseBoolean(truncatedMatcher.group(1));
            if (!truncated || lastKey == null || lastKey.equals(marker)) break;
            marker = lastKey;
        }
        return objects;
    }

    private static String httpGet(String url) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
        try {
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "VoxLumen/0.2");
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(15_000);
            conn.connect();
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code + " for " + url);
            }
            try (InputStream in = conn.getInputStream()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } finally {
            conn.disconnect();
        }
    }

    static int compareSemver(String a, String b) {
        String[] partsA = a.split("\\.");
        String[] partsB = b.split("\\.");
        int len = Math.max(partsA.length, partsB.length);
        for (int i = 0; i < len; i++) {
            int pa = i < partsA.length ? parseIntOrZero(partsA[i]) : 0;
            int pb = i < partsB.length ? parseIntOrZero(partsB[i]) : 0;
            if (pa != pb) return Integer.compare(pa, pb);
        }
        return 0;
    }

    private static int parseIntOrZero(String part) {
        try { return Integer.parseInt(part); }
        catch (NumberFormatException e) { return 0; }
    }

    private static String unescapeXml(String value) {
        return value.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
    }

    private record NgxObject(long version, String key) {}
}
