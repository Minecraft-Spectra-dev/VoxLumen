package dev.voxlumen.mixin;

import dev.voxlumen.RendererPlugin;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The only VoxLumen hook left active on unsupported Sodium setups. */
@Mixin(TitleScreen.class)
abstract class SodiumNoticeMixin extends Screen {
    protected SodiumNoticeMixin(Component title) { super(title); }

    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void vl$sodiumNotice(GuiGraphicsExtractor g, CallbackInfo ci) {
        if (!RendererPlugin.SODIUM || RendererPlugin.SODIUM_ACTIVE) return;
        var title = Component.translatable("voxlumen.sodium.incompatible");
        var action = Component.translatable("voxlumen.sodium.action");
        int half = (Math.max(font.width(title), font.width(action)) + 1) / 2 + 6;
        g.nextStratum();
        g.pose().pushMatrix();
        try {
            g.pose().translate(width / 2, 2);
            g.pose().scale(Math.min(1f, Math.max(1, width - 4) / (2f * half)));
            g.fill(-half, 0, half, 24, 0xD8171010);
            g.centeredText(font, title, 0, 3, 0xFFFFB562);
            g.centeredText(font, action, 0, 14, 0xFFFFFFFF);
        } finally {
            g.pose().popMatrix();
        }
    }
}
