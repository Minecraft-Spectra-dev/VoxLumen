package dev.voxlumen;

import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.client.multiplayer.ClientLevel;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Observe accepted SGVK meshes on the render thread, before frustum and Hi-Z culling. */
public final class SgHeightTiles implements AutoCloseable {
    public interface Mesh {
        long key();
        int[] opaque();
        int[] translucent();
        int[] faceCounts();
        int packY();
    }

    public interface Run {
        int ox();
        int oz();
        int width();
        Object owner();
    }

    private static final ThreadLocal<SgHeightTiles> DRAW = new ThreadLocal<>();
    private final DistantHeights cache;
    private final DistantHeights.Residency residency;
    private final DistantFaces faces = new DistantFaces();
    private final Long2IntOpenHashMap masks = new Long2IntOpenHashMap();
    private List<?> published;
    private long version;
    private boolean drawn;
    private Object level, renderer, models, biomes, atlas;
    private SgFaceColors colors;
    private int[] rows;
    private int seaLevel;
    private Mesh pending;
    private boolean failed, synced;
    private ExecutorService arena;

    SgHeightTiles(DistantHeights cache) {
        this.cache = cache;
        residency = cache.retainVisible();
    }

    void begin(Object world) {
        begin(world, world instanceof ClientLevel game ? game.getSeaLevel() : Integer.MIN_VALUE);
    }

    void begin(Object world, int seaLevel) {
        if (level != world) {
            close();
            level = world;
            failed = false;
        }
        drawn = synced = false;
        this.seaLevel = seaLevel;
        if (world != null && !failed) DRAW.set(this);
    }

    void end() {
        if (DRAW.get() == this) DRAW.remove();
        pending = null;
        if (arena != null && (!synced || !SgMaterials.materialPass())) stopArena();
    }

    // SGVK has one pending spare per renderer. Reuse its first allocation
    // thread for later requests, only while this observer owns the renderer.
    public static Executor arenaExecutor(Object source, Executor original) {
        var draw = DRAW.get();
        if (draw == null || source == null || !SgMaterials.materialPass()) return original;
        // The first request can precede syncTables and the first mesh.
        if (draw.renderer != null && draw.renderer != source) return original;
        draw.renderer = source;
        if (draw.arena == null) draw.arena = Executors.newSingleThreadExecutor(
                Thread.ofPlatform().daemon().name("VoxLumen SGVK spare arena").factory());
        return draw.arena;
    }

    private void stopArena() {
        if (arena == null) return;
        // Never interrupt accepted work. SGVK joins its own future on close.
        arena.shutdown();
        arena = null;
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

    // syncTables precedes the mesh uploads. Its fixed-capacity model table is
    // updated in place, so only resolve the field once per resource generation.
    static void models(Object source, Object models) {
        models(source, models, null, null);
    }

    public static SgHeightTiles models(Object source, Object models, Object biomes, Object atlas) {
        var draw = DRAW.get();
        if (draw == null) return null;
        draw.synced = true;
        if (draw.renderer == source && draw.models == models
                && draw.biomes == biomes && draw.atlas == atlas) return draw;
        if (draw.renderer != null && draw.renderer != source) draw.release(draw.renderer);
        if (draw.rows != null && draw.models != models) draw.cache.clearSea();
        draw.faces.clear();
        draw.published = null;
        draw.colors = null;
        draw.renderer = source;
        draw.models = models;
        draw.biomes = biomes;
        draw.atlas = atlas;
        draw.rows = null;
        if (models == null) return draw;
        try {
            var field = models.getClass().getDeclaredField("gpu");
            if (field.trySetAccessible() && field.get(models) instanceof int[] data) draw.rows = data;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // A different model ABI still allows the height data to be used.
        }
        draw.colors = SgFaceColors.open(source, models, biomes, draw.rows);
        return draw;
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

    // SGVK keeps parents resident beneath their children. Only the published
    // list and its four-bit masks describe which surfaces the camera can see.
    public static void masks(Object source, Long2IntMap masks) {
        var draw = DRAW.get();
        if (draw == null || draw.renderer != source || draw.masks.equals(masks)) return;
        draw.published = null;
        draw.masks.clear();
        draw.masks.putAll(masks);
    }

    public static void visible(Object source, List<?> opaque, long version, Object ghost) {
        var draw = DRAW.get();
        if (draw == null || draw.renderer != source) return;
        if (draw.published != opaque || draw.version != version) {
            draw.faces.beginList();
            draw.residency.beginList();
            Object previous = null;
            for (int i = 0; i < opaque.size(); i++) {
                if (!(opaque.get(i) instanceof Run run)) return;
                Object owner = run.owner();
                if (owner == previous || owner == ghost) continue;
                previous = owner;
                int width = run.width();
                int level = Integer.numberOfTrailingZeros(width) - 5;
                if (level < 0 || level > DistantHeights.MAX_LEVEL || width != 32 << level) continue;
                long key = DistantHeights.key(run.ox() >> (5 + level), run.oz() >> (5 + level), level);
                // transitionClock advances to the end of the fade, so outgoing
                // quadrants in bits 4..7 are already absent from the raster.
                int bits = draw.masks.get(key);
                int mask = (bits | bits >>> 4) & 15;
                draw.residency.show(key, mask);
                if (level <= DistantFaces.MAX_LEVEL) draw.faces.show(key, mask);
            }
            draw.residency.endList();
            draw.published = opaque;
            draw.version = version;
        }
        draw.residency.restore();
        draw.drawn = draw.colors != null;
    }

    DistantFaces visibleFaces() { return drawn ? faces : null; }

    public void remove(Object source, long id) {
        if (renderer != source) return;
        long key = key(id);
        cache.remove(key);
        faces.remove(key);
    }

    public void release(Object source) {
        if (renderer != source) return;
        stopArena();
        cache.clear();
        faces.clear();
        masks.clear();
        published = null;
        drawn = false;
        colors = null;
        biomes = atlas = null;
        renderer = null;
        rows = null;
        models = null;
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
        if (level <= DistantFaces.MAX_LEVEL && colors != null) {
            int x = tileX(id), z = tileZ(id);
            int[] records = colors.collect(x, z, level, counts, data, pack, packed);
            if (records == null) faces.remove(key);
            else faces.put(x, z, level, records);
        }
        // Opaque faces are grouped by direction. Culling metadata can follow the last quad.
        if (counts == null || counts.length < 2 || counts[0] < 0 || counts[1] <= 0 || data == null
                || ((long) counts[0] + counts[1]) * (packed ? 2 : 4) > data.length
                || level > DistantHeights.MAX_LEVEL || packed && shift > 14) {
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
        else if (rows != null) water(key, mesh.translucent(), level, bx, bz, top);
    }

    // SGVK always expands translucent quads, even beside packed solid ones.
    // Only the actual flat source-water surface can bridge a missing raster tile.
    private void water(long key, int[] data, int level, long bx, long bz, short[] top) {
        if (data == null || (data.length & 3) != 0) return;
        short[] mask = null;
        for (int i = 0; i < data.length; i += 4) {
            int p = data[i + 2];
            if ((p >>> 14 & 7) != 1 || (p & 16383) - 4096 != seaLevel || p >>> 27 != level) continue;
            int row = (data[i + 3] & 16383) * 12;
            if (row + 11 >= rows.length || !sourceWater(row)) continue;
            long dx = (data[i] << 1 >> 1) - bx, dz = data[i + 1] - bz;
            if (((dx | dz) & ((1L << level) - 1)) != 0
                    || dx < 0 || dz < 0 || (dx >> level) >= 32 || (dz >> level) >= 32) continue;
            int x = (int) (dx >> level), z = (int) (dz >> level);
            int endX = x + (p >>> 17 & 31) + 1, endZ = z + (p >>> 22 & 31) + 1;
            if (endX > 32 || endZ > 32) continue;
            if (mask == null) mask = cache.seaMask(key);
            for (int v = z; v < endZ; v++)
                for (int k = v * 32 + x; k < v * 32 + endX; k++)
                    if (top[k] < seaLevel) mask[k >> 4] |= (short) (1 << (k & 15));
        }
    }

    private boolean sourceWater(int row) {
        int flags = rows[row + 9];
        if ((flags & (4096 | 64)) != (4096 | 64)) return false; // fluid geometry and water tag
        // The source is inset 1/9 block. Corner variants round 8/9 to 28/32.
        if ((flags & 128) == 0) return (rows[row + 1] >>> 16 & 31) == 31;
        return (rows[row + 11] >>> 8) == (28 | 28 << 6 | 28 << 12 | 28 << 18);
    }
}
