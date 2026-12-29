package dev.voxlumen;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/** Exercise the upload observer without loading DH, Minecraft or a GPU device. */
final class DhHeightChecks {
    private enum Format { INDEXED_POS_TEXTURE_SIZE_COLORS_OFFSET_BLOCK_MATERIAL_META, OTHER }
    private static final Format INDEXED = Format.INDEXED_POS_TEXTURE_SIZE_COLORS_OFFSET_BLOCK_MATERIAL_META;
    private static final long POS = (-2L & 0xfffffffL) << 8 | -1L << 36 | 8L;
    public int getMinHeight() { return -64; }

    private static void face(ByteBuffer b, int x, int z, int y, int size, int direction, int material) {
        b.putInt(x | ((y + 64) << 16)).putInt(z).putInt(size | (size << 16));
        b.putInt(-1).putInt(-1).putInt(0).putInt(material << 24).putInt((2 << 16) | (direction << 8) | 15);
    }

    static void run() {
        var level = new DhHeightChecks();
        var heights = new DistantHeights();
        var b = ByteBuffer.allocate(4 + 5 * 32).order(ByteOrder.LITTLE_ENDIAN).position(4);
        face(b, 31, 31, 64, 2, 1, 3); // cross both 32-column tile boundaries
        face(b, 0, 0, 97, 1, 9, 3);  // model
        face(b, 1, 0, 98, 1, 4, 3);  // side
        face(b, 2, 0, 99, 1, 1, 12); // water
        face(b, 63, 0, 100, 2, 1, 3); // invalid extent
        b.flip().position(4);
        var extra = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
        face(extra, 32, 32, 70, 1, 1, 1);
        extra.flip();
        long a = DistantHeights.key(-4, -2, 2), d = DistantHeights.key(-3, -1, 2);
        try (var tiles = new DhHeightTiles(heights)) {
            tiles.begin(level);
            if (DhHeightTiles.capture(POS, level, Format.OTHER, List.of(b), null) != null)
                throw new AssertionError("Unsupported DH vertex format");
            var old = DhHeightTiles.capture(POS, level, INDEXED, List.of(b), List.of(extra));
            tiles.flush();
            if (heights.get(a) != null || b.position() != 4) throw new AssertionError("Premature DH upload or modified buffer");
            old.uploaded(true);
            tiles.idle(level);
            tiles.begin(level);
            if (heights.get(a)[1023] != 64 || heights.get(d)[0] != 70
                    || heights.get(DistantHeights.key(-4, -1, 2))[31] != 64
                    || heights.get(DistantHeights.key(-3, -2, 2))[992] != 64)
                throw new AssertionError("DH tile split, signed origin or topmost surface");
            for (int i = 0; i < 1023; i++)
                if (heights.get(a)[i] != Short.MIN_VALUE) throw new AssertionError("Invented DH column");
            var next = DhHeightTiles.capture(POS, level, INDEXED, List.of(b), null);
            next.uploaded(true);
            old.uploaded(false);
            tiles.flush();
            if (heights.get(d)[0] != 64) throw new AssertionError("DH replacement lost to old close");
            next.uploaded(false);
            tiles.flush();
            if (heights.get(d) != null) throw new AssertionError("Retired DH surface");
            var pending = DhHeightTiles.capture(POS, level, INDEXED, List.of(b), null);
            tiles.begin(new DhHeightChecks());
            pending.uploaded(true);
            tiles.flush();
            if (heights.get(a) != null) throw new AssertionError("DH upload leaked into a different level");
            var replacement = new DistantHeights();
            try (var current = new DhHeightTiles(replacement)) {
                current.begin(level);
                tiles.idle(null);
                var accepted = DhHeightTiles.capture(POS, level, INDEXED, List.of(b), null);
                if (accepted == null) throw new AssertionError("Old DH shutdown detached the new observer");
                accepted.uploaded(true);
                current.idle(level);
                if (replacement.get(a)[1023] != 64) throw new AssertionError("Lost idle DH upload");
                var stale = DhHeightTiles.capture(POS, level, INDEXED, List.of(b), null);
                current.idle(null);
                if (current.watching() || replacement.get(a) != null
                        || DhHeightTiles.capture(POS, level, INDEXED, List.of(b), null) != null)
                    throw new AssertionError("Inactive DH observer retained its level");
                current.begin(level);
                stale.uploaded(true);
                current.flush();
                if (replacement.get(a) != null) throw new AssertionError("Retired DH queue reused after reactivation");
            }
        }
    }
}
