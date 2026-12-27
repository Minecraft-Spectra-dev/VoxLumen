package dev.voxlumen.compat;

import dev.voxlumen.HyperionPanel;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import java.nio.file.Path;
import java.util.List;

/** Optional additions to Hyperion's own VoxLumen panel. All ordinary options come from its schema. */
@Pseudo
@Mixin(targets = "dev.hyperion.client.VoxPanel", remap = false)
abstract class HyperionPanelMixin implements HyperionPanel.Host {
    @Unique private HyperionPanel vl$ui;

    @Override public HyperionPanel vl$qualityPanel() { return vl$ui; }
    @Override public boolean vl$managesLibraries() { return vl$ui != null && vl$ui.active(); }

    @Inject(method = "init()V", at = @At("TAIL"), require = 0)
    private void vl$shown(CallbackInfo ci) {
        if (vl$ui == null) vl$ui = HyperionPanel.connect((Screen)(Object)this);
        else vl$ui.shown();
    }

    @Inject(method = "activate", at = @At("HEAD"), require = 0)
    private void vl$reset(@Coerce Object control, CallbackInfo ci) {
        if (vl$managesLibraries()) vl$ui.activating(control);
    }

    @Inject(method = "preview()V", at = @At("HEAD"), require = 0)
    private void vl$linkChoices(CallbackInfo ci) {
        if (vl$managesLibraries()) vl$ui.startPreview();
    }

    @Inject(method = "preview()V", at = @At("RETURN"), require = 0)
    private void vl$previewComplete(CallbackInfo ci) {
        if (vl$ui != null) vl$ui.finishPreview();
    }

    @Inject(method = "tick()V", at = @At("TAIL"), require = 0)
    private void vl$refreshLibraries(CallbackInfo ci) {
        if (vl$managesLibraries()) vl$ui.tick();
    }

    // VoxPanel currently inherits the empty Screen method. Defer if a future host adds its own.
    @Unique(silent = true)
    public void onFilesDrop(List<Path> paths) {
        if (vl$managesLibraries()) vl$ui.dropped(paths);
    }

    @Inject(method = "removed()V", at = @At("HEAD"), require = 0)
    private void vl$closeFiles(CallbackInfo ci) {
        if (vl$ui != null) vl$ui.removed();
    }

    @Inject(method = "apply()V", at = @At("HEAD"), cancellable = true, require = 0)
    private void vl$checkLibraries(CallbackInfo ci) {
        if (vl$managesLibraries() && vl$ui.confirm()) ci.cancel();
    }

    @Inject(method = "display", at = @At("HEAD"), cancellable = true, require = 0)
    private static void vl$label(@Coerce Object field, Object value, CallbackInfoReturnable<String> ci) {
        String label = HyperionPanel.antialiasLabel(field, value);
        if (label != null) ci.setReturnValue(label);
    }

    @Inject(method = "drawPage", at = @At("HEAD"), require = 0)
    private void vl$start(GuiGraphicsExtractor g, int x, int y, CallbackInfo ci) {
        if (vl$managesLibraries()) vl$ui.begin(g, x, y);
    }

    @Inject(method = "paint", at = @At("HEAD"), cancellable = true, require = 0)
    private void vl$row(@Coerce Object canvas, @Coerce Object control, int accent, int light,
                        int fill, float fade, CallbackInfo ci) {
        if (vl$managesLibraries() && vl$ui.paint(canvas, control)) ci.cancel();
    }

    @Inject(method = "locked", at = @At("HEAD"), cancellable = true, require = 0)
    private void vl$lockMultiplier(@Coerce Object field, CallbackInfoReturnable<Boolean> ci) {
        if (vl$managesLibraries() && vl$ui.locked(field)) ci.setReturnValue(true);
    }

    @Inject(method = "hint", at = @At("HEAD"), cancellable = true, require = 0)
    private void vl$contextHint(@Coerce Object control, CallbackInfoReturnable<String> ci) {
        if (vl$managesLibraries()) {
            String hint = vl$ui.hint(control);
            if (hint != null) ci.setReturnValue(hint);
        }
    }

    @Inject(method = "mouseClicked", at = @At("HEAD"), cancellable = true, require = 0)
    private void vl$libraries(MouseButtonEvent event, boolean doubleClick, CallbackInfoReturnable<Boolean> ci) {
        if (vl$managesLibraries() && vl$ui.click(event)) ci.setReturnValue(true);
    }
}
