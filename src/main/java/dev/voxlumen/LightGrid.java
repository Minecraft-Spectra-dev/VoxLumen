package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.BitSet;

/** Extra emitters for crowded scenes. Each receiving section only visits lights whose
 * 15-block sphere can reach it. Wrapped cells still get an exact distance test in GLSL. */
final class LightGrid {
    static final int LIMIT = 32768;
    private static final int CELLS = 64 * 32 * 64, PER_CELL = 128;
    private static final int MIN_RELABEL_SOURCES = 1024, MAX_CHANGED_CELLS = 1024;
    private static final int[][] OFFSETS = neighborOffsets();
    static final int MAX_BYTES = 16 + CELLS * 4 + LIMIT * (32 + 27 * 2);
    // Four ID bit planes, then three 128-bit masks per 4x4x4 block cell.
    static final int SCATTER_SIDE = 6;
    static final int SCATTER_BYTES = SCATTER_SIDE*SCATTER_SIDE*SCATTER_SIDE*(4+3*64)*16;

    private final int[] sources = new int[LIMIT * 8];
    private final int[] ranges = new int[CELLS];
    private final short[] ids = new short[LIMIT * 27];
    // Old source indices are linked by home section, then translated to new IDs.
    private final int[] previousHome = new int[LIMIT], previousBits = new int[LIMIT];
    private final int[] links = new int[LIMIT], heads = new int[CELLS];
    private final BitSet changed = new BitSet(CELLS);
    private short[] saved = new short[0];
    private final int[] home = new int[LIMIT], neighbors = new int[LIMIT];
    private final float[] classified = new float[LIMIT * 4];
    // No source can reach a cell twice, even across a wrapped edge.
    private final char[] counts = new char[CELLS];
    private final BitSet occupied = new BitSet(CELLS);
    private int count, indexedCount, total, held, previousHeld, largest;
    private boolean dirty;
    private int cachedSignature;
    private float ox, oy, oz;

    // Converting section offsets to eye space and back changes low bits even
    // for static lamps. Reuse only the cell membership, never the position
    // uploaded for shading. Compare to the last actual test to bound drift.
    private void update(int id, float x, float y, float z) {
        int i = id * 4;
        x += ox; y += oy; z += oz;
        float r = classified[i+3];
        if (id < indexedCount && Math.abs(classified[i]-x) <= r && Math.abs(classified[i+1]-y) <= r &&
                Math.abs(classified[i+2]-z) <= r) return;
        classified[i] = x; classified[i+1] = y; classified[i+2] = z;
        classified[i+3] = classify(id, x, y, z);
    }

    // One bit per neighbor in a 3x3x3 cube. Preserve the sphere test's
    // evaluation order at the radius and on wrapped section boundaries.
    private float classify(int id, float x, float y, float z) {
        int cx = (int)Math.floor(x/16), cy = (int)Math.floor(y/16), cz = (int)Math.floor(z/16);
        int center = cell(cx, cy, cz), bits = 0;
        // Each axial distance to a neighbour is at most 16. A displacement
        // of 1/1024 per axis changes d² by at most 3*(32+1/1024)/1024 < .094.
        // Leave extra room for rounding and keep both kinds of boundary exact.
        boolean stable = Math.abs(x-(cx*16+8)) < 7.998f && Math.abs(y-(cy*16+8)) < 7.998f &&
                Math.abs(z-(cz*16+8)) < 7.998f;
        // Every row visits the same two X neighbours. Keep the subtraction
        // order of the Y/Z distances at the exact 15-block boundary.
        float west = Math.max(0, Math.abs(x-(cx*16-8))-8);
        float east = Math.max(0, Math.abs(x-(cx*16+24))-8);
        west *= west;
        east *= east;
        for (int k = cz-1; k <= cz+1; k++) {
            float dz = Math.max(0, Math.abs(z-(k*16+8))-8);
            for (int j = cy-1; j <= cy+1; j++) {
                float dy = Math.max(0, Math.abs(y-(j*16+8))-8);
                float left = 225-dz*dz-dy*dy;
                if (Math.abs(left) <= .125f) stable = false;
                if (left <= 0) continue;
                if (Math.abs(west-left) <= .125f || Math.abs(east-left) <= .125f) stable = false;
                int row = 2 | (west < left ? 1 : 0) | (east < left ? 4 : 0);
                bits |= row << ((k-cz+1)*9 + (j-cy+1)*3);
            }
        }
        if (home[id] != center || neighbors[id] != bits) {
            home[id] = center;
            neighbors[id] = bits;
            dirty = true;
        }
        return stable ? 1f/1024 : 0;
    }

    void begin(float[] nearest, int[] masks, int hands, float x, float y, float z) {
        cachedSignature = 0;
        dirty = indexedCount == 0 || held != hands;
        ox = x; oy = y; oz = z;
        held = hands;
        for (int i = 0; i < nearest.length; i += 8) {
            update(i/8, nearest[i], nearest[i+1], nearest[i+2]);
            for (int j = 0; j < 7; j++) sources[i+j] = Float.floatToRawIntBits(nearest[i+j]);
            sources[i+7] = masks[i/8];
        }
        count = masks.length;
    }

    void add(float x, float y, float z, float power, Geometry.Light light, int tag) {
        if (count == LIMIT) return;
        cachedSignature = 0;
        int i = count * 8;
        update(count, x, y, z);
        sources[i] = Float.floatToRawIntBits(x);
        sources[i+1] = Float.floatToRawIntBits(y);
        sources[i+2] = Float.floatToRawIntBits(z);
        sources[i+3] = Float.floatToRawIntBits(power);
        sources[i+4] = Float.floatToRawIntBits(light.r());
        sources[i+5] = Float.floatToRawIntBits(light.g());
        sources[i+6] = Float.floatToRawIntBits(light.b());
        sources[i+7] = tag;
        count++;
    }

    static int cell(int x, int y, int z) { return (x & 63) | (y & 31) << 6 | (z & 63) << 11; }

    // At either end of an axis a neighbour can wrap around the packed
    // section coordinates. Each axis has just three possible wrap patterns.
    private static int boundary(int x, int mask) { return x == 0 ? 0 : x == mask ? 2 : 1; }

    private static int[][] neighborOffsets() {
        int[] horizontal = {0, 1, 63}, vertical = {0, 1, 31};
        int[][] offsets = new int[27][27];
        int key = 0;
        for (int z : horizontal) for (int y : vertical) for (int x : horizontal) {
            for (int i = 0; i < 27; i++)
                offsets[key][i] = cell(x + i%3 - 1, y + i/3%3 - 1, z + i/9 - 1) - cell(x, y, z);
            key++;
        }
        return offsets;
    }

    private static int[] offsets(int center) {
        return OFFSETS[boundary(center & 63, 63) + 3*boundary((center >> 6) & 31, 31) + 9*boundary(center >> 11, 63)];
    }

    private void invalidate(int center, int bits) {
        if (bits == 0) return;
        int[] offset = offsets(center);
        for (; bits != 0; bits &= bits-1)
            changed.set(center + offset[Integer.numberOfTrailingZeros(bits)]);
    }

    // Link old IDs by home cell. Relabel a row only when the old and new
    // streams have exactly the same membership, local/neighbor split, held
    // prefix and ordering. Every other row goes through the ordinary sampler.
    private boolean relabel() {
        // A sparse list costs less to index directly than to compare.
        if (indexedCount == 0 || count < MIN_RELABEL_SOURCES) return false;
        changed.clear();
        Arrays.fill(heads, 0);
        for (int id = indexedCount - 1; id >= 0; id--) {
            int cell = previousHome[id];
            links[id] = heads[cell];
            heads[cell] = id + 1;
        }
        int last = -1;
        for (int id = 0; id < count; id++) {
            int cell = home[id], old = heads[cell] - 1;
            if (old < 0) {
                invalidate(cell, neighbors[id]);
                continue;
            }
            heads[cell] = links[old];
            // A negative link marks a match, including source zero.
            links[old] = ~id;
            int before = previousBits[old], now = neighbors[id];
            // An out-of-order source may change the in-place partition in
            // crowded(). Untouched rows must map to strictly increasing IDs.
            if (old < last || (old < previousHeld) != (id < held))
                invalidate(cell, before | now);
            else invalidate(cell, before ^ now);
            last = Math.max(last, old);
        }
        for (int id = 0; id < indexedCount; id++)
            if (links[id] >= 0) invalidate(previousHome[id], previousBits[id]);
        // On a scene change rebuild the whole table instead of walking
        // thousands of invalidation masks and copying the previous list.
        if (changed.cardinality() > MAX_CHANGED_CELLS) return false;
        // Reuse the heads as masks. If the source is at offset j from a
        // changed receiver, the receiver is at offset 26-j from that source.
        Arrays.fill(heads, 0);
        for (int row = changed.nextSetBit(0); row >= 0; row = changed.nextSetBit(row+1)) {
            int[] delta = offsets(row);
            for (int j = 0; j < 27; j++) heads[row + delta[j]] |= 1 << (26 - j);
        }
        // Keep only the compact prefix. The new and old rows can overlap.
        if (saved.length < total) saved = new short[Math.min(ids.length, total + total/4)];
        System.arraycopy(ids, 0, saved, 0, total);
        return true;
    }

    private void index(boolean fill, boolean partial) {
        int previous = -1;
        int[] table = OFFSETS[0];
        for (int id = 0; id < count; id++) {
            int center = home[id];
            int bits = neighbors[id];
            if (partial) bits &= heads[center];
            if (bits == 0) continue;
            if (center != previous) {
                table = offsets(center);
                previous = center;
            }
            for (; bits != 0; bits &= bits-1) {
                int cell = center + table[Integer.numberOfTrailingZeros(bits)];
                if (fill) ids[ranges[cell]++] = (short)id;
                else if (counts[cell]++ == 0) occupied.set(cell);
            }
        }
    }

    // Compact toward the start of ids, sampling the whole span instead of the first
    // few rows of a bright surface. The write cursor never overtakes unread input.
    private void sample(int from, int n, int keep) {
        for (int i = 0; i < keep; i++) ids[total++] = ids[from + (i*n + n/2)/keep];
    }

    private void crowded(int cell, int start, int end) {
        // Hands are submitted first. Split the rest into sources in this section
        // and spill from its neighbors, keeping space for light across the seam.
        int room = PER_CELL;
        while (start < end && ids[start] < held) {
            ids[total++] = ids[start++];
            room--;
        }
        int split = start;
        for (int i = start; i < end; i++) {
            short id = ids[i];
            if (home[id] == cell) {
                ids[i] = ids[split];
                ids[split++] = id;
            }
        }
        int local = Math.min(split-start, room - Math.min(end-split, room/4));
        sample(start, split-start, local);
        sample(split, end-split, room-local);
    }

    private void rebuild() {
        boolean partial = relabel();
        // For partial work keep the old rows, even those that lost their
        // last source. index() adds new receivers to the same set.
        if (!partial) occupied.clear();
        index(false, partial);
        int cursor = 0;
        for (int i = occupied.nextSetBit(0); i >= 0; i = occupied.nextSetBit(i+1)) {
            if (partial && !changed.get(i)) {
                // Reuse the final selection in its original order; these
                // rows already fit PER_CELL and must not be sampled twice.
                int oldStart = ranges[i] >>> 8;
                int n = ranges[i] & 255;
                counts[i] = (char)n;
                for (int j = oldStart; j < oldStart+n; j++) ids[cursor++] = (short)~links[saved[j]];
                ranges[i] = cursor;
            } else {
                ranges[i] = cursor;
                cursor += counts[i];
            }
        }
        index(true, partial);
        total = largest = 0;
        int from = 0;
        for (int i = occupied.nextSetBit(0); i >= 0; i = occupied.nextSetBit(i+1)) {
            // Keep even empty receivers byte-identical to the dense prefix table.
            Arrays.fill(ranges, from, i, total << 8);
            from = i + 1;
            int n = counts[i], end = ranges[i], start = end - n;
            counts[i] = 0;
            if (n == 0) occupied.clear(i);
            ranges[i] = total << 8;
            if (n > PER_CELL) crowded(i, start, end);
            else {
                System.arraycopy(ids, start, ids, total, n);
                total += n;
            }
            int kept = Math.min(n, PER_CELL);
            ranges[i] |= kept;
            largest = Math.max(largest, kept);
        }
        Arrays.fill(ranges, from, CELLS, total << 8);
        System.arraycopy(home, 0, previousHome, 0, count);
        System.arraycopy(neighbors, 0, previousBits, 0, count);
        previousHeld = held;
        indexedCount = count;
        dirty = false;
    }

    // xyz contain the world phase. The low byte of w is the largest
    // section count. Its upper bits are zero in every fresh upload.
    static int largestCell(ByteBuffer data) {
        return data.getInt(Frame.HEADER + 16*data.getInt(Frame.LIGHT_GRID) - Integer.BYTES) & 255;
    }

    // The device writes its index into the unused tail of this frame's
    // scene buffer. No host copy, larger scene allocation or history.
    static int reserveScatter(ByteBuffer data, int bytes) {
        int table = data.getInt(Frame.LIGHT_GRID);
        if (table == 0) return 0;
        int tag = Frame.HEADER + 16*table - Integer.BYTES;
        int largest = data.getInt(tag) & 255;
        int start = (data.position()+15) & -16;
        if (largest < 16 || start > bytes-SCATTER_BYTES || start <= tag) return 0;
        int offset = (start-Frame.HEADER)/16;
        data.putInt(tag, largest | (offset << 8));
        return start;
    }

    // Match lightRange(vec3(0)) in common.glsl. The largest cell in the
    // entire level can belong to a distant cave, irrelevant to this view.
    static int eyeCount(ByteBuffer data) {
        int table = Frame.HEADER + 16*data.getInt(Frame.LIGHT_GRID);
        int x = (int)Math.floor(data.getFloat(table-16)/16);
        int y = (int)Math.floor(data.getFloat(table-12)/16);
        int z = (int)Math.floor(data.getFloat(table-8)/16);
        return data.getInt(table + 4*cell(x,y,z)) & 255;
    }

    private int signature() {
        // The fixed list tracks small hand movements with a tolerance.
        int signature = count;
        for (int id = 0; id < held; id++)
            for (int c = 3; c < 8; c++) signature = 31*signature+sources[id*8+c];
        // Expand four iterations of the same 31-based signature together.
        for (int i = 8*held; i < 8*count; i += 4) {
            signature = signature*(31*31*31*31) + sources[i]*(31*31*31) +
                    sources[i+1]*(31*31) + sources[i+2]*31 + sources[i+3];
        }
        return signature == 0 ? 1 : signature;
    }

    void append(ByteBuffer data) {
        if (dirty || indexedCount != count) rebuild();
        int start = (data.position()-Frame.HEADER)/16;
        int table = start + count*2 + 1;
        data.putInt(Frame.LIGHT_GRID, table).putInt(Frame.LIGHT_GRID+4, start)
                .putInt(Frame.LIGHT_GRID+8, table+CELLS/4);
        if (cachedSignature == 0) cachedSignature = signature();
        data.asIntBuffer().put(sources, 0, count*8);
        data.position(data.position()+count*32);
        data.putInt(Frame.LIGHT_GRID+12, cachedSignature);
        data.putFloat(ox).putFloat(oy).putFloat(oz).putInt(largest);
        data.asIntBuffer().put(ranges);
        data.position(data.position()+CELLS*4);
        data.asShortBuffer().put(ids, 0, total);
        data.position(data.position()+((total*2+15)&~15));
    }
}
