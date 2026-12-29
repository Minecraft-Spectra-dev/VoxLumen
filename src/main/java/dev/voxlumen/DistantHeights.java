package dev.voxlumen;

import it.unimi.dsi.fastutil.longs.Long2IntLinkedOpenHashMap;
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
    private static final int SIZE = 32 * 32, GROUPS = 8 * 8, SEA = 32 * 2, BYTES = (SIZE + GROUPS + SEA) * Short.BYTES;
    private static final short[] DRY = new short[SEA];
    private static final int INDEX = (MASK + 1) * 16;
    private final Long2IntLinkedOpenHashMap slots = new Long2IntLinkedOpenHashMap();
    private final BitSet used = new BitSet(), dirty = new BitSet();
    private short[][] pages, water;
    private int[] index;
    private short[] tops, maxima;
    private byte[] finest;
    private int levels, highest;
    private boolean changed;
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

    short[] edit(long key) {
        int slot = slots.getAndMoveToLast(key);
        if (slot < 0) {
            if (pages == null) {
                pages = new short[CAPACITY][];
                water = new short[CAPACITY][];
            }
            slot = slots.size() == CAPACITY ? slots.removeFirstInt() : used.nextClearBit(0);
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
        for (int i = used.nextSetBit(0); i >= 0; i = used.nextSetBit(i + 1)) {
            if (water[i] == null) continue;
            water[i] = null;
            dirty.set(i);
        }
    }

    void remove(long key) {
        int slot = slots.remove(key);
        if (slot < 0) return;
        used.clear(slot);
        dirty.clear(slot);
        changed = true;
    }

    void clear() {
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

    // Match terrainPage in shadow.glsl. A zero word offset denotes an empty bucket.
    private void rebuild() {
        if (index == null) {
            index = new int[INDEX / 4];
            tops = new short[CAPACITY];
            maxima = new short[CAPACITY * GROUPS];
        } else Arrays.fill(index, 0);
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
            if (dirty.get(slot)) {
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
                tops[slot] = top;
            }
            highest = Math.max(highest, tops[slot]);
            index[i + 2] = level | finest[slot] << 8 | tops[slot] << 16;
            index[i + 3] = (INDEX + slot * BYTES) / 4;
        }
    }

    void write(Frame frame, VkCommandBuffer cmd) {
        if (slots.isEmpty()) return;
        if (mirror == null) {
            device = frame.gpu;
            mirror = device.buffer(INDEX + CAPACITY * BYTES, Gpu.COPY | Gpu.STORAGE);
            Config.LOG.info("VoxLumen | LOD terrain shadows | first {} height tiles", slots.size());
        }
        if (changed || !dirty.isEmpty()) {
            var upload = frame.heightStaging(INDEX + dirty.cardinality() * BYTES);
            Gpu.barrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
            rebuild();
            upload.mapped.asIntBuffer().put(index);
            // Scattered replacements are common during flight. Pack the changed
            // pages tightly and submit their disjoint ranges together.
            try (var stack = MemoryStack.stackPush()) {
                var copies = VkBufferCopy.malloc(64, stack);
                copies.get(0).srcOffset(0).dstOffset(0).size(INDEX);
                int count = 1, offset = INDEX;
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
                    copies.get(count++).srcOffset(offset).dstOffset(INDEX + start * BYTES).size(bytes);
                    offset += bytes;
                    start = dirty.nextSetBit(end);
                }
                vkCmdCopyBuffer(cmd, upload.handle, mirror.handle, copies.limit(count));
            }
            Accel.uploadsReady(cmd);
            changed = false;
            dirty.clear();
        }
        var header = frame.sceneUpload.mapped;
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
    }
}
