package dev.voxlumen;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.Arrays;
import java.util.BitSet;

import static org.lwjgl.vulkan.VK12.*;

/** Resident opaque tops, including terrain outside the current camera. Render thread only. */
final class DistantHeights implements AutoCloseable {
    // 16 MiB of columns, 1 MiB of 4x4 maxima and 1 MiB of sea-surface coverage.
    static final int CAPACITY = 8192, MASK = CAPACITY * 2 - 1;
    static final int MAX_LEVEL = 25; // 32 << level still fits a positive signed block width
    private static final int SIZE = 32 * 32, GROUPS = 8 * 8, SEA = 32 * 2, BYTES = (SIZE + GROUPS + SEA) * Short.BYTES;
    private static final short[] DRY = new short[SEA];
    private static final int INDEX = (MASK + 1) * 16;
    private static final int SIDE = 256, DESCRIPTOR = 16, WINDOW = DESCRIPTOR + SIDE * SIDE * Long.BYTES;
    private final Long2IntLinkedOpenHashMap slots = new Long2IntLinkedOpenHashMap();
    private final BitSet used = new BitSet(), dirty = new BitSet();
    private short[][] pages, water;
    private int[] index;
    private short[] tops, maxima;
    private byte[] finest;
    private int levels, highest;
    private boolean changed;
    private Residency residency;
    private Gpu device;
    private Gpu.Buffer mirror;

    DistantHeights() { slots.defaultReturnValue(-1); }

    static long key(int x, int z, int level) {
        return ((long) level << 58) | ((x & 0x1fffffffL) << 29) | (z & 0x1fffffffL);
    }

    short[] get(long key) {
        int slot = slots.get(key);
        return slot < 0 ? null : pages[slot];
    }

    // Most pages fit in a byte per column. Zero represents a missing top.
    // Preserve the full signed heights for cliffs exceeding the local range.
    private static final class Saved {
        final short low;
        final byte[] delta;
        final short[] full;
        short[] sea;

        Saved(short[] page, short[] sea) {
            this.sea = sea;
            short min = Short.MAX_VALUE, max = Short.MIN_VALUE;
            for (short y : page) {
                if (y != Short.MIN_VALUE && y < min) min = y;
                if (y > max) max = y;
            }
            low = min;
            if (max - min > 254) {
                full = page.clone();
                delta = null;
            } else {
                full = null;
                delta = new byte[SIZE];
                for (int i = 0; i < SIZE; i++)
                    if (page[i] != Short.MIN_VALUE) delta[i] = (byte) (page[i] - min + 1);
            }
        }

        int bytes() { return (full == null ? SIZE : 2 * SIZE) + 2 * SEA; }

        void restore(short[] page) {
            if (full != null) System.arraycopy(full, 0, page, 0, SIZE);
            else for (int i = 0; i < SIZE; i++)
                page[i] = delta[i] == 0 ? Short.MIN_VALUE : (short) (low + (delta[i] & 255) - 1);
        }
    }

    // SGVK can reuse a previously uploaded mesh without another upload callback.
    // Keep its displaced pages on the CPU, separate from the GPU working set.
    final class Residency {
        private static final int LIMIT = 32 << 20, RESTORE_BATCH = 64;
        private final Long2ObjectLinkedOpenHashMap<Saved> saved = new Long2ObjectLinkedOpenHashMap<>();
        private final LongOpenHashSet visible = new LongOpenHashSet();
        private final LongArrayList missing = new LongArrayList();
        private Long2ByteOpenHashMap coverage = new Long2ByteOpenHashMap(), incoming = new Long2ByteOpenHashMap();
        private boolean coverageChanged;
        private int bytes, next;
        private final LongArrayList[] layers = new LongArrayList[MAX_LEVEL + 1];
        private long[] window, scratch, background;

        void beginList() {
            visible.clear();
            missing.clear();
            incoming.clear();
            next = 0;
        }

        void show(long key, int mask) {
            // Record even a page with no cached tops. A visible hole must not
            // cast the shadow of an unrelated, still-resident level.
            byte value = (byte) (mask + 1);
            incoming.put(key, value);
            if (!coverageChanged && coverage.get(key) != value) coverageChanged = true;
            // Reserve space for hidden casters and incoming uploads even if
            // the provider's draw list exceeds the entire GPU cache.
            if (mask == 15 || visible.size() >= CAPACITY * 3 / 4 || !visible.add(key)) return;
            if (slots.getAndMoveToLast(key) < 0 && saved.getAndMoveToLast(key) != null) missing.add(key);
        }

        void endList() {
            if (coverage.size() != incoming.size()) coverageChanged = true;
            var old = coverage;
            coverage = incoming;
            incoming = old;
        }

        private Saved forget(long key) {
            var page = saved.remove(key);
            if (page != null) bytes -= page.bytes();
            return page;
        }

        private int displace() {
            while (visible.contains(slots.firstLongKey())) slots.getAndMoveToLast(slots.firstLongKey());
            long key = slots.firstLongKey();
            int slot = slots.removeFirstInt();
            var page = new Saved(pages[slot], water[slot]);
            water[slot] = null;
            saved.put(key, page);
            bytes += page.bytes();
            while (bytes > LIMIT) bytes -= saved.removeFirst().bytes();
            return slot;
        }

        void restore() {
            int end = Math.min(next + RESTORE_BATCH, missing.size());
            while (next < end) {
                long key = missing.getLong(next++);
                var page = forget(key);
                if (page == null) continue; // unloaded or superseded by a fresh upload
                short[] target = edit(key);
                page.restore(target);
                water[slots.get(key)] = page.sea;
            }
        }

        // ivec4 origin/side/reserved follows the hash, then a row-major
        // uvec2 per 32-block tile. Rasterize rectangles instead of probing
        // every available LOD for each of the 65,536 cells.
        long[] updateWindow(int blockX, int blockZ, boolean reindexed) {
            int x = (blockX >> 5) - SIDE / 2, z = (blockZ >> 5) - SIDE / 2;
            long origin = Integer.toUnsignedLong(x) | (long) z << 32;
            if (window == null) {
                window = new long[WINDOW / Long.BYTES];
                scratch = new long[window.length];
                background = new long[SIDE * SIDE];
                reindexed = true;
            } else if (!reindexed && !coverageChanged && window[0] == origin) return null;
            coverageChanged = false;
            scratch[0] = origin;
            scratch[1] = SIDE;
            // A turn changes the selected layers, not the off-screen casters.
            if (reindexed || window[0] != origin) {
                Arrays.fill(scratch, 2, scratch.length, 0);
                paint(slots.keySet(), x, z, false);
                System.arraycopy(scratch, 2, background, 0, background.length);
            } else System.arraycopy(background, 0, scratch, 2, background.length);
            // The selected surface wins even over a finer, hidden resident.
            paint(coverage.keySet(), x, z, true);
            coalesce(x, z);
            if (Arrays.equals(window, scratch)) return null;
            long[] old = window;
            window = scratch;
            scratch = old;
            return window;
        }

        // A DDA step may span multiple cells only if all four aligned
        // quadrants point to the same page. Preserve coarse skips at long
        // distances without crossing a finer child or an unloaded quadrant.
        private void coalesce(int x, int z) {
            boolean deferred = false;
            for (int span = 2, level = 1; span <= SIDE; span *= 2, level++) {
                int half = span / 2, down = half * SIDE;
                for (int v = -z & (span - 1); v <= SIDE - span; v += span) {
                    for (int u = -x & (span - 1); u <= SIDE - span; u += span) {
                        int at = 2 + v * SIDE + u;
                        long p = scratch[at];
                        if (((p >>> 8) & 255) != level - 1 || scratch[at + half] != p
                                || scratch[at + down] != p || scratch[at + down + half] != p) continue;
                        // Larger parents only inspect child origins. Finish 2x2 cells here
                        // so isolated merges need no additional traversal.
                        scratch[at] = p + 256;
                        if (span == 2) scratch[at + 1] = scratch[at + SIDE] = scratch[at + SIDE + 1] = p + 256;
                        else deferred = true;
                    }
                }
            }
            if (!deferred) return;
            // Expand each maximal square once, in row order. Its covered
            // children inherit the larger span and skip the remaining rows.
            for (int v = -z & 3; v <= SIDE - 4; v += 4) {
                for (int u = -x & 3; u <= SIDE - 4;) {
                    int at = 2 + v * SIDE + u;
                    long p = scratch[at];
                    int span = 1 << ((int) (p >>> 8) & 255);
                    if (span >= 4 && ((v + z) & (span - 1)) == 0)
                        for (int row = 0; row < span; row++, at += SIDE)
                            Arrays.fill(scratch, at, at + span, p);
                    u += Math.max(4, span);
                }
            }
        }

        private void paint(LongSet keys, int x, int z, boolean drawn) {
            var it = keys.iterator();
            while (it.hasNext()) {
                long key = it.nextLong();
                int level = (int) (key >>> 58);
                if (layers[level] == null) layers[level] = new LongArrayList();
                layers[level].add(key);
            }
            for (int level = layers.length - 1; level >= 0; level--) {
                var layer = layers[level];
                if (layer == null) continue;
                int size = 1 << level;
                for (int i = 0; i < layer.size(); i++) {
                    long key = layer.getLong(i);
                    long u = ((key << 6 >> 35) << level) - x;
                    long v = ((key << 35 >> 35) << level) - z;
                    if (u >= SIDE || v >= SIDE || u + size <= 0 || v + size <= 0) continue;
                    int mask = drawn ? coverage.get(key) - 1 : 0;
                    // Recompute safe skips from the final raster coverage.
                    long page = page(slots.get(key), level) & ~0xff00L;
                    if (mask == 0) fill(u, v, size, page, -1);
                    else if (level == 0) fill(u, v, size, 0, -1);
                    else for (int q = 0; q < 4; q++) {
                        int half = size / 2;
                        fill(u + (q & 1) * half, v + (q >> 1) * half, half, page,
                                (mask & 1 << q) != 0 ? level : -1);
                    }
                }
                layer.clear();
            }
        }

        private void fill(long x, long z, int span, long page, int hiddenLevel) {
            if (span == 1 && hiddenLevel < 0) {
                if (x >= 0 && z >= 0 && x < SIDE && z < SIDE) scratch[2 + (int) z * SIDE + (int) x] = page;
                return;
            }
            int left = Math.clamp(x, 0, SIDE), right = Math.clamp(x + span, 0, SIDE);
            if (right <= left) return;
            int top = Math.clamp(z, 0, SIDE), bottom = Math.clamp(z + span, 0, SIDE);
            for (int row = top; row < bottom; row++) {
                int base = 2 + row * SIDE;
                if (hiddenLevel < 0) Arrays.fill(scratch, base + left, base + right, page);
                // A clipped parent cannot stand in for an absent child.
                // An overlapping ancestor may already have overwritten this cell.
                else for (int i = base + left; i < base + right; i++) {
                    long finer = background[i - 2];
                    scratch[i] = (finer & 255) < hiddenLevel ? finer : 0;
                }
            }
        }
    }

    Residency retainVisible() {
        if (residency == null) {
            residency = new Residency();
            // Enabling the window changes the base address of every page.
            if (mirror != null) {
                device.later(mirror::close);
                mirror = null;
            }
            dirty.or(used);
            changed = true;
        }
        return residency;
    }

    short[] edit(long key) {
        int slot = slots.getAndMoveToLast(key);
        if (slot < 0) {
            if (pages == null) {
                pages = new short[CAPACITY][];
                water = new short[CAPACITY][];
            }
            if (residency != null) residency.forget(key);
            if (slots.size() < CAPACITY) slot = used.nextClearBit(0);
            else slot = residency == null ? slots.removeFirstInt() : residency.displace();
            slots.put(key, slot);
            used.set(slot);
            changed = true;
            if (pages[slot] == null) pages[slot] = new short[SIZE];
        }
        dirty.set(slot);
        Arrays.fill(pages[slot], Short.MIN_VALUE);
        if (water[slot] != null) Arrays.fill(water[slot], (short) 0);
        return pages[slot];
    }

    // Each pair of shorts holds the 32 X bits of one Z row, following the maxima.
    short[] seaMask(long key) {
        int slot = slots.get(key);
        if (water[slot] == null) water[slot] = new short[SEA];
        return water[slot];
    }

    void clearSea() {
        if (residency != null) for (Saved page : residency.saved.values()) page.sea = null;
        for (int i = used.nextSetBit(0); i >= 0; i = used.nextSetBit(i + 1)) {
            if (water[i] == null) continue;
            water[i] = null;
            dirty.set(i);
        }
    }

    void remove(long key) {
        if (residency != null) residency.forget(key);
        int slot = slots.remove(key);
        if (slot < 0) return;
        used.clear(slot);
        dirty.clear(slot);
        changed = true;
    }

    void clear() {
        if (residency != null) {
            residency.beginList();
            residency.endList();
            residency.saved.clear();
            residency.bytes = 0;
        }
        slots.clear();
        dirty.clear();
        used.clear();
        changed = true;
    }

    // A coarse tile can remain resident underneath a partial finer level.
    // Only skip a whole tile if the ray cannot cross into one of its children.
    // Recompute on membership changes, never per ray or per camera movement.
    private void hierarchy() {
        if (finest == null) finest = new byte[CAPACITY];
        levels = 0;
        var entries = slots.long2IntEntrySet().fastIterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            int level = (int) (entry.getLongKey() >>> 58);
            finest[entry.getIntValue()] = (byte) level;
            levels |= 1 << level;
        }
        if (Integer.bitCount(levels) == 1) return;
        var keys = slots.keySet().iterator();
        while (keys.hasNext()) {
            long k = keys.nextLong();
            int x = (int) (k << 6 >> 35), z = (int) (k << 35 >> 35), level = (int) (k >>> 58);
            for (int mask = levels & (-2 << level); mask != 0; mask &= mask - 1) {
                int parent = Integer.numberOfTrailingZeros(mask);
                int slot = slots.get(key(x >> (parent - level), z >> (parent - level), parent));
                if (slot < 0) continue;
                if (finest[slot] <= level) break; // This path was already propagated.
                finest[slot] = (byte) level;
            }
        }
    }

    // Only height maxima and page membership affect the lookup tables. A
    // changed sea mask or a lower column needs just the page upload.
    boolean rebuild() {
        if (index == null) {
            index = new int[INDEX / 4];
            tops = new short[CAPACITY];
            maxima = new short[CAPACITY * GROUPS];
        }
        boolean refresh = changed;
        for (int slot = dirty.nextSetBit(0); slot >= 0; slot = dirty.nextSetBit(slot + 1)) {
            int start = slot * GROUPS;
            Arrays.fill(maxima, start, start + GROUPS, Short.MIN_VALUE);
            short top = Short.MIN_VALUE;
            short[] page = pages[slot];
            for (int pos = 0; pos < SIZE; pos++) {
                short y = page[pos];
                int group = start + (pos >> 7) * 8 + ((pos >> 2) & 7);
                if (y > maxima[group]) maxima[group] = y;
                if (y > top) top = y;
            }
            refresh |= tops[slot] != top;
            tops[slot] = top;
        }
        if (!refresh) return false;
        Arrays.fill(index, 0);
        highest = Short.MIN_VALUE;
        if (changed) hierarchy();
        var it = slots.long2IntEntrySet().fastIterator();
        while (it.hasNext()) {
            var entry = it.next();
            long key = entry.getLongKey();
            int x = (int) (key << 6 >> 35), z = (int) (key << 35 >> 35), level = (int) (key >>> 58);
            int h = x * 73856093 ^ z * 19349663 ^ level * 83492791;
            int i = ((h ^ (h >>> 16)) & MASK) * 4;
            while (index[i + 3] != 0) i = (i + 4) & (index.length - 1);
            index[i] = x;
            index[i + 1] = z;
            int slot = entry.getIntValue();
            highest = Math.max(highest, tops[slot]);
            long page = page(slot, level);
            index[i + 2] = (int) page;
            index[i + 3] = (int) (page >>> 32);
        }
        return true;
    }

    private int dataStart() { return INDEX + (residency == null ? DESCRIPTOR : WINDOW); }

    // Same z,w words for a hashed terrainPage and a directly indexed cell.
    private long page(int slot, int level) {
        if (slot < 0) return 0;
        int z = level | finest[slot] << 8 | tops[slot] << 16;
        return Integer.toUnsignedLong(z) | (long) ((dataStart() + slot * BYTES) / 4) << 32;
    }

    void write(Frame frame, VkCommandBuffer cmd) {
        if (slots.isEmpty()) return;
        var header = frame.sceneUpload.mapped;
        int base = dataStart();
        if (mirror == null) {
            device = frame.gpu;
            mirror = device.buffer(base + CAPACITY * BYTES, Gpu.COPY | Gpu.STORAGE);
            Config.LOG.info("VoxLumen | LOD terrain shadows | first {} height tiles", slots.size());
        }
        boolean reindexed = (changed || !dirty.isEmpty()) && rebuild();
        long[] window = residency == null ? null : residency.updateWindow(header.getInt(Frame.WEATHER_OFFSET + 16),
                header.getInt(Frame.WEATHER_OFFSET + 20), reindexed);
        if (reindexed || window != null || !dirty.isEmpty()) {
            int prefix = reindexed ? INDEX : 0;
            if (window != null) prefix += WINDOW;
            else if (residency == null && reindexed) prefix += DESCRIPTOR;
            var upload = frame.heightStaging(prefix + dirty.cardinality() * BYTES);
            Gpu.barrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
            if (reindexed) {
                upload.mapped.asIntBuffer().put(index);
                if (residency == null) upload.mapped.putLong(INDEX, 0).putLong(INDEX + 8, 0);
            }
            if (window != null) upload.mapped.asLongBuffer().position(reindexed ? INDEX / 8 : 0).put(window);
            // Scattered replacements are common during flight. Pack the changed
            // pages tightly and submit their disjoint ranges together.
            try (var stack = MemoryStack.stackPush()) {
                var copies = VkBufferCopy.malloc(64, stack);
                int count = 0, offset = prefix;
                if (prefix > 0) copies.get(count++).srcOffset(0).dstOffset(reindexed ? 0 : INDEX).size(prefix);
                var data = upload.mapped.asShortBuffer();
                for (int start = dirty.nextSetBit(0); start >= 0;) {
                    if (count == copies.capacity()) {
                        vkCmdCopyBuffer(cmd, upload.handle, mirror.handle, copies);
                        count = 0;
                    }
                    int end = dirty.nextClearBit(start);
                    data.position(offset / Short.BYTES);
                    for (int i = start; i < end; i++)
                        data.put(pages[i]).put(maxima, i * GROUPS, GROUPS).put(water[i] == null ? DRY : water[i]);
                    int bytes = (end - start) * BYTES;
                    copies.get(count++).srcOffset(offset).dstOffset(base + start * BYTES).size(bytes);
                    offset += bytes;
                    start = dirty.nextSetBit(end);
                }
                vkCmdCopyBuffer(cmd, upload.handle, mirror.handle, copies.limit(count));
            }
            Accel.uploadsReady(cmd);
            changed = false;
            dirty.clear();
        }
        header.putLong(Frame.HEIGHTS, mirror.address).putInt(Frame.HEIGHTS + 8, MASK | highest << 16)
                .putInt(Frame.HEIGHTS + 12, levels);
    }

    @Override public void close() {
        clear();
        if (mirror != null) device.later(mirror::close);
        mirror = null;
        pages = water = null;
        index = null;
        tops = maxima = null;
        finest = null;
        if (residency != null) residency.window = residency.scratch = residency.background = null;
    }
}
