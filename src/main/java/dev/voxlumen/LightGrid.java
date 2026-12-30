package dev.voxlumen;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.BitSet;

/** Extra emitters for crowded scenes. Each receiving section only visits lights whose
 * 15-block sphere can reach it. Wrapped cells still get an exact distance test in GLSL. */
final class LightGrid {
    static final int LIMIT = 32768;
    private static final int CELLS = 64 * 32 * 64, PER_CELL = 128;
    static final int MAX_BYTES = 16 + CELLS * 4 + LIMIT * (32 + 27 * 2);

    private final float[] sources = new float[LIMIT * 8];
    private final int[] tags = new int[LIMIT];
    private final int[] ranges = new int[CELLS];
    private final short[] ids = new short[LIMIT * 27];
    private final int[] home = new int[LIMIT], neighbors = new int[LIMIT];
    // No source can reach a cell twice, even across a wrapped edge.
    private final char[] counts = new char[CELLS];
    private final BitSet occupied = new BitSet(CELLS);
    private int count, indexedCount, total, held, largest;
    private boolean dirty;
    private float ox, oy, oz, previousX, previousY, previousZ;

    // Compare the exact coordinates used to test the receiver sphere. When
    // movement does not cancel out, only a changed cell or footprint matters.
    private void update(int id, float x, float y, float z) {
        int i = id * 8;
        x += ox; y += oy; z += oz;
        if (id >= indexedCount || sources[i]+previousX != x || sources[i+1]+previousY != y
                || sources[i+2]+previousZ != z) classify(id, x, y, z);
    }

    // One bit per neighbor in a 3x3x3 cube. Preserve the sphere test's
    // evaluation order at the radius and on wrapped section boundaries.
    private void classify(int id, float x, float y, float z) {
        int cx = (int)Math.floor(x/16), cy = (int)Math.floor(y/16), cz = (int)Math.floor(z/16);
        int center = cell(cx, cy, cz), bits = 0;
        for (int k = cz-1; k <= cz+1; k++) {
            float dz = Math.max(0, Math.abs(z-(k*16+8))-8);
            for (int j = cy-1; j <= cy+1; j++) {
                float dy = Math.max(0, Math.abs(y-(j*16+8))-8);
                float left = 225-dz*dz-dy*dy;
                if (left <= 0) continue;
                for (int h = cx-1; h <= cx+1; h++) {
                    float dx = Math.max(0, Math.abs(x-(h*16+8))-8);
                    if (dx*dx >= left) continue;
                    bits |= 1 << ((k-cz+1)*9 + (j-cy+1)*3 + h-cx+1);
                }
            }
        }
        if (home[id] != center || neighbors[id] != bits) {
            home[id] = center;
            neighbors[id] = bits;
            dirty = true;
        }
    }

    void begin(float[] nearest, int[] masks, int hands, float x, float y, float z) {
        dirty = indexedCount == 0 || held != hands;
        previousX = ox; previousY = oy; previousZ = oz;
        ox = x; oy = y; oz = z;
        held = hands;
        for (int i = 0; i < nearest.length; i += 8)
            update(i/8, nearest[i], nearest[i+1], nearest[i+2]);
        System.arraycopy(nearest, 0, sources, 0, nearest.length);
        System.arraycopy(masks, 0, tags, 0, masks.length);
        count = masks.length;
    }

    void add(float x, float y, float z, float power, Geometry.Light light, int tag) {
        if (count == LIMIT) return;
        int i = count * 8;
        update(count, x, y, z);
        sources[i] = x; sources[i+1] = y; sources[i+2] = z; sources[i+3] = power;
        sources[i+4] = light.r(); sources[i+5] = light.g(); sources[i+6] = light.b();
        tags[count++] = tag;
    }

    static int cell(int x, int y, int z) { return (x & 63) | (y & 31) << 6 | (z & 63) << 11; }

    private void index(boolean fill) {
        for (int id = 0; id < count; id++) {
            int center = home[id], x = center & 63, y = (center >> 6) & 31, z = center >> 11;
            for (int bits = neighbors[id]; bits != 0; bits &= bits-1) {
                int n = Integer.numberOfTrailingZeros(bits);
                int cell = cell(x + n%3 - 1, y + n/3%3 - 1, z + n/9 - 1);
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
        index(false);
        int cursor = 0;
        for (int i = occupied.nextSetBit(0); i >= 0; i = occupied.nextSetBit(i+1)) {
            ranges[i] = cursor;
            cursor += counts[i];
        }
        index(true);
        total = largest = 0;
        int from = 0;
        for (int i = occupied.nextSetBit(0); i >= 0; i = occupied.nextSetBit(i+1)) {
            // Keep even empty receivers byte-identical to the dense prefix table.
            Arrays.fill(ranges, from, i, total << 8);
            from = i + 1;
            int n = counts[i], end = ranges[i], start = end - n;
            counts[i] = 0;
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
        occupied.clear();
        indexedCount = count;
    }

    // The shader reads only xyz of the phase vector before the cell table.
    static int largestCell(ByteBuffer data) {
        return data.getInt(Frame.HEADER + 16*data.getInt(Frame.LIGHT_GRID) - Integer.BYTES);
    }

    void append(ByteBuffer data) {
        if (dirty || indexedCount != count) rebuild();
        int start = (data.position()-Frame.HEADER)/16;
        int table = start + count*2 + 1;
        data.putInt(Frame.LIGHT_GRID, table).putInt(Frame.LIGHT_GRID+4, start)
                .putInt(Frame.LIGHT_GRID+8, table+CELLS/4);
        int signature = count;
        for (int id = 0; id < count; id++) {
            int i = id * 8;
            for (int c = 0; c < 7; c++) {
                data.putFloat(sources[i+c]);
                // The fixed list tracks small hand movements with a tolerance.
                if (id >= held || c >= 3) signature = 31*signature+Float.floatToIntBits(sources[i+c]);
            }
            signature = 31*signature+tags[id];
            data.putInt(tags[id]);
        }
        data.putInt(Frame.LIGHT_GRID+12, signature == 0 ? 1 : signature);
        data.putFloat(ox).putFloat(oy).putFloat(oz).putInt(largest);
        data.asIntBuffer().put(ranges);
        data.position(data.position()+CELLS*4);
        data.asShortBuffer().put(ids, 0, total);
        data.position(data.position()+((total*2+15)&~15));
    }
}
