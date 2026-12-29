package dev.voxlumen;

import java.util.Arrays;

final class SgFaceChecks {
    private record Renderer(SgFaceColors.Atlas fZxwXuJiQP) {}
    private record Models(int[] fhhMiGcaFK) {}
    private record Biomes(int[] colors) {}

    static void run() {
        long[] atlas = new long[256];
        int[] gpu = new int[24], properties = {0, 0x1f9}, tints = new int[3072];
        var renderer = new Renderer(() -> atlas);
        var models = new Models(properties);
        var biomes = new Biomes(tints);
        var colors = SgFaceColors.open(renderer, models, biomes, gpu);
        if (colors == null || SgFaceColors.open(new Object(), models, biomes, gpu) != null)
            throw new AssertionError("SGVK optional palette ABI");
        int[] packed = new int[14], expanded = new int[24], expected = new int[18];
        int[] counts = {1, 1, 1, 1, 1, 1};
        int packY = (32768 - 64) << 16 | 1 << 8;
        int[][][] chain = new int[2][5][1];
        gpu[21] = 8;
        for (int f = 0; f < 6; f++) {
            gpu[12 + f] = 0x40f0f0;
            gpu[18 + f / 2] |= (130 + f) << ((f & 1) * 16);
            chain[0][4][0] = 0xff204080 + (f << 16);
            SgFaceColors.capture(atlas, 130 + f, chain);
            // Merged side walls rise vertically even at a tile's last column.
            int x = f < 4 ? 27 : 31, z = f < 2 ? 24 : f < 4 ? 31 : 27;
            int size = 4 | (f < 2 ? 7 : 31) << 5;
            packed[f * 2] = x | z << 5 | 22 << 10 | f << 21 | 0xb9000000;
            packed[f * 2 + 1] = size | 11 << 10 | 1 << 18 | Integer.MIN_VALUE;
            expanded[f * 4 + 3] = 1 | 0xc000 | 11 << 16 | 0xb9000000;
            expected[f * 3] = x | z << 5 | 4076 << 10 | f << 24;
            expected[f * 3 + 1] = 0x804020 + f | (0xa0 + f) << 24;
            expected[f * 3 + 2] = size;
        }
        packed[12] = packed[0]; // trailing cull box, deliberately shaped like a valid face
        packed[13] = packed[1];
        for (int level = 0; level <= 5; level++) {
            for (int f = 0; f < 6; f++) {
                int x = f < 4 ? 27 : 31, z = f < 2 ? 24 : f < 4 ? 31 : 27;
                expanded[f * 4] = ((-64 + x) << level) ^ Integer.MIN_VALUE;
                expanded[f * 4 + 1] = (96 + z) << level;
                expanded[f * 4 + 2] = 4076 | f << 14 | expected[f * 3 + 2] << 17 | level << 27;
            }
            if (!Arrays.equals(expected, colors.collect(-2, 3, level, counts, packed, packY, true))
                    || !Arrays.equals(expected, colors.collect(-2, 3, level, counts, expanded, 0, false)))
                throw new AssertionError("SGVK packed/expanded solid face records at level " + level);
        }

        int[] one = {1, 0, 0, 0, 0, 0};
        if (colors.collect(-1, 3, 5, one, expanded, 0, false) != null
                || colors.collect(-2, 3, 4, one, expanded, 0, false) != null
                || colors.collect(-2, 3, 6, one, packed, packY, true) != null
                || colors.collect(-2, 3, 0, counts, new int[11], packY, true) != null)
            throw new AssertionError("SGVK invalid tile bounds or level");
        expanded[1]++;
        if (colors.collect(-2, 3, 5, one, expanded, 0, false) != null)
            throw new AssertionError("SGVK off-grid coarse face");
        int[] adjacent = {packed[0], packed[1], packed[0] & 0xffffff, packed[1]};
        int[] pair = colors.collect(-2, 3, 3, new int[]{2, 0, 0, 0, 0, 0}, adjacent, packY, true);
        if (pair[1] != 0xa0804020 || pair[4] != 0x804020)
            throw new AssertionError("SGVK shared material must retain per-face light");
        chain[0][4][0] = 0xffffffff;
        chain[1][4][0] = 255;
        SgFaceColors.capture(atlas, 130, chain);
        gpu[21] = 8 | 2 | 10 << 8;
        tints[11 * 4 + 1] = 0xa0c0ff;
        if (colors.collect(-2, 3, 5, one, packed, packY, true)[1] != 0xd7ffc0a0)
            throw new AssertionError("SGVK tinted emission");
        gpu[21] = 8 | 6;
        gpu[22] = 3;
        tints[1024 + 11 * 8 + 3] = 0x204060;
        if (colors.collect(-2, 3, 2, one, packed, packY, true)[1] != 0xa0604020)
            throw new AssertionError("SGVK extended biome palette");
        gpu[21] = 8 | 5;
        gpu[22] = 0x00ff00;
        chain[1][4][0] = 128;
        SgFaceColors.capture(atlas, 130, chain);
        if (colors.collect(-2, 3, 0, one, packed, packY, true)[1] != 0xa07fff7f)
            throw new AssertionError("SGVK partial tint mask");

        for (int bit : new int[]{16, 32, 64, 128, 4096}) {
            gpu[21] = 8 | bit;
            if (colors.collect(-2, 3, 0, one, packed, packY, true) != null)
                throw new AssertionError("SGVK non-solid model flag " + bit);
        }
        gpu[21] = 8;
        for (int bit : new int[]{1, 1 << 16, 1 << 21, 1 << 22, 1 << 24}) {
            gpu[17] = 0x40f0f0 ^ bit;
            if (colors.collect(-2, 3, 0, one, packed, packY, true) != null)
                throw new AssertionError("SGVK invalid opposite face " + bit);
        }
        gpu[17] = 0x40f0f0;
        SgFaceColors.capture(atlas, 130, null);
        if (colors.collect(-2, 3, 5, one, packed, packY, true) != null)
            throw new AssertionError("SGVK missing atlas color");
    }
}
