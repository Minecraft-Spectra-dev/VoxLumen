package dev.voxlumen.compat;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.voxlumen.HyperionPanel;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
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
        if (vl$managesLibraries()) vl$ui.shown();
    }

    @Inject(method = "row", at = @At("HEAD"), cancellable = true, require = 0)
    private void vl$modelRow(@Coerce Object field, int y, boolean compact, CallbackInfoReturnable<Integer> ci) {
        if (vl$managesLibraries() && vl$ui.hiddenModel(field)) ci.setReturnValue(y);
    }

    @ModifyExpressionValue(method = {"row", "bump"}, at = @At(value = "INVOKE",
            target = "Ldev/hyperion/client/VoxSchema$Field;choices()Ljava/util/List;"), require = 0)
    private List<?> vl$availableChoices(List<?> choices) {
        return vl$managesLibraries() ? vl$ui.choices(choices) : choices;
    }

    @ModifyArg(method = "state", at = @At(value = "INVOKE",
            target = "Ldev/hyperion/client/VoxSchema$Field;selected(Ljava/lang/Object;Ljava/lang/Object;)Z"),
            index = 0, require = 0)
    private Object vl$effectiveSelection(Object value) {
        return vl$managesLibraries() ? vl$ui.selectedValue(value) : value;
    }

    @Inject(method = "activate", at = @At("HEAD"), require = 0)
    private void vl$reset(@Coerce Object control, CallbackInfo ci) {
        if (vl$managesLibraries()) vl$ui.activating(control);
    }

    @Inject(method = "activate", at = @At("RETURN"), require = 0)
    private void vl$resetDone(@Coerce Object control, CallbackInfo ci) {
        if (vl$ui != null) vl$ui.activated();
    }

    @Inject(method = "preview()V", at = @At("HEAD"), require = 0)
    private void vl$linkChoices(CallbackInfo ci) {
        if (vl$managesLibraries()) vl$ui.startPreview();
    }

    @Inject(method = "preview()V", at = @At("RETURN"), require = 0)
    private void vl$previewComplete(CallbackInfo ci) {
        if (vl$ui != null) vl$ui.finishPreview();
    }

    // Advance the transfer before the host reads its status, including on early-return paths.
    @Inject(method = "tick()V", at = @At("HEAD"), require = 0)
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
        String label = HyperionPanel.choiceLabel(field, value);
        if (label != null) ci.setReturnValue(label);
    }

    @Inject(method = "locked", at = @At("HEAD"), cancellable = true, require = 0)
    private void vl$lockSetting(@Coerce Object field, CallbackInfoReturnable<Boolean> ci) {
        if (vl$managesLibraries() && vl$ui.locked(field)) ci.setReturnValue(true);
    }

    @Inject(method = "hint", at = @At("HEAD"), cancellable = true, require = 0)
    private void vl$omitSettingHint(@Coerce Object control, CallbackInfoReturnable<String> ci) {
        if (vl$managesLibraries() && vl$ui.isSetting(control)) ci.setReturnValue("");
    }
}
