package dev.voxlumen;

/** Stored with the extracted camera. The ordinal is scene.mode.w in trace.comp. */
public enum CameraMedium {
    AIR, WATER, ICE, GLASS;

    public interface Link {
        CameraMedium vl$medium();
        void vl$setMedium(CameraMedium medium);
    }
}
