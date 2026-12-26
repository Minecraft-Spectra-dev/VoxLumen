package dev.voxlumen;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;

/** Leave a world safely on the next client task, never re-enter the render loop mid-pass. */
public final class Unsupported {
    private Unsupported() {}
    public static void queue(Minecraft client,String reason) {
        var world=client.level;
        Config.LOG.error("VoxLumen cannot render the world: {}",reason);
        client.schedule(() -> {
            if (world==null || client.level!=world) return;
            var message=Component.literal(reason+"\n详情请查看 logs/latest.log 中的 VoxLumen 记录。");
            client.disconnect(new DisconnectedScreen(new TitleScreen(),Component.literal("VoxLumen · Vulkan RT"),message),false);
        });
    }
}
