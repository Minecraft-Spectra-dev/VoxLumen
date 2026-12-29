package dev.voxlumen;

/** Observe accepted SGVK meshes on the render thread, before frustum and Hi-Z culling. */
public final class SgHeightTiles implements AutoCloseable {
    public interface Mesh {
        long key();
        int[] opaque();
        int[] faceCounts();
        int packY();
    }

    private static final ThreadLocal<SgHeightTiles> DRAW = new ThreadLocal<>();
    private final DistantHeights cache;
    private Object level, renderer;
    private Mesh pending;
    private boolean failed;

    SgHeightTiles(DistantHeights cache) { this.cache = cache; }

    void begin(Object world) {
        if (level != world) {
            close();
            level = world;
            failed = false;
        }
        if (world != null && !failed) DRAW.set(this);
    }

    void end() {
        if (DRAW.get() == this) DRAW.remove();
        pending = null;
    }

    @Override public void close() {
        end();
        if (renderer != null) release(renderer);
        level = null;
    }

    // SGVK checks isEmpty before replacing a resident tile. Workers and debug
    // queries check it too, so consume the candidate only on a matching upload.
    public static void note(Mesh mesh, boolean empty) {
        var draw = DRAW.get();
        if (draw != null) draw.pending = empty ? null : mesh;
    }

    public static SgHeightTiles upload(Object source, long id, boolean packed) {
        var draw = DRAW.get();
        if (draw == null) return null;
        Mesh mesh = draw.pending;
        draw.pending = null;
        try {
            if (mesh == null || mesh.key() != id) return null;
            if (draw.renderer != source) {
                if (draw.renderer != null) draw.release(draw.renderer);
                draw.renderer = source;
            }
            draw.store(id, mesh, packed);
            return draw;
        } catch (RuntimeException | LinkageError e) {
            draw.end();
            draw.failed = true;
            draw.release(draw.renderer);
            Config.LOG.warn("SGVK height data unavailable for this level", e);
            return null;
        }
    }

    public void remove(Object source, long id) {
        if (renderer == source) cache.remove(key(id));
    }

    public void release(Object source) {
        if (renderer != source) return;
        cache.clear();
        renderer = null;
        pending = null;
    }

    // Six level bits and two signed 29-bit tile coordinates.
    private static int tileX(long id) { return (int) (id << 6 >> 35); }
    private static int tileZ(long id) { return (int) (id << 35 >> 35); }
    private static long key(long id) { return DistantHeights.key(tileX(id), tileZ(id), (int) (id >>> 58)); }

    private void store(long id, Mesh mesh, boolean packed) {
        long key = key(id);
        int[] counts = mesh.faceCounts(), data = mesh.opaque();
        int level = (int) (id >>> 58), pack = mesh.packY();
        int shift = pack >>> 8 & 255, baseY = (pack >>> 16) - 32768;
        // Opaque faces are grouped by direction. Culling metadata can follow the last quad.
        if (counts == null || counts.length < 2 || counts[0] < 0 || counts[1] <= 0 || data == null
                || ((long) counts[0] + counts[1]) * (packed ? 2 : 4) > data.length
                || level > 25 || packed && shift > 14) {
            cache.remove(key);
            return;
        }
        long bx = (long) tileX(id) << (level + 5), bz = (long) tileZ(id) << (level + 5);
        short[] top = cache.edit(key);
        int end = counts[0] + counts[1];
        boolean valid = false;
        for (int i = counts[0]; i < end; i++) {
            int x, z, y, width, depth;
            if (packed) {
                // Packed records use grid offsets. The second word's sign bit is a detail flag.
                int p = data[2 * i], q = data[2 * i + 1];
                if ((p >>> 21 & 7) != 1) continue;
                x = p & 31;
                z = p >>> 5 & 31;
                y = baseY + ((p >>> 10 & 2047) << shift);
                width = (q & 31) + 1;
                depth = (q >>> 5 & 31) + 1;
            } else {
                // Expanded X is a signed 31-bit world coordinate. Its high bit can be a draw flag.
                int p = data[4 * i + 2];
                if ((p >>> 14 & 7) != 1 || p >>> 27 != level) continue;
                long dx = (data[4 * i] << 1 >> 1) - bx, dz = data[4 * i + 1] - bz;
                if (((dx | dz) & ((1L << level) - 1)) != 0
                        || dx < 0 || dz < 0 || (dx >> level) >= 32 || (dz >> level) >= 32) continue;
                x = (int) (dx >> level);
                z = (int) (dz >> level);
                y = (p & 16383) - 4096;
                width = (p >>> 17 & 31) + 1;
                depth = (p >>> 22 & 31) + 1;
            }
            if (x + width > 32 || z + depth > 32 || y <= Short.MIN_VALUE || y > Short.MAX_VALUE) continue;
            valid = true;
            int row = z * 32 + x;
            for (int v = 0; v < depth; v++, row += 32)
                for (int k = row; k < row + width; k++) if (top[k] < y) top[k] = (short) y;
        }
        if (!valid) cache.remove(key);
    }
}
