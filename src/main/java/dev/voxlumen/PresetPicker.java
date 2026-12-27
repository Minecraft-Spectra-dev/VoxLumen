package dev.voxlumen;

import org.lwjgl.BufferUtils;
import org.lwjgl.sdl.SDL_DialogFileCallback;
import org.lwjgl.sdl.SDL_DialogFileFilter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import static org.lwjgl.sdl.SDLDialog.*;
import static org.lwjgl.sdl.SDLError.SDL_GetError;
import static org.lwjgl.system.MemoryUtil.*;

/** Minecraft's own SDL window owns the asynchronous system dialog. */
final class PresetPicker {
    private static final AtomicReference<CompletableFuture<Optional<Path>>> OPEN = new AtomicReference<>();

    // The filter and callback must outlive the call, even when the screen goes away.
    private static final class Dialog {
        static final ByteBuffer NAME = utf8("VoxLumen (*.properties)"), PATTERN = utf8("properties");
        static final SDL_DialogFileFilter.Buffer FILTER = SDL_DialogFileFilter.create(1).name(NAME).pattern(PATTERN);
        static final SDL_DialogFileCallback CALLBACK = SDL_DialogFileCallback.create(PresetPicker::selected);

        private static ByteBuffer utf8(String value) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            return BufferUtils.createByteBuffer(bytes.length + 1).put(bytes).put((byte)0).flip();
        }
    }

    static CompletableFuture<Optional<Path>> choose(long window, boolean export) {
        var future = new CompletableFuture<Optional<Path>>();
        if (!OPEN.compareAndSet(null, future)) {
            return CompletableFuture.failedFuture(new IOException("A file picker is already open"));
        }
        try {
            if (export) SDL_ShowSaveFileDialog(Dialog.CALLBACK, 0, window, Dialog.FILTER, "VoxLumen-preset.properties");
            else SDL_ShowOpenFileDialog(Dialog.CALLBACK, 0, window, Dialog.FILTER, (String)null, false);
        } catch (RuntimeException | LinkageError error) {
            OPEN.compareAndSet(future, null);
            future.completeExceptionally(error);
        }
        return future;
    }

    // SDL may call from any thread and releases the strings immediately on return.
    private static void selected(long data, long files, int filter) {
        var future = OPEN.getAndSet(null);
        if (future == null) return;
        try {
            if (files == NULL) throw new IOException(SDL_GetError());
            long first = memGetAddress(files);
            future.complete(first == NULL ? Optional.empty() : Optional.of(Path.of(memUTF8(first))));
        } catch (IOException | RuntimeException | LinkageError error) {
            future.completeExceptionally(error);
        }
    }
}
