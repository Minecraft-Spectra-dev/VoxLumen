package dev.voxlumen;

import java.io.IOException;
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
        if (BuiltinPreset.selected(path) != null || BuiltinPreset.protectedTarget(target, live))
            return new Result("readOnly", target, null);
        if (target.equals(live) || (Files.exists(target) && Files.exists(live) && Files.isSameFile(target, live))
                || (target.getFileName().equals(live.getFileName()) && Files.isSameFile(target.getParent(), live.getParent())))
            return new Result("protected", target, null);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))
            return new Result("writeFailed", target, null);
        try {
            Config.writeFile(target, PresetFormat.encode(draft), replace);
        } catch (FileAlreadyExistsException existing) {
            return new Result("confirm", target, null);
        }
        return new Result("exported", target, null);
    }

    private static Result read(Path path, Config current) throws IOException {
        var builtin = BuiltinPreset.selected(path);
        if (builtin != null) return new Result("imported", path, builtin.load());
        if (!properties(path) || !Files.isRegularFile(path)) return new Result("invalid", path, null);
        byte[] bytes;
        try (var stream = Files.newInputStream(path)) { bytes = stream.readNBytes(LIMIT + 1); }
        if (bytes.length > LIMIT) return new Result("tooLarge", path, null);
        String raw = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        try {
            return new Result("imported", path, PresetFormat.decode(raw, current));
        } catch (PresetFormat.UnsupportedVersion e) {
            return new Result("unsupported", path, null);
        }
    }
}
