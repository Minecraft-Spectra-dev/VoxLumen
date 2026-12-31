package dev.voxlumen;

import java.nio.ByteBuffer;

/** Current-frame bounds used only to disprove clear paths. A false positive
 * leaves the original per-ray shadow query in place, including cutouts. */
final class MovingCasters {
    static final int LIMIT = 8, BYTES = LIMIT * 32;
    private static final float SIDE = 1.15f, PAD = .00025f;
    private final float[] bounds = new float[8 * LIMIT];
    private int count;

    int count() { return count; }

    boolean collect(ByteBuffer vertices, int quads) {
        count = 0;
        // Keep the render-thread walk short even in particle-heavy crowds.
        if (quads > 2048) return false;
        for (int i = 0; i < quads; i++) {
            int base = i * Geometry.QUAD;
            int both = vertices.getInt(base + 24) & vertices.getInt(base + 2 * Geometry.STRIDE + 24);
            int sprite = Geometry.DYNAMIC | Geometry.PARTICLE;
            if ((both & sprite) == sprite) continue;
            float ax = Float.POSITIVE_INFINITY, ay = ax, az = ax;
            float bx = -ax, by = bx, bz = bx;
            for (int j = 0; j < 4; j++) {
                int p = base + j * Geometry.STRIDE;
                float x = vertices.getFloat(p), y = vertices.getFloat(p + 4), z = vertices.getFloat(p + 8);
                ax = Math.min(ax, x); ay = Math.min(ay, y); az = Math.min(az, z);
                bx = Math.max(bx, x); by = Math.max(by, y); bz = Math.max(bz, z);
            }
            if (!Float.isFinite(ax + ay + az + bx + by + bz)) return false;
            // The swept segments in shadow_visibility stay inside this cube.
            if (ax > 32 || ay > 32 || az > 32 || bx < -32 || by < -32 || bz < -32) continue;
            if (!include(ax-PAD, ay-PAD, az-PAD, bx+PAD, by+PAD, bz+PAD)) return false;
        }
        return true;
    }

    private boolean include(float ax, float ay, float az, float bx, float by, float bz) {
        for (int j = (count-1)*8; j >= 0; j -= 8) {
            float x0 = Math.min(ax, bounds[j]), x1 = Math.max(bx, bounds[j+4]);
            float y0 = Math.min(ay, bounds[j+1]), y1 = Math.max(by, bounds[j+5]);
            float z0 = Math.min(az, bounds[j+2]), z1 = Math.max(bz, bounds[j+6]);
            if (x1-x0 > SIDE || y1-y0 > SIDE || z1-z0 > SIDE) continue;
            set(j, x0, y0, z0, x1, y1, z1);
            return true;
        }
        if (count == LIMIT) return false;
        set(count++ * 8, ax, ay, az, bx, by, bz);
        return true;
    }

    private void set(int j, float ax, float ay, float az, float bx, float by, float bz) {
        bounds[j] = ax;   bounds[j+1] = ay; bounds[j+2] = az;
        bounds[j+4] = bx; bounds[j+5] = by; bounds[j+6] = bz;
    }

    void write(ByteBuffer out) {
        for (int i = 0; i < count*8; i++) out.putFloat(bounds[i]);
    }
}
