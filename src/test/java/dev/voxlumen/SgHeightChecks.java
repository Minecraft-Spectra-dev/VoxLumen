package dev.voxlumen;

import java.util.Arrays;

/** Synthetic SGVK records. The offline suite does not need the optional mod. */
final class SgHeightChecks {
    private record Mesh(long key, int[] opaque, int[] faceCounts, int packY, int[] translucent) implements SgHeightTiles.Mesh {
        Mesh(long key, int[] opaque, int[] faceCounts, int packY) { this(key, opaque, faceCounts, packY, null); }
    }
    private record Models(int[] gpu) {}

    private static void upload(Object renderer, Mesh mesh, boolean packed) {
        SgHeightTiles.note(mesh, false);
        if (SgHeightTiles.upload(renderer, mesh.key(), packed) == null) throw new AssertionError("SGVK tile not captured");
    }

    static void run() {
        seaSurface();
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

    private static void seaSurface() {
        var cache = new DistantHeights();
        var renderer = new Object();
        int[] rows = new int[6 * 12];
        rows[9] = 4096 | 64;
        rows[1] = 31 << 16;
        rows[12 + 9] = 4096; // lava
        rows[24 + 9] = 64; // waterlogged block
        rows[36 + 9] = rows[9];
        rows[36 + 1] = 30 << 16; // flowing
        rows[48 + 9] = rows[60 + 9] = rows[9] | 128;
        rows[48 + 11] = (28 | 28 << 6 | 28 << 12 | 28 << 18) << 8;
        rows[60 + 11] = rows[48 + 11] - (1 << 8);
        int sea = 51, up = 1 << 27 | 1 << 14 | (4096 + sea);
        long key = DistantHeights.key(-1, 0, 1);
        int[] solid = {1 << 21 | 10 << 10, 1023, 1 << 21 | sea << 10 | 16 | 31 << 5, 0};
        int[] quads = {
                -34 ^ Integer.MIN_VALUE, 60, up | 16 << 17 | 1 << 22, 0xff00c000,
                -64, 0, up, 1, -62, 0, up, 2, -60, 0, up, 3,
                -58, 0, up, 4, -56, 0, up, 5, -54, 0, up, 99,
                -52, 0, up - 1, 0, -50, 0, up | 2 << 14, 0, -47, 0, up, 0
        };
        Mesh mesh = new Mesh(key, solid, new int[]{0, 2}, 32768 << 16, quads);
        try (var tiles = new SgHeightTiles(cache)) {
            tiles.begin(new Object(), sea);
            SgHeightTiles.models(renderer, new Models(rows));
            upload(renderer, mesh, true);
            short[] expected = new short[64];
            expected[0] = 1 << 3;
            expected[60] = expected[62] = Short.MIN_VALUE;
            expected[61] = -1;
            expected[63] = -2; // opaque top at X=16
            if (!Arrays.equals(expected, cache.seaMask(key))) throw new AssertionError("SGVK water coverage");
            upload(renderer, new Mesh(key, solid, mesh.faceCounts(), mesh.packY()), true);
            if (!Arrays.equals(new short[64], cache.seaMask(key))) throw new AssertionError("Stale water on dry tile");
            upload(renderer, mesh, true);
            SgHeightTiles.models(renderer, new Object());
            if (!Arrays.equals(new short[64], cache.seaMask(key))) throw new AssertionError("Stale model water flags");
        }
    }
}
