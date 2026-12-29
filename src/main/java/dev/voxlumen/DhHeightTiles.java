package dev.voxlumen;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;

/** Observe DH's pooled quad records on the builder thread. The render thread
 * only publishes completed, non-retired sections to the shared height cache. */
public final class DhHeightTiles implements AutoCloseable {
    private record Source(Object level, int minY, ConcurrentLinkedQueue<Section> changes) {}
    private static final AtomicReference<Source> ACTIVE = new AtomicReference<>();
    private final DistantHeights heights;
    private final Long2ObjectOpenHashMap<Section> installed = new Long2ObjectOpenHashMap<>();
    private Object owner;
    private Source source;

    public DhHeightTiles(DistantHeights heights) { this.heights = heights; }

    public void begin(Object level) {
        if (owner == level) return;
        close();
        owner = level;
        if (level == null) return;
        try {
            int minY = (int) level.getClass().getMethod("getMinHeight").invoke(level);
            source = new Source(level, minY, new ConcurrentLinkedQueue<>());
            ACTIVE.set(source);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Config.LOG.warn("Cannot read the Distant Horizons height origin", e);
        }
    }

    @Override public void close() {
        owner = null;
        detach();
    }

    boolean watching() { return source != null; }

    void idle(Object level) {
        if (owner == level) flush();
        else close();
    }

    private void detach() {
        if (source == null) return;
        ACTIVE.compareAndSet(source, null);
        Section pending;
        while ((pending = source.changes.poll()) != null) pending.data = null;
        source = null;
        installed.clear();
        heights.clear();
    }

    public static Section capture(long pos, Object level, Object format, List<ByteBuffer> opaque,
                                  List<ByteBuffer> withoutSsao) {
        var s = ACTIVE.get();
        if (s == null || s.level != level || !(format instanceof Enum<?> f)
                || !"INDEXED_POS_TEXTURE_SIZE_COLORS_OFFSET_BLOCK_MATERIAL_META".equals(f.name())) return null;
        // A DhSectionPos has a log2 block width followed by signed 28-bit X and Z.
        int detail = ((int) pos & 127) - 6;
        if (detail < 0 || detail > 25) return null;
        try {
            var section = new Section(pos, s.changes);
            section.read(opaque, s.minY, detail);
            section.read(withoutSsao, s.minY, detail);
            return section;
        } catch (RuntimeException | LinkageError e) {
            // A builder from the old level may fail after its replacement has started.
            if (ACTIVE.compareAndSet(s, null)) {
                Config.LOG.warn("Distant Horizons height data unavailable for this level", e);
            }
            return null;
        }
    }

    public static final class Section {
        private final long pos;
        private final ConcurrentLinkedQueue<Section> changes;
        private short[] data;
        private int mask;
        private volatile boolean retired;

        private Section(long pos, ConcurrentLinkedQueue<Section> changes) {
            this.pos = pos;
            this.changes = changes;
        }

        // Called by DH only when all buffers are uploaded, or when this container closes.
        public void uploaded(boolean value) {
            if (!value) retired = true;
            var live = ACTIVE.get();
            if (live != null && live.changes == changes) {
                changes.add(this);
                if (ACTIVE.get() == live) return;
                // The render thread may have drained this queue between the check and publication.
                changes.remove(this);
            }
            data = null;
        }

        private void read(List<ByteBuffer> buffers, int minY, int detail) {
            if (buffers == null) return;
            for (var buffer : buffers) {
                if (buffer == null || (buffer.remaining() & 31) != 0) continue;
                var b = buffer.order() == ByteOrder.LITTLE_ENDIAN ? buffer : buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN);
                for (int p = b.position(); p <= b.limit() - 32; p += 32) {
                    // DH 3.5 terrain_decode.glsl. Keep only whole upward box faces.
                    // Models, partial fluid tops and sides do not define a column.
                    int meta = b.getInt(p + 28);
                    if ((meta >>> 8 & 63) != 1 || (meta >>> 16 & 255) != detail || b.getInt(p + 20) != 0) continue;
                    int material = b.getInt(p + 24) >>> 24;
                    if (material == 12 || material == 14) continue; // water and air
                    int xy = b.getInt(p), size = b.getInt(p + 8);
                    int x = xy & 65535, z = b.getInt(p + 4) & 65535, y = minY + (xy >>> 16);
                    int endX = x + (size & 65535), endZ = z + (size >>> 16);
                    if (endX <= x || endX > 64 || endZ <= z || endZ > 64 || y <= Short.MIN_VALUE || y > Short.MAX_VALUE)
                        continue;
                    if (data == null) {
                        data = new short[4096];
                        Arrays.fill(data, Short.MIN_VALUE);
                    }
                    int strip = (x < 32 ? 1 : 0) | (endX > 32 ? 2 : 0);
                    if (z < 32) mask |= strip;
                    if (endZ > 32) mask |= strip << 2;
                    for (int row = z * 64; row < endZ * 64; row += 64)
                        for (int i = row + x; i < row + endX; i++) if (data[i] < y) data[i] = (short) y;
                }
            }
        }
    }

    public void flush() {
        if (source == null) return;
        if (source != ACTIVE.get()) {
            detach();
            return;
        }
        Section section;
        while ((section = source.changes.poll()) != null) {
            long pos = section.pos;
            short[] data = section.data;
            section.data = null;
            if (section.retired) {
                // A delayed close must not evict a replacement at the same position.
                if (!installed.remove(pos, section)) continue;
                data = null;
            } else if (installed.put(pos, section) == section) continue;
            int level = ((int) pos & 127) - 6;
            int tx = (int) (pos >>> 8) << 4 >> 3, tz = (int) (pos >> 36) * 2;
            for (int i = 0; i < 4; i++) {
                long key = DistantHeights.key(tx + (i & 1), tz + (i >> 1), level);
                if (data == null || (section.mask & (1 << i)) == 0) {
                    heights.remove(key);
                    continue;
                }
                short[] tile = heights.edit(key);
                int base = (i & 1) * 32 + (i >> 1) * 2048;
                for (int row = 0; row < 32; row++)
                    System.arraycopy(data, base + row * 64, tile, row * 32, 32);
            }
        }
    }
}
