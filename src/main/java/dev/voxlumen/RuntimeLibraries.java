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
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-game online downloader for vendor runtime libraries (NVIDIA NGX & AMD FidelityFX).
 * Downloaded, imported and previously extracted libraries share .fabric/voxlumen/libs.
 */
public final class RuntimeLibraries {
    private RuntimeLibraries() {}

    @FunctionalInterface
    interface UrlProvider {
        String resolve() throws IOException;
    }

    record Source(String name, UrlProvider url, String expectedHash) {
        Source(String name, UrlProvider url) {
            this(name, url, null);
        }
    }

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
                        new Source("GitHub", () -> "https://raw.githubusercontent.com/NVIDIA/DLSS/"
                                + "9981c6350dc58c0ce21f024fd65e31e851c31689/lib/Windows_x86_64/rel/nvngx_dlss.dll",
                                "d00b5b0ab29c3ca101b70c3a5ecb3a01b7ef33766a3383a28a18623083e6123e"),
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
    // FSR upscaling and frame generation ship the same loader.
    private static final Object SHARED_LOADER = new Object();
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

    static List<String> missingFiles(Collection<Pack> packs, Path dir) {
        var missing = new LinkedHashSet<String>();
        for (Pack pack : packs) {
            if (isInstalled(pack, dir)) continue;
            for (var resource : pack.resources) {
                if (!resource.isInstalled(dir)) missing.add(resource.fileName());
            }
        }
        return List.copyOf(missing);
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
            if (ACTIVE.containsKey(pack) || (prev != null && prev.state() == State.DOWNLOADING)) continue;
            boolean installed = isInstalled(pack, dir);
            if (installed) {
                if (prev == null || prev.state() != State.READY) {
                    STATUS.put(pack, new Status(State.READY, 0, 0, "", ""));
                    if (prev != null) anyChanged = true;
                }
            } else if (prev == null || prev.state() == State.READY) {
                if (prev != null) anyChanged = true;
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
        return importSelection(droppedFiles, List.of(Pack.values()), dir, false);
    }

    static ImportResult importFromPath(String rawPath, Collection<Pack> targetPacks) {
        return importFromPath(rawPath, targetPacks, directory());
    }

    static ImportResult importFromPath(String rawPath, Collection<Pack> targetPacks, Path dir) {
        return importPaths(rawPath == null ? List.of() : rawPath.lines().toList(), targetPacks, dir);
    }

    /** File picker, clipboard (including Windows Copy as path) and file drops use one batch. */
    static ImportResult importPaths(Collection<String> inputs, Collection<Pack> packs, Path dir) {
        var paths = new ArrayList<Path>();
        var invalid = new ArrayList<String>();
        for (String raw : inputs) {
            String value = raw.strip();
            if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                    || value.startsWith("'") && value.endsWith("'"))) {
                value = value.substring(1, value.length() - 1).strip();
            }
            if (value.isBlank()) continue;
            try {
                paths.add(Path.of(value));
            } catch (InvalidPathException e) {
                invalid.add(value);
            }
        }
        ImportResult result = importSelection(paths, packs, dir, true);
        if (invalid.isEmpty()) return result;
        invalid.addAll(result.rejectedFiles());
        return new ImportResult(result.importedCount(), result.importedFiles(), List.copyOf(invalid));
    }

    private static ImportResult importSelection(Collection<Path> inputs, Collection<Pack> packs,
                                                 Path dir, boolean includeCompanions) {
        if (inputs == null || inputs.isEmpty()) return new ImportResult(0, List.of(), List.of());
        var wanted = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        for (var pack : packs) for (var resource : pack.resources) wanted.put(resource.fileName(), resource.fileName());
        var missing = missingFiles(packs, dir);
        var selected = new LinkedHashMap<String, Path>();
        var rejected = new LinkedHashSet<String>();
        for (var input : inputs) {
            if (input == null) continue;
            if (Files.isDirectory(input)) {
                // Inspect this directory only. Never replace an existing library via a sibling.
                boolean matched = false;
                try (var files = Files.newDirectoryStream(input)) {
                    for (var file : files) {
                        String name = file.getFileName().toString();
                        if (!wanted.containsKey(name)) continue;
                        String canonical = wanted.get(name);
                        if (missing.contains(canonical)) {
                            selected.putIfAbsent(canonical, file);
                            matched = true;
                        }
                    }
                } catch (IOException | DirectoryIteratorException ex) {
                    Config.LOG.warn("Could not read runtime directory", ex);
                }
                if (!matched) rejected.add(input.toString());
                continue;
            }
            String name = input.getFileName() == null ? input.toString() : input.getFileName().toString();
            if (!Files.isRegularFile(input)) {
                rejected.add(name);
                continue;
            }
            if (wanted.containsKey(name)) {
                selected.put(wanted.get(name), input);
            } else if (includeCompanions && missing.size() == 1 && isVariantOf(name, missing.getFirst())) {
                selected.put(missing.getFirst(), input);
            } else {
                rejected.add(name);
                continue;
            }
            if (includeCompanions) {
                for (String file : missing) {
                    Path sibling = input.resolveSibling(file);
                    if (!selected.containsKey(file) && Files.isRegularFile(sibling)) selected.put(file, sibling);
                }
            }
        }

        var imported = new ArrayList<String>();
        for (var entry : selected.entrySet()) {
            String name = entry.getKey();
            Path src = entry.getValue();
            if (!isValidBinary(src)) {
                rejected.add(src.getFileName().toString());
                continue;
            }
            try {
                Files.createDirectories(dir);
                Path target = dir.resolve(name);
                if (!src.toAbsolutePath().normalize().equals(target.toAbsolutePath().normalize())) {
                    Path temp = Files.createTempFile(dir, name + ".", ".part");
                    try {
                        Files.copy(src, temp, StandardCopyOption.REPLACE_EXISTING);
                        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                    } finally {
                        Files.deleteIfExists(temp);
                    }
                }
                imported.add(name);
            } catch (IOException ex) {
                rejected.add(name);
                Config.LOG.warn("Failed to import runtime library {}", name, ex);
            }
        }
        if (!imported.isEmpty()) {
            for (var pack : Pack.values()) {
                if (!ACTIVE.containsKey(pack) && isInstalled(pack, dir)) {
                    STATUS.put(pack, new Status(State.READY, 0, 0, "", ""));
                }
            }
            GENERATION.incrementAndGet();
            Config.LOG.info("VoxLumen imported runtime libraries {} into {}", imported, dir);
        }
        return new ImportResult(imported.size(), List.copyOf(imported), List.copyOf(rejected));
    }

    private static boolean isVariantOf(String name, String expected) {
        // Do not treat nvngx_dlssg.dll as a renamed nvngx_dlss.dll, or blindly
        // install arbitrary clipboard contents under the expected DLL name.
        String stem = expected.substring(0, expected.length() - 4);
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.startsWith(stem) && lower.endsWith(".dll") && lower.length() > expected.length()
                && "-_ .".indexOf(lower.charAt(stem.length())) >= 0;
    }

    static CompletableFuture<Optional<Path>> pickLocalDllFileAsync(String title, String filterLabel, String initialPath) {
        if (!PICKER_OPEN.compareAndSet(false, true)) {
            return CompletableFuture.failedFuture(new IllegalStateException("The file picker is already open"));
        }
        return CompletableFuture.supplyAsync(() -> {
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
                return picked != null && !picked.isBlank() ? Optional.of(Path.of(picked)) : Optional.empty();
            } catch (IOException | RuntimeException | LinkageError err) {
                Config.LOG.warn("Native DLL file picker unavailable: {}", err.toString());
                throw new CompletionException(err);
            } finally {
                PICKER_OPEN.set(false);
            }
        }, task -> Thread.ofPlatform().daemon().name("VoxLumen-FilePicker").start(task));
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

    /** The extra CNB mirror only carries DLSS SR. Keep labels in sync with the selected packs. */
    static List<String> sourceNames(Vendor vendor, Collection<Pack> packs) {
        List<String> names = sourceNames(vendor);
        int n = names.size();
        for (var pack : packs) {
            if (pack.vendor != vendor) continue;
            for (var resource : pack.resources) {
                n = Math.min(n, resource.sources().size());
                for (int i = 0; i < n; i++) {
                    if (!names.get(i).equals(resource.sources().get(i).name())) n = i;
                }
            }
        }
        return names.subList(0, n);
    }

    static boolean downloading(Pack pack) { return ACTIVE.containsKey(pack); }

    /** Read the last scan or worker update without opening DLLs in the UI render loop. */
    static Status snapshot(Pack pack) {
        Status s = STATUS.get(pack);
        return s == null ? status(pack) : s;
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

    /** Capture the preference displayed for this particular set of libraries. */
    static void startDownload(Pack pack, int preferredSource) {
        if (ACTIVE.containsKey(pack)) return;
        Path dir = directory();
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
            STATUS.put(pack, new Status(State.DOWNLOADING, 0, 0, pack.resources.getFirst().fileName(), ""));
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
                    if (resource.fileName().equals("amd_fidelityfx_loader_vk.dll")) {
                        synchronized (SHARED_LOADER) {
                            if (Thread.currentThread().isInterrupted()) throw new CancelledException();
                            if (!resource.isInstalled(dir)) downloadSingle(pack, resource, source, dir);
                        }
                    } else {
                        downloadSingle(pack, resource, source, dir);
                    }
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
            if (source.expectedHash() != null && !source.expectedHash().equals(sha256(temp))) {
                throw new IOException("SHA-256 mismatch for " + resource.fileName() + " from " + source.name());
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

    static boolean openDirectory() {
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
            return true;
        } catch (IOException | SecurityException e) {
            Config.LOG.warn("Could not open VoxLumen libraries directory", e);
            return false;
        }
    }

    private static final class CancelledException extends IOException {
        CancelledException() { super("Cancelled"); }
    }
}
