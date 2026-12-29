package dev.voxlumen;

import java.util.Arrays;

/** Synthetic SGVK records. The offline suite does not need the optional mod. */
final class SgHeightChecks {
    private record Mesh(long key, int[] opaque, int[] faceCounts, int packY) implements SgHeightTiles.Mesh {}

    private static void upload(Object renderer, Mesh mesh, boolean packed) {
        SgHeightTiles.note(mesh, false);
        if (SgHeightTiles.upload(renderer, mesh.key(), packed) == null) throw new AssertionError("SGVK tile not captured");
    }

    static void run() {
        var cache = new DistantHeights();
        Object world = new Object(), renderer = new Object();
        int tx = -19, tz = 7, level = 3;
        long key = DistantHeights.key(tx, tz, level);
        long id = (long) level << 58 | (tx & 0x1fffffffL) << 29 | tz;
        int[] faces = {1, 2, 0, 0, 0, 0};
        int base = (-64 + 32768) << 16 | 1 << 8;
        // A down face, two overlapping tops, and a non-quad tail. A strip bit is set on the wider top.
        var packed = new Mesh(id, new int[]{
                700 << 10, 1023,
                29 | 17 << 5 | 3 << 10 | 1 << 21 | 255 << 24, 2 | 1 << 5 | 1 << 31,
                30 | 17 << 5 | 90 << 10 | 1 << 21, 0,
                1 << 21 | 800 << 10, 1023
        }, faces, base);
        int x = tx * 256 + 29 * 8, z = tz * 256 + 17 * 8;
        int up = 1 << 14 | level << 27;
        var expanded = new Mesh(id, new int[]{
                0, 0, 0, 0,
                x ^ Integer.MIN_VALUE, z, up | 4038 | 2 << 17 | 1 << 22, 0xc000,
                x + 8, z, up | 4212, 0
        }, faces, base);
        try (var tiles = new SgHeightTiles(cache)) {
            tiles.begin(world);
            upload(renderer, packed, true);
            short[] expected = new short[1024];
            Arrays.fill(expected, Short.MIN_VALUE);
            for (int row : new int[]{17, 18}) Arrays.fill(expected, row * 32 + 29, row * 32 + 32, (short) -58);
            expected[17 * 32 + 30] = 116;
            if (!Arrays.equals(expected, cache.get(key))) throw new AssertionError("Packed SGVK top faces");
            tiles.remove(new Object(), id);
            if (cache.get(key) == null) throw new AssertionError("Unrelated renderer evicted SGVK tile");
            tiles.remove(renderer, id);
            if (cache.get(key) != null) throw new AssertionError("Unloaded SGVK tile still visible");
            upload(renderer, expanded, false);
            if (!Arrays.equals(expected, cache.get(key))) throw new AssertionError("Expanded SGVK top faces");
            upload(renderer, new Mesh(id, new int[2], faces, base), true);
            if (cache.get(key) != null) throw new AssertionError("Truncated SGVK tile left stale heights");
            upload(renderer, packed, true);
            tiles.end();
            tiles.begin(world);
            if (!Arrays.equals(expected, cache.get(key))) throw new AssertionError("Lost resident SGVK tile on a new frame");
            tiles.end();
            tiles.begin(new Object());
            if (cache.get(key) != null) throw new AssertionError("SGVK tile survived level change");
            upload(renderer, packed, true);
            var replacement = new DistantHeights();
            try (var current = new SgHeightTiles(replacement)) {
                current.begin(new Object());
                SgHeightTiles.note(packed, false);
                tiles.end();
                tiles.release(renderer);
                if (SgHeightTiles.upload(renderer, id, true) != current || !Arrays.equals(expected, replacement.get(key)))
                    throw new AssertionError("Previous SGVK observer removed the new upload");
            }
            if (replacement.get(key) != null) throw new AssertionError("SGVK observer retained tiles after shutdown");
        }
        SgHeightTiles.note(packed, false);
        if (cache.get(key) != null || SgHeightTiles.upload(renderer, id, true) != null)
            throw new AssertionError("SGVK observer escaped draw scope");
    }
}
