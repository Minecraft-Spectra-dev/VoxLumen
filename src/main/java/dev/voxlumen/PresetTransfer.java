package dev.voxlumen;

import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Shared by the native and optional Hyperion menus. Only tick() may change the UI draft. */
final class PresetTransfer {
    private static final int LIMIT = 128 * 1024;
    private static final String SUFFIX = ".properties";
    private record Result(String message, Path path, Config imported) {}
    private CompletableFuture<Optional<Path>> picker;
    private CompletableFuture<Result> job;
    private Config snapshot;
    private Path active;
    private Result result = new Result("drop", null, null);

    String message() { return result.message; }
    Path file() { return result.path; }
    boolean busy() { return picker != null || job != null; }
    boolean confirming() { return message().equals("confirm"); }
    String action(boolean right) {
        return confirming() ? (right ? "replace" : "keep") : (right ? "export" : "import");
    }

    void clear() {
        picker = null;
        job = null;
        snapshot = null;
        active = null;
        result = new Result("drop", null, null);
    }

    void choose(CompletableFuture<Optional<Path>> selection, Config draft, Path liveFile) {
        picker = selection;
        snapshot = draft;
        active = liveFile; // only exports have a protected destination
        result = new Result("choosing", null, null);
    }

    void drop(List<Path> paths, Config draft) {
        if (busy() || confirming()) return;
        clear();
        if (paths.size() != 1) {
            result = new Result("invalid", null, null);
            return;
        }
        snapshot = draft;
        start(paths.getFirst(), false);
    }

    void confirm(boolean replace) {
        if (!confirming()) return;
        if (replace) start(file(), true);
        else clear();
    }

    private void start(Path path, boolean replace) {
        var draft = snapshot;
        var live = active;
        result = new Result(live == null ? "reading" : "writing", path, null);
        job = CompletableFuture.supplyAsync(() -> {
            try {
                return live == null ? read(path, draft) : write(path, draft, live, replace);
            } catch (IllegalArgumentException | java.nio.charset.CharacterCodingException malformed) {
                return new Result("invalid", path, null);
            } catch (IOException | SecurityException failure) {
                Config.LOG.warn("Cannot transfer VoxLumen preset {}", path, failure);
                return new Result(live == null ? "readFailed" : "writeFailed", path, null);
            }
        }, Thread::startVirtualThread);
    }

    boolean tick(Supplier<Config> current, Consumer<Config> load) {
        if (picker != null && picker.isDone()) {
            var selection = picker;
            picker = null;
            try {
                selection.join().ifPresentOrElse(path -> start(path, false), this::clear);
            } catch (CompletionException e) {
                Config.LOG.warn("Cannot open VoxLumen preset picker", e.getCause());
                result = new Result("pickerFailed", null, null);
            }
            return true;
        }
        if (job == null || !job.isDone()) return false;
        try {
            result = job.join();
            if (result.imported != null) {
                if (snapshot.equals(current.get())) load.accept(result.imported);
                else result = new Result("changed", file(), null);
            }
        } catch (CompletionException failure) {
            Config.LOG.warn("VoxLumen preset operation failed", failure.getCause());
            result = new Result(active == null ? "readFailed" : "writeFailed", file(), null);
        } finally {
            job = null;
        }
        return true;
    }

    private static boolean properties(Path path) {
        return path.getFileName() != null && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(SUFFIX);
    }

    private static Result write(Path path, Config draft, Path active, boolean replace) throws IOException {
        Path target = path.toAbsolutePath().normalize();
        if (target.getFileName() == null) return new Result("writeFailed", path, null);
        if (!properties(target)) target = target.resolveSibling(target.getFileName() + SUFFIX);
        Path live = active.toAbsolutePath().normalize();
        if (target.equals(live) || (Files.exists(target) && Files.exists(live) && Files.isSameFile(target, live))
                || (target.getFileName().equals(live.getFileName()) && Files.isSameFile(target.getParent(), live.getParent())))
            return new Result("protected", target, null);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))
            return new Result("writeFailed", target, null);
        try {
            draft.write(target, replace);
        } catch (FileAlreadyExistsException existing) {
            return new Result("confirm", target, null);
        }
        return new Result("exported", target, null);
    }

    private static Result read(Path path, Config current) throws IOException {
        if (!properties(path) || !Files.isRegularFile(path)) return new Result("invalid", path, null);
        byte[] bytes;
        try (var stream = Files.newInputStream(path)) { bytes = stream.readNBytes(LIMIT + 1); }
        if (bytes.length > LIMIT) return new Result("tooLarge", path, null);
        String raw = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        var input = new Properties();
        input.load(new StringReader(raw.startsWith("\uFEFF") ? raw.substring(1) : raw));
        var merged = current.properties();
        input.keySet().retainAll(merged.keySet());
        if (input.isEmpty() || raw.indexOf('\0') >= 0) return new Result("invalid", path, null);
        // A partial preset leaves unrelated settings alone. Accept the previous boolean format.
        input.replaceAll((key, value) -> value.toString().strip());
        // Older presets allowed frequencies up to 400%. Keep all their other settings.
        String noise=input.getProperty("cloudNoiseDensity");
        if(noise!=null && noise.matches("[1-3][0-9]{2}|400")) input.setProperty("cloudNoiseDensity","100");
        String metering = input.getProperty("autoExposure");
        if ("true".equalsIgnoreCase(metering) || "false".equalsIgnoreCase(metering))
            input.setProperty("autoExposure", Config.AutoExposure.parse(metering).name());
        merged.putAll(input);
        Config parsed = Config.parse(merged);
        var canonical = parsed.properties();
        // Config.parse tolerates damaged settings at startup. Import is transactional:
        // reject a malformed or out-of-range value instead of silently changing the draft.
        for (String key : input.stringPropertyNames())
            if (!canonical.getProperty(key).equalsIgnoreCase(input.getProperty(key)))
                return new Result("invalid", path, null);
        // Keep a partial edit linked exactly as it would be when cycling a single button.
        if (input.containsKey("upscaler") != input.containsKey("reconstruction")) {
            var quality = new QualityDraft(current);
            if (input.containsKey("upscaler")) quality.algorithm(parsed.upscaler());
            else quality.preset(parsed.reconstruction());
            canonical.setProperty("upscaler", quality.algorithm().name());
            canonical.setProperty("reconstruction", quality.preset().name());
        }
        new QualityDraft(Config.parse(canonical)).write(canonical);
        return new Result("imported", path, Config.parse(canonical));
    }
}
