package dev.voxlumen;

import net.fabricmc.loader.api.FabricLoader;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-game online downloader for vendor runtime libraries (NVIDIA NGX & AMD FidelityFX).
 * Windows builds include the pinned SR runtime. Additional libraries live in .fabric/voxlumen/libs.
 */
public final class RuntimeLibraries {
    private RuntimeLibraries() {}

    @FunctionalInterface
    interface UrlProvider {
        String resolve() throws IOException;
    }

    record Source(String name, UrlProvider url) {}

    record Resource(String fileName, List<Source> sources) {
        boolean isInstalled(Path dir) {
            return isValidBinary(dir.resolve(fileName));
        }
    }

    public enum Vendor { NVIDIA, AMD }

    public enum Pack {
        DLSS(Vendor.NVIDIA, List.of(
                new Resource("nvngx_dlss.dll", List.of(
                        new Source("NVIDIA NGX (Latest)", () -> NgxLatestProvider.of(NgxLatestProvider.Model.DLSS).resolveUrl()),
                        new Source("GitHub", () -> "https://raw.githubusercontent.com/NVIDIA/DLSS/refs/heads/main/lib/Windows_x86_64/rel/nvngx_dlss.dll"),
                        new Source("Mirror", () -> "https://api.fuukir.cn/dl/sr/nvngx_dlss.dll"),
                        new Source("Mirror (CNB)", () -> "https://cnb.cool/187J3X1-114514/mc-superresolution/-/releases/download/assets/nvngx_dlss.dll")
                ))
        )),
        DLSS_RR(Vendor.NVIDIA, List.of(
                new Resource("nvngx_dlssd.dll", List.of(
                        new Source("NVIDIA NGX (Latest)", () -> NgxLatestProvider.of(NgxLatestProvider.Model.DLSSD).resolveUrl()),
                        new Source("GitHub", () -> "https://raw.githubusercontent.com/NVIDIA/DLSS/refs/heads/main/lib/Windows_x86_64/rel/nvngx_dlssd.dll"),
                        new Source("Mirror", () -> "https://api.fuukir.cn/dl/sr/nvngx_dlssd.dll")
                ))
        )),
        DLSS_FG(Vendor.NVIDIA, List.of(
                new Resource("nvngx_dlssg.dll", List.of(
                        new Source("NVIDIA NGX (Latest)", () -> NgxLatestProvider.of(NgxLatestProvider.Model.DLSSG).resolveUrl()),
                        new Source("GitHub", () -> "https://raw.githubusercontent.com/NVIDIA/DLSS/refs/heads/main/lib/Windows_x86_64/rel/nvngx_dlssg.dll"),
                        new Source("Mirror", () -> "https://api.fuukir.cn/dl/sr/nvngx_dlssg.dll")
                ))
        )),
        FSR(Vendor.AMD, List.of(
                ffxResource("amd_fidelityfx_loader_vk.dll"),
                ffxResource("amd_fidelityfx_upscaler_vk.dll")
        )),
        FSR_FG(Vendor.AMD, List.of(
                ffxResource("amd_fidelityfx_loader_vk.dll"),
                ffxResource("amd_fidelityfx_framegeneration_vk.dll")
        ));

        final Vendor vendor;
        final List<Resource> resources;

        Pack(Vendor vendor, List<Resource> resources) {
            this.vendor = vendor;
            this.resources = resources;
        }

        private static Resource ffxResource(String name) {
            String gh = "https://raw.githubusercontent.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK/v2.4.0/Kits/FidelityFX/signedbin/" + name;
            return new Resource(name, List.of(
                    new Source("GitHub (AMD)", () -> gh),
                    new Source("Mirror (ghfast)", () -> "https://ghfast.top/" + gh)
            ));
        }

        public String key() {
            return "lib." + name().toLowerCase(Locale.ROOT);
        }
    }

    public enum State { MISSING, READY, DOWNLOADING, CANCELLED, ERROR }

    public record Status(State state, long downloadedBytes, long totalBytes, String activeFile, String errorDetail) {
        public float progress() {
            return totalBytes > 0 ? Math.clamp((float) downloadedBytes / (float) totalBytes, 0f, 1f) : 0f;
        }
    }

    public record ImportResult(int importedCount, List<String> importedFiles, List<String> rejectedFiles) {}

    private static final long MIN_DLL_BYTES = 16 * 1024;
    private static final int MAX_REDIRECTS = 5;
    private static final Map<Pack, Status> STATUS = new ConcurrentHashMap<>();
    private static final Map<Pack, Thread> ACTIVE = new ConcurrentHashMap<>();
    private static final Map<Pack, HttpURLConnection> CONNECTIONS = new ConcurrentHashMap<>();
    private static final AtomicLong GENERATION = new AtomicLong();
    private static final AtomicBoolean PICKER_OPEN = new AtomicBoolean();
    private static volatile int nvidiaSourceIndex = 0;
    private static volatile int amdSourceIndex = 0;

    static long generation() {
        return GENERATION.get();
    }

    static Path directory() {
        return directory(null);
    }

    static Path directory(Gpu gpu) {
        String override = System.getProperty("voxlumen.libDir");
        if (override != null && !override.isBlank()) {
            return Path.of(override).toAbsolutePath();
        }
        if (gpu != null && gpu.encoder == null) {
            return Path.of("build/gpu-test/libs").toAbsolutePath();
        }
        try {
            return FabricLoader.getInstance().getGameDir().resolve(".fabric/voxlumen/libs").toAbsolutePath();
        } catch (Throwable ignored) {
            return Path.of("build/gpu-test/libs").toAbsolutePath();
        }
    }

    static Path bridgeDirectory(Gpu gpu, String tag, String hash) throws IOException {
        Path root = (gpu != null && gpu.encoder == null)
                ? Path.of("build/gpu-test/native")
                : FabricLoader.getInstance().getGameDir().resolve(".fabric/voxlumen/native");
        return Files.createDirectories(root.toAbsolutePath().resolve(tag + "-" + hash.substring(0, 16)));
    }

    static boolean isInstalled(Pack pack) {
        return isInstalled(pack, directory());
    }

    static boolean isInstalled(Pack pack, Path dir) {
        if (pack == Pack.DLSS && Ngx.hasBundledSr() && !Files.exists(dir.resolve("nvngx_dlss.dll"))) return true;
        for (Resource r : pack.resources) {
            if (!r.isInstalled(dir)) return false;
        }
        return true;
    }

    static boolean isInstalled(Pack pack, Gpu gpu) {
        return isInstalled(pack, directory(gpu));
    }

    static List<Pack> requiredFor(Config cfg) {
        var packs = new LinkedHashSet<Pack>();
        if (cfg.upscaler().library != null && cfg.reconstruction() != Reconstruction.NATIVE) {
            packs.add(cfg.upscaler().library);
        }
        if (cfg.frameGen().library != null) {
            packs.add(cfg.frameGen().library);
        }
        return List.copyOf(packs);
    }

    static List<Pack> missingFor(Config cfg) {
        return missingFor(cfg, directory());
    }

    static List<Pack> missingFor(Config cfg, Path dir) {
        var missing = new ArrayList<Pack>();
        for (Pack pack : requiredFor(cfg)) {
            if (!isInstalled(pack, dir)) missing.add(pack);
        }
        return List.copyOf(missing);
    }

    static List<Vendor> vendorsFor(Collection<Pack> packs) {
        var vendors = new LinkedHashSet<Vendor>();
        for (Pack pack : packs) vendors.add(pack.vendor);
        return List.copyOf(vendors);
    }

    static String fileList(Pack pack) {
        return String.join(", ", pack.resources.stream().map(Resource::fileName).toList());
    }

    /** Re-checks installed state for packs (e.g. after manual placement in libs dir) and bumps generation if newly ready. */
    static boolean refreshInstalled(Collection<Pack> packs) {
        return refreshInstalled(packs, directory());
    }

    static boolean refreshInstalled(Collection<Pack> packs, Path dir) {
        boolean anyChanged = false;
        for (Pack pack : packs) {
            Status prev = STATUS.get(pack);
            if (prev != null && prev.state() == State.DOWNLOADING) continue;
            boolean installed = isInstalled(pack, dir);
            if (installed) {
                if (prev == null || prev.state() != State.READY) {
                    STATUS.put(pack, new Status(State.READY, 0, 0, "", ""));
                    if (prev != null) anyChanged = true;
                }
            } else if (prev == null || prev.state() == State.READY) {
                STATUS.put(pack, new Status(State.MISSING, 0, 0, "", ""));
            }
        }
        if (anyChanged) GENERATION.incrementAndGet();
        return anyChanged;
    }

    /** Imports manually dropped/selected vendor DLL files into the libraries directory with PE validation. */
    static ImportResult importFiles(List<Path> droppedFiles) {
        return importFiles(droppedFiles, directory());
    }

    static ImportResult importFiles(List<Path> droppedFiles, Path dir) {
        var known = new HashMap<String, String>();
        for (Pack pack : Pack.values()) {
            for (Resource r : pack.resources) {
                known.put(r.fileName().toLowerCase(Locale.ROOT), r.fileName());
            }
        }
        var imported = new ArrayList<String>();
        var rejected = new ArrayList<String>();
        if (droppedFiles == null || droppedFiles.isEmpty()) {
            return new ImportResult(0, List.of(), List.of());
        }
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            Config.LOG.warn("Cannot create VoxLumen libraries directory {}", dir, e);
            return new ImportResult(0, List.of(), droppedFiles.stream().map(p -> p.getFileName().toString()).toList());
        }
        for (Path src : droppedFiles) {
            if (src == null || src.getFileName() == null) continue;
            String rawName = src.getFileName().toString();
            String canonical = known.get(rawName.toLowerCase(Locale.ROOT));
            if (canonical == null || !isValidBinary(src)) {
                rejected.add(rawName);
                continue;
            }
            Path target = dir.resolve(canonical);
            try {
                if (src.toAbsolutePath().normalize().equals(target.toAbsolutePath().normalize())) {
                    imported.add(canonical);
                    continue;
                }
                Path temp = Files.createTempFile(dir, canonical + ".", ".part");
                try {
                    Files.copy(src, temp, StandardCopyOption.REPLACE_EXISTING);
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(temp);
                }
                imported.add(canonical);
            } catch (IOException e) {
                Config.LOG.warn("Failed to import runtime library {}", src, e);
                rejected.add(rawName);
            }
        }
        if (!imported.isEmpty()) {
            for (Pack pack : Pack.values()) {
                if (isInstalled(pack, dir)) {
                    STATUS.put(pack, new Status(State.READY, 0, 0, "", ""));
                }
            }
            GENERATION.incrementAndGet();
            Config.LOG.info("VoxLumen imported runtime libraries {} into {}", imported, dir);
        }
        return new ImportResult(imported.size(), List.copyOf(imported), List.copyOf(rejected));
    }

    /**
     * Imports vendor DLLs from a user-supplied local file or directory path.
     * Supports:
     * 1. Directory path: scans for all required DLLs of targetPacks.
     * 2. Specific DLL file: imports by known name (plus companion sibling DLLs in the same directory),
     *    or directly into the single missing resource of targetPacks if PE validation passes.
     */
    static ImportResult importFromPath(String rawPath, Collection<Pack> targetPacks) {
        return importFromPath(rawPath, targetPacks, directory());
    }

    static ImportResult importFromPath(String rawPath, Collection<Pack> targetPacks, Path dir) {
        if (rawPath == null) return new ImportResult(0, List.of(), List.of());
        String cleaned = rawPath.trim();
        if ((cleaned.startsWith("\"") && cleaned.endsWith("\""))
                || (cleaned.startsWith("'") && cleaned.endsWith("'"))) {
            cleaned = cleaned.substring(1, cleaned.length() - 1).trim();
        }
        if (cleaned.isEmpty()) return new ImportResult(0, List.of(), List.of());

        Path input;
        try {
            input = Path.of(cleaned);
        } catch (InvalidPathException e) {
            return new ImportResult(0, List.of(), List.of(cleaned));
        }
        if (!Files.exists(input)) {
            return new ImportResult(0, List.of(), List.of(cleaned));
        }

        var wantedNames = new LinkedHashSet<String>();
        var missingNames = new LinkedHashSet<String>();
        for (Pack pack : targetPacks) {
            for (Resource r : pack.resources) {
                wantedNames.add(r.fileName());
                if (!r.isInstalled(dir)) missingNames.add(r.fileName());
            }
        }

        if (Files.isDirectory(input)) {
            var candidates = new ArrayList<Path>();
            try (var stream = Files.list(input)) {
                var byLower = new HashMap<String, Path>();
                for (Path p : stream.toList()) {
                    if (Files.isRegularFile(p) && p.getFileName() != null) {
                        byLower.put(p.getFileName().toString().toLowerCase(Locale.ROOT), p);
                    }
                }
                for (String wanted : wantedNames) {
                    Path match = byLower.get(wanted.toLowerCase(Locale.ROOT));
                    if (match != null) candidates.add(match);
                }
            } catch (IOException e) {
                Config.LOG.warn("Cannot scan directory {}", input, e);
                return new ImportResult(0, List.of(), List.of(input.toString()));
            }
            if (candidates.isEmpty()) {
                return new ImportResult(0, List.of(), List.of(input.toString()));
            }
            return importFiles(candidates, dir);
        }

        // Regular file: first try matching known filename(s) + companion sibling DLLs in the same folder
        var batch = new ArrayList<Path>();
        batch.add(input);
        Path parent = input.getParent();
        if (parent != null && Files.isDirectory(parent)) {
            for (String needed : missingNames) {
                Path sibling = parent.resolve(needed);
                if (Files.isRegularFile(sibling) && !sibling.toAbsolutePath().normalize().equals(input.toAbsolutePath().normalize())) {
                    batch.add(sibling);
                }
            }
        }
        var res = importFiles(batch, dir);
        if (res.importedCount() > 0) return res;

        // If user selected a single valid PE file with a non-standard name (e.g. versioned DLL) for a single missing target
        if (missingNames.size() == 1 && isValidBinary(input)) {
            String targetName = missingNames.iterator().next();
            try {
                Files.createDirectories(dir);
                Path target = dir.resolve(targetName);
                Path temp = Files.createTempFile(dir, targetName + ".", ".part");
                try {
                    Files.copy(input, temp, StandardCopyOption.REPLACE_EXISTING);
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(temp);
                }
                for (Pack pack : Pack.values()) {
                    if (isInstalled(pack, dir)) {
                        STATUS.put(pack, new Status(State.READY, 0, 0, "", ""));
                    }
                }
                GENERATION.incrementAndGet();
                Config.LOG.info("VoxLumen imported {} as {} into {}", input.getFileName(), targetName, dir);
                return new ImportResult(1, List.of(targetName), List.of());
            } catch (IOException e) {
                Config.LOG.warn("Failed to import {} as {}", input, targetName, e);
            }
        }
        return res;
    }

    static CompletableFuture<Optional<Path>> pickLocalDllFileAsync(String title, String filterLabel, String initialPath) {
        if (!PICKER_OPEN.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        var future = new CompletableFuture<Optional<Path>>();
        Thread thread = new Thread(() -> {
            try {
                String startDir = "";
                if (initialPath != null && !initialPath.isBlank()) {
                    try {
                        Path p = Path.of(initialPath.trim().replace("\"", ""));
                        Path d = Files.isDirectory(p) ? p : p.getParent();
                        if (d != null && Files.isDirectory(d)) startDir = d.toAbsolutePath().toString();
                    } catch (InvalidPathException ignored) {}
                }
                String picked = Ffx.pickDllFile(title, filterLabel, startDir);
                future.complete(picked != null && !picked.isBlank() ? Optional.of(Path.of(picked)) : Optional.empty());
            } catch (Throwable err) {
                Config.LOG.warn("Native DLL file picker unavailable: {}", err.toString());
                future.complete(Optional.empty());
            } finally {
                PICKER_OPEN.set(false);
            }
        }, "VoxLumen-FilePicker");
        thread.setDaemon(true);
        thread.start();
        return future;
    }

    static Status status(Pack pack) {
        return status(pack, directory());
    }

    static Status status(Pack pack, Path dir) {
        Status s = STATUS.get(pack);
        if (s != null && (s.state() == State.DOWNLOADING || s.state() == State.ERROR || s.state() == State.CANCELLED)) {
            if (s.state() != State.DOWNLOADING && isInstalled(pack, dir)) {
                Status ready = new Status(State.READY, 0, 0, "", "");
                STATUS.put(pack, ready);
                return ready;
            }
            return s;
        }
        return isInstalled(pack, dir)
                ? new Status(State.READY, 0, 0, "", "")
                : new Status(State.MISSING, 0, 0, "", "");
    }

    static List<String> sourceNames(Vendor vendor) {
        Pack sample = vendor == Vendor.NVIDIA ? Pack.DLSS : Pack.FSR;
        return sample.resources.getFirst().sources().stream().map(Source::name).toList();
    }

    static int sourceIndex(Vendor vendor) {
        return vendor == Vendor.NVIDIA ? nvidiaSourceIndex : amdSourceIndex;
    }

    static void setSourceIndex(Vendor vendor, int index) {
        int count = sourceNames(vendor).size();
        int clamped = Math.floorMod(index, count);
        if (vendor == Vendor.NVIDIA) nvidiaSourceIndex = clamped;
        else amdSourceIndex = clamped;
    }

    static String selectedSourceName(Vendor vendor) {
        List<String> names = sourceNames(vendor);
        return names.get(Math.floorMod(sourceIndex(vendor), names.size()));
    }

    static void startDownload(Pack pack) {
        startDownload(pack, directory());
    }

    static void startDownload(Pack pack, Path dir) {
        if (ACTIVE.containsKey(pack)) return;
        int preferredSource = sourceIndex(pack.vendor);
        STATUS.put(pack, new Status(State.DOWNLOADING, 0, 0, pack.resources.getFirst().fileName(), ""));
        Thread thread = new Thread(() -> {
            Thread self = Thread.currentThread();
            try {
                downloadPackSync(pack, preferredSource, dir, true);
                STATUS.put(pack, new Status(State.READY, 0, 0, "", ""));
                GENERATION.incrementAndGet();
                Config.LOG.info("VoxLumen downloaded runtime library pack {} into {}", pack, dir);
            } catch (CancelledException cancelled) {
                STATUS.put(pack, new Status(State.CANCELLED, 0, 0, "", ""));
                Config.LOG.info("VoxLumen download cancelled for {}", pack);
            } catch (Throwable err) {
                if (Thread.currentThread().isInterrupted()) {
                    STATUS.put(pack, new Status(State.CANCELLED, 0, 0, "", ""));
                } else {
                    String msg = err.getMessage() == null ? err.getClass().getSimpleName() : err.getMessage();
                    STATUS.put(pack, new Status(State.ERROR, 0, 0, "", msg));
                    Config.LOG.error("VoxLumen failed to download runtime library pack {}", pack, err);
                }
            } finally {
                CONNECTIONS.remove(pack);
                ACTIVE.remove(pack, self);
            }
        }, "VoxLumen-Download-" + pack.name());
        thread.setDaemon(true);
        if (ACTIVE.putIfAbsent(pack, thread) == null) {
            thread.start();
        }
    }

    static void cancelDownload(Pack pack) {
        Thread t = ACTIVE.get(pack);
        if (t != null) t.interrupt();
        HttpURLConnection conn = CONNECTIONS.remove(pack);
        if (conn != null) {
            try { conn.disconnect(); } catch (Throwable ignored) {}
        }
        Status current = STATUS.get(pack);
        if (current != null && current.state() == State.DOWNLOADING) {
            STATUS.put(pack, new Status(State.CANCELLED, 0, 0, "", ""));
        }
    }

    static void cancelAll() {
        for (Pack pack : Pack.values()) cancelDownload(pack);
    }

    /**
     * Synchronous pack download used by background workers and automated tests.
     * Tries the preferred source first; if tryFallbacks is true, falls back through remaining sources on failure.
     */
    static void downloadPackSync(Pack pack, int preferredSource, Path dir, boolean tryFallbacks) throws IOException {
        Files.createDirectories(dir);
        for (Resource resource : pack.resources) {
            if (Thread.currentThread().isInterrupted()) throw new CancelledException();
            if (resource.isInstalled(dir)) continue;
            List<Source> order = orderedSources(resource.sources(), preferredSource, tryFallbacks);
            IOException lastError = null;
            boolean ok = false;
            for (Source source : order) {
                if (Thread.currentThread().isInterrupted()) throw new CancelledException();
                try {
                    STATUS.put(pack, new Status(State.DOWNLOADING, 0, 0, resource.fileName(), ""));
                    downloadSingle(pack, resource, source, dir);
                    ok = true;
                    break;
                } catch (CancelledException c) {
                    throw c;
                } catch (IOException e) {
                    lastError = e;
                    Config.LOG.warn("Download of {} from {} failed: {}", resource.fileName(), source.name(), e.toString());
                    if (source.name().startsWith("NVIDIA NGX")) {
                        for (NgxLatestProvider.Model m : NgxLatestProvider.Model.values()) {
                            NgxLatestProvider.of(m).clearCache();
                        }
                    }
                }
            }
            if (!ok) {
                throw lastError != null ? lastError : new IOException("No download source succeeded for " + resource.fileName());
            }
        }
    }

    private static List<Source> orderedSources(List<Source> sources, int preferred, boolean tryFallbacks) {
        if (sources.isEmpty()) return List.of();
        int idx = Math.floorMod(preferred, sources.size());
        if (!tryFallbacks) return List.of(sources.get(idx));
        List<Source> ordered = new ArrayList<>(sources.size());
        ordered.add(sources.get(idx));
        for (int i = 0; i < sources.size(); i++) {
            if (i != idx) ordered.add(sources.get(i));
        }
        return ordered;
    }

    private static void downloadSingle(Pack pack, Resource resource, Source source, Path dir) throws IOException {
        String url = source.url().resolve();
        if (url == null || url.isBlank()) throw new IOException("Empty download URL from " + source.name());
        Path target = dir.resolve(resource.fileName());
        Path temp = Files.createTempFile(dir, resource.fileName() + ".", ".part");
        HttpURLConnection conn = null;
        try {
            conn = openFollowingRedirects(pack, url);
            long total = Math.max(0L, conn.getContentLengthLong());
            STATUS.put(pack, new Status(State.DOWNLOADING, 0, total, resource.fileName(), ""));
            long downloaded = 0L;
            byte[] buf = new byte[32768];
            try (InputStream in = conn.getInputStream(); OutputStream out = Files.newOutputStream(temp)) {
                for (int n; (n = in.read(buf)) != -1; ) {
                    if (Thread.currentThread().isInterrupted()) throw new CancelledException();
                    out.write(buf, 0, n);
                    downloaded += n;
                    STATUS.put(pack, new Status(State.DOWNLOADING, downloaded, total, resource.fileName(), ""));
                }
            }
            if (Thread.currentThread().isInterrupted()) throw new CancelledException();
            if (!isValidBinary(temp)) {
                throw new IOException("Downloaded file " + resource.fileName() + " failed binary header/size verification");
            }
            if (total > 0 && downloaded != total) {
                throw new IOException("Incomplete download for " + resource.fileName() + " (" + downloaded + "/" + total + ")");
            }
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException moveErr) {
                if (Files.isRegularFile(target) && sha256(temp).equals(sha256(target))) {
                    return;
                }
                throw moveErr;
            }
        } finally {
            if (conn != null) {
                CONNECTIONS.remove(pack, conn);
                conn.disconnect();
            }
            Files.deleteIfExists(temp);
        }
    }

    private static HttpURLConnection openFollowingRedirects(Pack pack, String initialUrl) throws IOException {
        String current = initialUrl;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            if (Thread.currentThread().isInterrupted()) throw new CancelledException();
            HttpURLConnection conn = (HttpURLConnection) URI.create(current).toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", "VoxLumen/0.2");
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(300_000);
            CONNECTIONS.put(pack, conn);
            conn.connect();
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_OK) return conn;
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isBlank()) {
                    throw new IOException("Redirect without Location header for " + current);
                }
                current = URI.create(current).resolve(location).toString();
                continue;
            }
            conn.disconnect();
            throw new IOException("HTTP " + code + " for " + current);
        }
        throw new IOException("Too many redirects for " + initialUrl);
    }

    static boolean isValidBinary(Path file) {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(file)) return false;
            if (Files.size(file) < MIN_DLL_BYTES) return false;
            byte[] magic = new byte[2];
            try (InputStream in = Files.newInputStream(file)) {
                if (in.readNBytes(magic, 0, 2) != 2) return false;
            }
            return magic[0] == 'M' && magic[1] == 'Z';
        } catch (IOException e) {
            return false;
        }
    }

    static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) != -1; ) digest.update(buf, 0, n);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new AssertionError(ex);
        }
    }

    static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    static void openDirectory() {
        try {
            Path dir = Files.createDirectories(directory());
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (os.contains("win")) {
                new ProcessBuilder("explorer.exe", dir.toString()).start();
            } else if (os.contains("mac")) {
                new ProcessBuilder("open", dir.toString()).start();
            } else {
                new ProcessBuilder("xdg-open", dir.toString()).start();
            }
        } catch (IOException e) {
            Config.LOG.warn("Could not open VoxLumen libraries directory", e);
        }
    }

    private static final class CancelledException extends IOException {
        CancelledException() { super("Cancelled"); }
    }
}
