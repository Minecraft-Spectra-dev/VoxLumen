package dev.voxlumen;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.Comparator;

/**
 * Full-resolution solid faces for secondary rays. The projected mesh alone
 * misses narrow ledges. Keep the original block planes for resolved terrain,
 * including their parts outside the image. All calls run on the render thread.
 */
final class DistantFaces {
    private static final int MAX_TILES = 64;
    static final int MAX_FACES = 49152;
    // Matches the open-addressed table in lod_mesh.comp. Each bucket points
    // to one tile's column offsets, followed by the face spans in each column.
    static final int BUCKETS = 128, HEADER = BUCKETS * 4, MAX_WORDS = (2 << 20) / Integer.BYTES;
    static final int MAX_LEVEL = 5;
    private final Long2ObjectLinkedOpenHashMap<Entry> tiles = new Long2ObjectLinkedOpenHashMap<>();
    private final ObjectArrayList<Entry> visible = new ObjectArrayList<>();
    // Upload churn and camera reuse have different lifetimes. Keep recently
    // traced tiles until other *traced* geometry replaces them. Walking the
    // whole LOD draw list must not evict the wall we just looked at.
    private final Long2ObjectLinkedOpenHashMap<Entry> traced = new Long2ObjectLinkedOpenHashMap<>();
    private final Scratch scratch = new Scratch();
    private final int capacity;
    private int bytes, tracedBytes;
    private long list;

    DistantFaces() { this(48 << 20); }
    DistantFaces(int capacity) { this.capacity = capacity; }

    // Keep a dense draw list. At world-border distances the resident cache
    // can contain thousands of entries outside the current view.
    void beginList() {
        visible.clear();
        list++;
    }

    void show(long key, int mask) {
        Entry entry = tiles.get(key);
        if (entry != null) include(entry, mask);
    }

    private void include(Entry entry, int mask) {
        if (entry.list != list) {
            entry.list = list;
            entry.index = visible.size();
            visible.add(entry);
        }
        entry.mask = mask;
    }

    private void discard(Entry old) {
        bytes -= old.bytes();
        if (traced.remove(old.key()) != null) tracedBytes -= old.bytes();
        if (old.list != list) return;
        var last = visible.pop();
        if (last != old) {
            last.index = old.index;
            visible.set(last.index, last);
        }
    }

    void remove(long key) {
        var old = tiles.remove(key);
        if (old != null) discard(old);
    }

    void clear() {
        tiles.clear();
        traced.clear();
        visible.clear();
        list = 0;
        bytes = tracedBytes = 0;
    }

    void put(int x, int z, int level, int[] records) {
        long key = DistantHeights.key(x, z, level);
        if (records.length == 0 || records.length / 3 > MAX_FACES) {
            remove(key);
            return;
        }
        var entry = new Entry(x, z, level, records);
        var old = tiles.put(key, entry);
        if (old != null) discard(old);
        // Without an explicit list all resident terrain is eligible.
        if (list == 0 || old != null && old.list == list) include(entry, old == null ? 0 : old.mask);
        bytes += entry.bytes();
        trim();
    }

    private void keep(Entry entry) {
        if (traced.getAndMoveToLast(entry.key()) == null) {
            traced.put(entry.key(), entry);
            tracedBytes += entry.bytes();
        }
    }

    private void trim() {
        // Return older selections to compact storage. Limit protection to
        // one third of the same budget so new terrain can always enter.
        while (tracedBytes > capacity / 3) {
            Entry entry = traced.removeFirst();
            tracedBytes -= entry.bytes();
            bytes -= entry.mesh.words() * Integer.BYTES;
            entry.mesh = null;
            tiles.getAndMoveToLast(entry.key());
        }
        while (bytes > capacity) {
            long key = tiles.firstLongKey();
            if (traced.containsKey(key)) tiles.getAndMoveToLast(key);
            else discard(tiles.removeFirst());
        }
    }

    // Retain compact records for resident terrain. Expand the lookup table
    // only when the view resolves a tile, and reuse it across frame slots.
    private static final class Entry {
        final int x, z, level, low, high;
        final int[] records;
        Tile mesh;
        long list = -1;
        int index, mask;
        double score;

        Entry(int x, int z, int level, int[] records) {
            this.x = x;
            this.z = z;
            this.level = level;
            this.records = records;
            int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
            for (int i = 0; i < records.length; i += 3) {
                int p = records[i], y = ((p >>> 10) & 16383) - 4096;
                min = Math.min(min, y);
                max = Math.max(max, y + (p >>> 24 < 2 ? 0 : 1 + (records[i + 2] >>> 5)));
            }
            low = min;
            high = max;
        }

        long key() { return DistantHeights.key(x, z, level); }
        int bytes() { return 4 * (records.length + (mesh == null ? 0 : mesh.words())); }
    }

    // The render thread finishes both passes before constructing the next
    // tile. Only the final faces and column offsets escape into the cache.
    static final class Scratch {
        final IntArrayList clipped = new IntArrayList();
        final int[] sizes = new int[1024];
    }

    // An SGVK parent may be drawn in just one or two quadrants. Split merged
    // rectangles at child edges, preserving vertical wall heights in blocks.
    static void clip(int[] records, int mask, IntArrayList result) {
        result.clear();
        result.ensureCapacity(records.length);
        for (int i = 0; i < records.length; i += 3) {
            int p = records[i], span = records[i + 2], face = p >>> 24;
            int x = p & 31, z = p >>> 5 & 31;
            int x1 = x + (face < 4 ? (span & 31) + 1 : 1);
            int z1 = z + (face < 2 ? (span >>> 5) + 1 : face < 4 ? 1 : (span & 31) + 1);
            for (int v = z; v < z1; v = (v | 15) + 1) {
                for (int u = x; u < x1; u = (u | 15) + 1) {
                    int quarter = (u >> 4) | (v >> 4) << 1;
                    if ((mask & (1 << quarter)) != 0) continue;
                    int w = Math.min(x1 - 1, u | 15) - u, h = Math.min(z1 - 1, v | 15) - v;
                    result.add((p & ~1023) | v << 5 | u);
                    result.add(records[i + 1]);
                    result.add(face < 2 ? w | h << 5 : (face < 4 ? w : h) | (span & ~31));
                }
            }
        }
    }

    static final class Tile {
        final int x, z, level, mask;
        final int[] faces, columns;

        Tile(int x, int z, int level, int mask, int[] records, Scratch scratch) {
            this.x = x;
            this.z = z;
            this.level = level;
            this.mask = mask;
            int length = records.length;
            if (mask != 0) {
                clip(records, mask, scratch.clipped);
                length = scratch.clipped.size();
                records = scratch.clipped.elements();
            }
            int[] sizes = scratch.sizes;
            Arrays.fill(sizes, 0);
            faces = new int[length / 3 * 4];
            for (int i = 0, j = 0; i < length; i += 3, j += 4) {
                int p = records[i], span = records[i + 2], face = p >>> 24;
                faces[j] = ((x << 5) + (p & 31)) << level;
                faces[j + 1] = ((z << 5) + (p >>> 5 & 31)) << level;
                faces[j + 2] = (p & ~1023) | span | level << 27;
                faces[j + 3] = records[i + 1];
                int w = face < 4 ? (span & 31) + 1 : 1;
                int h = face < 2 ? (span >>> 5) + 1 : face < 4 ? 1 : (span & 31) + 1;
                for (int v = 0, start = p & 1023; v < h; v++, start += 32)
                    for (int u = 0; u < w; u++) sizes[start + u]++;
            }
            int total = 1025;
            for (int i = 0; i < sizes.length; i++) {
                int n = sizes[i];
                sizes[i] = total;
                total += n;
            }
            columns = Arrays.copyOf(sizes, total);
            columns[1024] = total;
            for (int i = 0; i < length; i += 3) {
                int p = records[i], span = records[i + 2], face = p >>> 24;
                int w = face < 4 ? (span & 31) + 1 : 1;
                int h = face < 2 ? (span >>> 5) + 1 : face < 4 ? 1 : (span & 31) + 1;
                int entry = (p & ~1023) | (face < 2 ? 0 : span >>> 5);
                for (int v = 0, start = p & 1023; v < h; v++, start += 32)
                    for (int u = 0; u < w; u++) columns[sizes[start + u]++] = entry;
            }
        }

        int words() { return faces.length + columns.length; }
    }

    /** One selection per in-flight frame, so an unchanged view needs no copy. */
    static final class Selection {
        private static final Comparator<Entry> NEAREST = Comparator.comparingDouble((Entry t) -> t.score)
                .thenComparingLong(Entry::key);
        private static final Comparator<Tile> BY_KEY = Comparator.comparingLong(t -> DistantHeights.key(t.x, t.z, t.level));
        private final Tile[] chosen = new Tile[MAX_TILES], uploaded = new Tile[MAX_TILES];
        private Entry[] candidates = new Entry[128];
        private final int[] header = new int[HEADER];
        private int count, written, quads, words, levels;

        // Read the mapped frame constants once, outside the tile loop.
        private record Axis(double x, double y, double z) {
            Axis(ByteBuffer scene, int offset) {
                this(scene.getFloat(offset), scene.getFloat(offset + 4), scene.getFloat(offset + 8));
            }

            double dot(double dx, double dy, double dz) { return x*dx + y*dy + z*dz; }

            double extent(double half, double vertical) {
                return half * (Math.abs(x) + Math.abs(z)) + vertical * Math.abs(y);
            }
        }

        int plan(DistantFaces source, ByteBuffer scene, int rows) {
            Arrays.fill(chosen, 0, count, null);
            count = quads = levels = 0;
            words = HEADER;
            float tanX = scene.getFloat(12), tanY = scene.getFloat(28), near = scene.getFloat(44);
            // A shadow can occupy multiple display pixels even if its caster
            // fits between rows of the projection grid. Use the output footprint
            // and the provider's actual horizontal cell size at each level.
            if (source == null || source.visible.isEmpty() || tanY <= 0) return 0;
            double range = Math.max(rows, scene.getInt(Frame.DIMENSIONS + 12)) / (2.0 * tanY);
            double eyeX = (double) scene.getInt(Frame.WEATHER_OFFSET + 16) + scene.getFloat(Frame.WEATHER_OFFSET + 24);
            double eyeZ = (double) scene.getInt(Frame.WEATHER_OFFSET + 20) + scene.getFloat(Frame.WEATHER_OFFSET + 28);
            double eyeY = scene.getFloat(Frame.VIEW_BYTES - 56);
            double radius = scene.getFloat(Frame.CURVE);
            double edge = scene.getFloat(Frame.CURVE + 4);
            double shiftX = scene.getFloat(Frame.CURVE + 8), shiftZ = scene.getFloat(Frame.CURVE + 12);
            Axis right = new Axis(scene, 0), up = new Axis(scene, 16), forward = new Axis(scene, 32);
            int n = 0;
            for (int i = 0; i < source.visible.size(); i++) {
                Entry tile = source.visible.get(i);
                if (tile.mask == 15) continue;
                double half = 16 << tile.level;
                double x = tile.x * (2 * half) + half - eyeX, z = tile.z * (2 * half) + half - eyeZ;
                double y = .5 * (tile.low + tile.high) - eyeY;
                double vertical = .5 * (tile.high - tile.low);
                if (radius != 0) {
                    double u = Math.max(0, Math.abs(x + shiftX) - edge);
                    double v = Math.max(0, Math.abs(z + shiftZ) - edge);
                    if ((u+half)*(u+half) + (v+half)*(v+half) > .01 * radius*radius) continue;
                    y -= (u*u + v*v) / (2 * radius);
                    vertical += half * (u + v + half) / Math.abs(radius);
                }
                double depth = forward.dot(x, y, z);
                double padding = forward.extent(half, vertical) + 2;
                if (depth - padding <= near || depth - padding > range * (1 << tile.level)) continue;
                double dx = Math.max(0, Math.abs(right.dot(x, y, z)) - right.extent(half, vertical));
                double dy = Math.max(0, Math.abs(up.dot(x, y, z)) - up.extent(half, vertical));
                if (dx > (depth + padding)*tanX + 8 || dy > (depth + padding)*tanY + 8) continue;
                tile.score = depth + 4*(dx + dy);
                if (n == candidates.length) candidates = Arrays.copyOf(candidates, n*2);
                candidates[n++] = tile;
            }
            Arrays.sort(candidates, 0, n, NEAREST);
            for (int i = 0; i < n && count < MAX_TILES; i++) {
                var entry = candidates[i];
                int mask = entry.mask;
                if (mask == 0 && quads + entry.records.length / 3 > MAX_FACES) continue;
                if (entry.mesh == null || entry.mesh.mask != mask) {
                    if (source.traced.remove(entry.key()) != null) source.tracedBytes -= entry.bytes();
                    source.bytes -= entry.bytes();
                    entry.mesh = new Tile(entry.x, entry.z, entry.level, mask, entry.records, source.scratch);
                    source.bytes += entry.bytes();
                }
                Tile tile = entry.mesh;
                int size = tile.faces.length / 4;
                if (size == 0 || quads + size > MAX_FACES || words + tile.words() > MAX_WORDS) continue;
                source.keep(entry);
                chosen[count++] = tile;
                levels |= 1 << tile.level;
                quads += size;
                words += tile.words();
            }
            source.trim();
            Arrays.fill(candidates, 0, n, null);
            Arrays.sort(chosen, 0, count, BY_KEY);
            return quads;
        }

        void clear() {
            reset();
            Arrays.fill(chosen, 0, count, null);
            count = quads = levels = 0;
        }

        int levels() { return levels; }
        int bytes() { return words * Integer.BYTES; }

        boolean upload(IntBuffer data) {
            if (count == written && Arrays.equals(chosen, 0, count, uploaded, 0, written)) return false;
            // Resolve collisions on the CPU. Reading a write-combined Vulkan
            // upload allocation to probe each slot can stall the render thread.
            Arrays.fill(header, 0);
            int base = HEADER + 4 * quads;
            for (int i = 0; i < count; i++) {
                Tile tile = chosen[i];
                int slot = (tile.x * 73856093 ^ tile.z * 19349663 ^ tile.level * 83492791) & (BUCKETS - 1);
                while (header[slot * 4 + 2] != 0) slot = (slot + 1) & (BUCKETS - 1);
                int h = slot * 4;
                header[h] = tile.x;
                header[h + 1] = tile.z;
                header[h + 2] = base;
                header[h + 3] = tile.level;
                base += tile.columns.length;
            }
            data.clear().put(header);
            for (int i = 0; i < count; i++) data.put(chosen[i].faces);
            for (int i = 0; i < count; i++) data.put(chosen[i].columns);
            reset();
            System.arraycopy(chosen, 0, uploaded, 0, count);
            written = count;
            return true;
        }

        void reset() {
            Arrays.fill(uploaded, 0, written, null);
            written = 0;
        }
    }
}
