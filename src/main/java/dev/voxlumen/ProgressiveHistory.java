package dev.voxlumen;

import java.nio.ByteBuffer;

/** Lighting at the start of the integration, not just one frame ago.
 * A slow sunrise must eventually retire night samples even at high frame rates. */
final class ProgressiveHistory {
    private final int[] lights = new int[Frame.LIGHTS * 8];
    private final float[] sky = new float[8];
    private float rain, thunder, fight;
    private int revision, count, medium, lightGrid;
    private boolean ready;

    boolean restart(ByteBuffer view, int currentRevision, boolean reset) {
        int n = (int) view.getFloat(Frame.VIEW_BYTES - 4);
        int cameraMedium = view.getInt(Frame.FLAGS_OFFSET + 4);
        boolean flash = view.getInt(Lightning.COUNT) != 0;
        boolean changed = !ready || reset || flash || revision != currentRevision || count != n
                || lightGrid != view.getInt(Frame.LIGHT_GRID + 12)
                || cameraMedium != medium || view.getFloat(108) == 0
                || Math.abs(view.getFloat(Frame.WEATHER_OFFSET) - rain) > .05f
                || Math.abs(view.getFloat(Frame.WEATHER_OFFSET + 4) - thunder) > .05f
                || Math.abs(view.getFloat(Frame.EFFECTS + 52) - fight) > .04f;
        // Sun direction is irrelevant in dimensions without sunlight.
        int from = view.getFloat(Frame.SKY_OFFSET + 12) == 0 ? 4 : 0;
        if (!changed && from == 0) changed = (view.getFloat(Frame.SUN_OFFSET + 4) >= 0) != (sky[1] >= 0);
        for (int i = from; !changed && i < sky.length; i++)
            changed = Math.abs(view.getFloat(Frame.SUN_OFFSET + 4 * i) - sky[i]) > .03f;
        for (int i = 0; !changed && i < n * 8; i++) {
            int value = view.getInt(Frame.VIEW_BYTES + 4 * i);
            // A held light can bob slightly while the camera is stationary.
            changed = value != lights[i] && (i % 8 >= 3 ||
                    Math.abs(Float.intBitsToFloat(value) - Float.intBitsToFloat(lights[i])) > .025f);
        }
        if (changed) {
            revision = currentRevision;
            count = n;
            lightGrid = view.getInt(Frame.LIGHT_GRID + 12);
            medium = cameraMedium;
            rain = view.getFloat(Frame.WEATHER_OFFSET);
            thunder = view.getFloat(Frame.WEATHER_OFFSET + 4);
            fight = view.getFloat(Frame.EFFECTS + 52);
            for (int i = 0; i < sky.length; i++) sky[i] = view.getFloat(Frame.SUN_OFFSET + 4 * i);
            for (int i = 0; i < n * 8; i++) lights[i] = view.getInt(Frame.VIEW_BYTES + 4 * i);
        }
        ready = !flash;
        return changed;
    }
}
