package dev.voxlumen;

import net.minecraft.client.renderer.SubmitNodeStorage;

public interface LevelBridge {
    /** Extraction hands out every section update once, so consume them even without a world frame. */
    void vl$updateSections();
    void vl$updateAndCollect(SubmitNodeStorage storage, SubmitNodeStorage self);
}
