package dev.voxlumen;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;

/** Synthetic SGVK records. The offline suite does not need the optional mod. */
final class SgHeightChecks {
    private record Mesh(long key, int[] opaque, int[] faceCounts, int packY, int[] translucent) implements SgHeightTiles.Mesh {
        Mesh(long key, int[] opaque, int[] faceCounts, int packY) { this(key, opaque, faceCounts, packY, null); }
    }
    private record Models(int[] gpu) {}
    private record Run(int ox, int oz, int width, Object owner) implements SgHeightTiles.Run {}

    private static void upload(Object renderer, Mesh mesh, boolean packed) {
        SgHeightTiles.note(mesh, false);
        if (SgHeightTiles.upload(renderer, mesh.key(), packed) == null) throw new AssertionError("SGVK tile not captured");
    }

    private static void spareArena() {
        Object renderer = new Object();
        Executor fallback = Runnable::run;
        var ready = new CompletableFuture<Thread>();
        var finish = new CompletableFuture<Void>();
        try (var observer = new SgHeightTiles(new DistantHeights());
             var layer = SgMaterials.begin(null, null, new DistantOpaque(), true)) {
            if (SgHeightTiles.arenaExecutor(renderer, fallback) != fallback)
                throw new AssertionError("Out-of-scope arena");
            Object world = new Object();
            observer.begin(world);
            var pool = (ExecutorService) SgHeightTiles.arenaExecutor(renderer, fallback);
            Thread first = CompletableFuture.supplyAsync(Thread::currentThread, pool).join();
            if (SgHeightTiles.models(renderer, new Object(), null, null) != observer)
                throw new AssertionError("Missing first-frame renderer owner");
            observer.end();
            observer.begin(world);
            upload(renderer, new Mesh(1, new int[]{1 << 21, 0}, new int[]{0, 1}, 32768 << 16), true);
            if (SgHeightTiles.arenaExecutor(new Object(), fallback) != fallback)
                throw new AssertionError("Unrelated arena");
            try (var disabled = SgMaterials.begin(null, null, new DistantOpaque(), false)) {
                if (SgHeightTiles.arenaExecutor(renderer, fallback) != fallback)
                    throw new AssertionError("Disabled arena");
            }
            var failure = new IllegalStateException();
            try {
                CompletableFuture.runAsync(() -> { throw failure; }, pool).join();
                throw new AssertionError("Lost arena failure");
            } catch (CompletionException e) {
                if (e.getCause() != failure) throw e;
            }
            if (SgHeightTiles.arenaExecutor(renderer, fallback) != pool) throw new AssertionError("Arena unexpectedly changed");
            var pending = CompletableFuture.supplyAsync(() -> {
                ready.complete(Thread.currentThread());
                finish.join();
                return Thread.currentThread().isInterrupted();
            }, pool);
            if (ready.join() != first || first == Thread.currentThread() || !first.isDaemon())
                throw new AssertionError("Did not reuse arena worker");
            observer.begin(new Object());
            if (!pool.isShutdown() || pending.isDone())
                throw new AssertionError("Arena lifetime crossed worlds");
            finish.complete(null);
            if (pending.join()) throw new AssertionError("Interrupted pending arena allocation");
        } finally {
            finish.complete(null);
        }
    }

    static void run() {
        spareArena();
        seaSurface();
        residency();
        shadowWindow();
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

    private static long cell(long[] grid, int x, int z) {
        int u = x - (int) grid[0], v = z - (int) (grid[0] >> 32);
        return grid[2 + u + v * (int) grid[1]];
    }

    private static void shadowWindow() {
        var cache = new DistantHeights();
        var renderer = new Object();
        var ghost = new Object();
        try (var tiles = new SgHeightTiles(cache)) {
            tiles.begin(new Object());
            SgHeightTiles.models(renderer, new Object());
            var lookup = cache.retainVisible();
            long parent = DistantHeights.key(-1, -1, 1), child = DistantHeights.key(-2, -2, 0);
            cache.edit(parent)[0] = 72;
            cache.edit(child)[0] = 90;
            cache.edit(DistantHeights.key(-1, -2, 0))[0] = 130; // resident, currently hidden
            cache.edit(DistantHeights.key(2, 0, 1))[0] = 95;
            cache.edit(DistantHeights.key(4, 0, 0))[0] = 127; // off-screen caster
            Run coarse = new Run(-64, -64, 64, new Object());
            Run visible = new Run(-64, -64, 32, new Object());
            Run missing = new Run(-64, -32, 32, new Object());
            Run retired = new Run(-32, -64, 32, ghost);
            var masks = new Long2IntOpenHashMap();
            masks.put(parent, 1 | 4 << 4);
            SgHeightTiles.masks(renderer, masks);
            var runs = java.util.List.of(visible, missing, retired, coarse);
            SgHeightTiles.visible(renderer, runs, 1, ghost);
            long[] grid = lookup.updateWindow(-1, 0, cache.rebuild());
            int base = (DistantHeights.MASK + 1) * 4 + 4 + 256 * 256 * 2;
            long p = cell(grid, -1, -2);
            if (grid[1] != 256 || (int) grid[0] != -129 || (int) (grid[0] >> 32) != -128
                    || (p >>> 32) != base || (p & 255) != 1 || (short) (p >> 16) != 72
                    || (short) (cell(grid, -2, -2) >> 16) != 90 || cell(grid, -2, -1) != 0
                    || cell(grid, -1, -1) != p || (short) (cell(grid, 4, 0) >> 16) != 127
                    || (short) (cell(grid, 5, 0) >> 16) != 95 || (cell(grid, 3, 0) >>> 32) != 0 || (cell(grid, 3, 0) & 0xff00) == 0)
                throw new AssertionError("SGVK shadow coverage, hidden detail or off-screen caster");
            SgHeightTiles.visible(renderer, runs.reversed(), 2, ghost);
            if (lookup.updateWindow(-32, 31, false) != null)
                throw new AssertionError("Equivalent list or sub-tile movement refreshed SGVK shadows");
            SgHeightTiles.masks(renderer, new Long2IntOpenHashMap());
            SgHeightTiles.visible(renderer, java.util.List.of(coarse), 3, ghost);
            grid = lookup.updateWindow(-1, 0, false);
            if ((p & 0xff00) != 0 || cell(grid, -2, -2) != (p | 256) || cell(grid, -2, -1) != (p | 256))
                throw new AssertionError("Hidden SGVK child overrode the drawn parent");
            cache.edit(parent)[0] = 81;
            grid = lookup.updateWindow(-1, 0, cache.rebuild());
            if ((short) (cell(grid, -2, -2) >> 16) != 81)
                throw new AssertionError("Stale maximum in SGVK shadow window");
            // An ancestor can still overlap a partially selected page during a hand-off.
            cache.edit(DistantHeights.key(-1, -1, 2))[0] = 61;
            SgHeightTiles.masks(renderer, masks);
            SgHeightTiles.visible(renderer, java.util.List.of(coarse, new Run(-128, -128, 128, new Object())), 4, ghost);
            grid = lookup.updateWindow(-1, 0, cache.rebuild());
            if ((short) (cell(grid, -2, -2) >> 16) != 90 || cell(grid, -2, -1) != 0)
                throw new AssertionError("Overlapping parent lost a finer caster or filled an empty quadrant");
            int x = 29_999_999, z = -29_999_999;
            cache.edit(DistantHeights.key(x >> 5, z >> 5, 0))[0] = -17;
            grid = lookup.updateWindow(x, z, cache.rebuild());
            if ((short) (cell(grid, x >> 5, z >> 5) >> 16) != -17)
                throw new AssertionError("Signed SGVK shadow window at world border");
        }
        try (var late = new DistantHeights()) {
            late.edit(DistantHeights.key(-1, 0, 25))[0] = 200;
            late.rebuild();
            var lookup = late.retainVisible();
            var grid = lookup.updateWindow(-29_999_999, 29_999_999, late.rebuild());
            long page = cell(grid, -29_999_999 >> 5, 29_999_999 >> 5);
            if ((page & 255) != 25 || (page >>> 32) != (DistantHeights.MASK + 1) * 4 + 4 + 256 * 256 * 2)
                throw new AssertionError("Late SGVK window retained the old page offset");
            // An aligned root spans the entire window. A single finer tile
            // must then split only its ancestors, including the last rows.
            grid = lookup.updateWindow(-4096, 4096, false);
            long root = (page & ~0xff00L) | 8 << 8;
            if (cell(grid, -256, 0) != root || cell(grid, -1, 255) != root)
                throw new AssertionError("Incomplete expansion of the SGVK shadow window");
            late.edit(DistantHeights.key(-256, 0, 0))[0] = 80;
            grid = lookup.updateWindow(-4096, 4096, late.rebuild());
            if ((short) (cell(grid, -256, 0) >> 16) != 80 || (cell(grid, -255, 1) & 0xff00) != 0
                    || (cell(grid, -249, 7) & 0xff00) != 2 << 8 || (cell(grid, -1, 255) & 0xff00) != 7 << 8)
                throw new AssertionError("A finer caster changed neighbouring SGVK spans");
        }
    }

    private static void residency() {
        var cache = new DistantHeights();
        var renderer = new Object();
        var ghost = new Object();
        try (var tiles = new SgHeightTiles(cache)) {
            tiles.begin(new Object());
            SgHeightTiles.models(renderer, new Object());
            var runs = new ArrayList<Run>();
            // No face atlas is available, but the height pages are still usable.
            long first = DistantHeights.key(-11, 30, 0);
            long coarse = DistantHeights.key(-1, 0, 6);
            short[] top = cache.edit(first);
            top[0] = -150;
            top[1] = 104; // 254 above the minimum, alongside empty columns
            short[] expected = top.clone();
            cache.seaMask(first)[7] = 33;
            runs.add(new Run(-352, 960, 32, new Object()));
            short[] cliff = cache.edit(coarse);
            cliff[15] = -300;
            cliff[16] = 300;
            runs.add(new Run(-2048, 0, 2048, new Object()));
            for (int i = 0; i < 80; i++) {
                long key = DistantHeights.key(i, 1, 0);
                cache.edit(key)[6] = (short) (70 + i);
                cache.seaMask(key)[1] = 7;
                runs.add(new Run(i * 32, 32, 32, i == 0 ? ghost : new Object()));
            }
            // Force the original pages out while keeping SGVK's meshes live.
            for (int i = 0; i < DistantHeights.CAPACITY; i++)
                cache.edit(DistantHeights.key(i, 2, 0))[0] = 42;
            if (cache.get(first) != null) throw new AssertionError("SGVK eviction fixture");
            var masks = new Long2IntOpenHashMap();
            masks.put(DistantHeights.key(1, 1, 0), 15);
            SgHeightTiles.masks(renderer, masks);
            SgHeightTiles.visible(renderer, runs, 1, ghost);
            if (!Arrays.equals(cache.get(first), expected) || cache.seaMask(first)[7] != 33
                    || cache.get(coarse)[15] != -300 || cache.get(coarse)[16] != 300)
                throw new AssertionError("Lost visible SGVK height or water");
            long last = DistantHeights.key(79, 1, 0);
            if (cache.get(last) != null) throw new AssertionError("Unbounded SGVK restore batch");
            long gone = DistantHeights.key(77, 1, 0), fresh = DistantHeights.key(78, 1, 0);
            tiles.remove(renderer, gone);
            cache.edit(fresh)[6] = 9;
            cache.clearSea();
            SgHeightTiles.visible(renderer, runs, 1, ghost);
            if (cache.get(last)[6] != 149 || cache.seaMask(last)[1] != 0
                    || cache.get(gone) != null || cache.get(fresh)[6] != 9
                    || cache.get(DistantHeights.key(0, 1, 0)) != null || cache.get(DistantHeights.key(1, 1, 0)) != null)
                throw new AssertionError("SGVK page replayed stale data or hidden geometry");
            // A long upload burst must not evict the published working set.
            for (int i = 0; i < DistantHeights.CAPACITY; i++)
                cache.edit(DistantHeights.key(i, 3, 0))[0] = 43;
            if (!Arrays.equals(cache.get(first), expected) || cache.get(last)[6] != 149
                    || cache.get(DistantHeights.key(DistantHeights.CAPACITY - 1, 3, 0))[0] != 43)
                throw new AssertionError("Lost protected or off-screen SGVK caster");
            tiles.begin(new Object());
            SgHeightTiles.models(renderer, new Object());
            SgHeightTiles.visible(renderer, runs, 1, ghost);
            if (cache.get(first) != null || cache.get(last) != null)
                throw new AssertionError("Restored SGVK page from a previous world");
        }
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
