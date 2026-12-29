package dev.voxlumen;

import java.util.Arrays;

/** Secondary-ray geometry from uploaded SGVK quads and the atlas's own 1x1 mip. */
public final class SgFaceColors {
    public interface Atlas {
        long[] vl$faceColors();
    }

    // A static 16x16 sprite occupies one slot in a 128-column atlas.
    // Keep the alpha so a real black texel is distinct from an unavailable tile.
    public static void capture(long[] palette, int slot, int[][][] chain) {
        if (slot < 0 || slot >= palette.length) return;
        palette[slot] = 0;
        if (chain == null || chain.length < 2) return;
        for (int i = 0; i < 2; i++)
            if (chain[i] == null || chain[i].length < 5 || chain[i][4] == null || chain[i][4].length != 1) return;
        palette[slot] = Integer.toUnsignedLong(chain[0][4][0]) | (long) (chain[1][4][0] & 255) << 32;
    }

    private final int[] rows, properties, tints;
    private final long[] palette;
    private int[] scratch = new int[0];

    private SgFaceColors(int[] rows, int[] properties, int[] tints, long[] palette) {
        this.rows = rows;
        this.properties = properties;
        this.tints = tints;
        this.palette = palette;
    }

    // All tables are fixed-size and updated in place. Bind only on a resource change.
    static SgFaceColors open(Object renderer, Object models, Object biomes, int[] rows) {
        if (rows == null || biomes == null) return null;
        try {
            if (field(renderer, "fZxwXuJiQP") instanceof Atlas atlas
                    && field(models, "fhhMiGcaFK") instanceof int[] properties
                    && field(biomes, "colors") instanceof int[] tints && tints.length == 3072)
                return new SgFaceColors(rows, properties, tints, atlas.vl$faceColors());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}
        return null;
    }

    private static Object field(Object source, String name) throws ReflectiveOperationException {
        var field = source.getClass().getDeclaredField(name);
        return field.trySetAccessible() ? field.get(source) : null;
    }

    private boolean solid(int model, int row) {
        // SGVK's CPU flags distinguish occluders, transparent blocks, glass and leaves.
        if (model >= properties.length || row + 11 >= rows.length
                || (properties[model] & (1 | 2 | 4 | 1024 | 2048)) != 1
                || (rows[row + 9] & (16 | 32 | 64 | 128 | 4096)) != 0) return false;
        // All six faces must exist, cover the whole cell and have zero inset.
        // Also exclude cutouts and leaves. Bit 23 marks tinted pixels.
        for (int i = 0; i < 6; i++)
            if ((rows[row + i] & 0x17fffff) != 0x40f0f0) return false;
        return true;
    }

    private static int channel(int color, int tint, int mask) {
        return ((color & 255) * (65025 - mask * (255 - (tint & 255))) + 32512) / 65025;
    }

    // Return the same byte order as packUnorm4x8 in lod_mesh.comp.
    private int color(int row, int face, int biome) {
        int tile = rows[row + 6 + (face >> 1)] >>> ((face & 1) * 16) & 65535;
        if (tile >= palette.length) return -1;
        long sample = palette[tile];
        int rgb = (int) sample, mask = (int) (sample >>> 32), kind = rows[row + 9] & 7;
        if ((rgb >>> 24) != 255) return -1;
        if (kind == 0 || mask == 0) return Integer.reverseBytes(rgb) >>> 8;
        int tint;
        if (kind <= 4) tint = tints[biome * 4 + kind - 1];
        else if (kind == 5) tint = rows[row + 10];
        else if (kind == 6) tint = tints[1024 + biome * 8 + Math.clamp(rows[row + 10], 0, 7)];
        else return -1;
        return channel(rgb >> 16, tint >> 16, mask) | channel(rgb >> 8, tint >> 8, mask) << 8
                | channel(rgb, tint, mask) << 16;
    }

    int[] collect(int tx, int tz, int level, int[] counts, int[] data, int packY, boolean packed) {
        if (level < 0 || level > DistantFaces.MAX_LEVEL || counts == null || counts.length != 6 || data == null) return null;
        int step = packed ? 2 : 4, total = 0;
        for (int count : counts) {
            if (count < 0 || count > data.length / step - total) return null;
            total += count;
        }
        int shift = packY >>> 8 & 255, base = (packY >>> 16) - 32768 + 4096;
        if (total == 0 || total > Integer.MAX_VALUE / 3 || packed && shift > 14) return null;
        if (scratch.length < total * 3) scratch = new int[total * 3];
        // Packed X/Z are already local cells. Expanded X/Z are grid-aligned world blocks.
        // The Y coordinate and height of a side face are in blocks at every level.
        long bx = (long) tx << (level + 5), bz = (long) tz << (level + 5);
        long outside = ~(31L << level);
        int used = 0, previous = -1, rgb = -1, emission = 0;
        // Each face group is followed immediately by the next. The trailing cull boxes are not quads.
        for (int i = 0; i < total * step; i += step) {
            int x, z, y, face, model, biome, light, size;
            if (packed) {
                int lo = data[i], hi = data[i + 1];
                x = lo & 31;
                z = lo >>> 5 & 31;
                y = base + ((lo >>> 10 & 2047) << shift);
                face = lo >>> 21 & 7;
                light = lo >>> 24;
                size = hi & 1023;
                biome = hi >>> 10 & 255;
                model = hi >>> 18 & 8191;
            } else {
                int p = data[i + 2], q = data[i + 3];
                if (p >>> 27 != level) continue;
                long dx = (data[i] << 1 >> 1) - bx, dz = data[i + 1] - bz;
                if (((dx | dz) & outside) != 0) continue;
                x = (int) (dx >> level);
                z = (int) (dz >> level);
                y = p & 16383;
                face = p >>> 14 & 7;
                size = p >>> 17 & 1023;
                model = q & 16383;
                biome = q >>> 16 & 255;
                light = q >>> 24;
            }
            // Width runs along X for horizontal and Z-facing planes, along Z for X-facing ones.
            if (face >= 6 || y < 0 || y > 16383 || (face < 4 ? x : z) + (size & 31) >= 32
                    || face < 2 && z + (size >> 5) >= 32) continue;
            // Adjacent quads often share a model, face and tint, but carry different light.
            int material = model | face << 14 | biome << 17;
            if (material != previous) {
                previous = material;
                int row = model * 12;
                rgb = solid(model, row) ? color(row, face, biome) : -1;
                if (rgb >= 0) emission = rows[row + 9] >>> 8 & 15;
            }
            if (rgb < 0) continue;
            int sky = ((light & 15) * 7 + 7) / 15, block = ((light >>> 4) * 3 + 7) / 15;
            int tag = emission == 0 ? face | sky << 3 | block << 6 : 7 | emission << 3 | (light & 8) << 4;
            scratch[used++] = x | z << 5 | y << 10 | face << 24;
            scratch[used++] = rgb | tag << 24;
            scratch[used++] = size;
        }
        return used == 0 ? null : Arrays.copyOf(scratch, used);
    }
}
