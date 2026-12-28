package dev.voxlumen.compat;

import dev.voxlumen.HyperionPanel;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Extend the host's asynchronous directory listing without owning any of its widgets. */
@Pseudo
@Mixin(targets = "dev.hyperion.client.VoxPresets", remap = false)
abstract class HyperionPresetsMixin {
    @Shadow private CompletableFuture<List<Path>> listing;
    @Shadow private boolean export;

    @Inject(method = "refresh()V", at = @At("RETURN"), require = 0)
    private void vl$builtins(CallbackInfo ci) {
        boolean saving = export;
        if (listing != null) listing = listing.thenApply(files -> HyperionPanel.presetList(files, saving));
    }

    @Inject(method = "stem(Ljava/nio/file/Path;)Ljava/lang/String;", at = @At("HEAD"), cancellable = true, require = 0)
    private static void vl$label(Path file, CallbackInfoReturnable<String> ci) {
        String label = HyperionPanel.presetLabel(file);
        if (label != null) ci.setReturnValue(label);
    }
}
