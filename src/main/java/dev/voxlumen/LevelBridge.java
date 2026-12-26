package dev.voxlumen;

import net.minecraft.client.renderer.SubmitNodeStorage;

public interface LevelBridge {
    void vl$updateAndCollect(SubmitNodeStorage storage, SubmitNodeStorage self);
}
