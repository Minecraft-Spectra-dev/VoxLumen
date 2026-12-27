package dev.voxlumen;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.*;

/**
 * Coordinates missing-library download popups across both the native VoxLumen SettingsScreen
 * and third-party settings UIs (such as Hyperion's VoxPanel) that preview via Config.current()
 * and save via Config.apply().
 */
final class LibraryPrompts {
    private LibraryPrompts() {}

    private static final Set<RuntimeLibraries.Pack> SKIPPED_PROMPT = EnumSet.noneOf(RuntimeLibraries.Pack.class);
    private static Screen lastPreviewScreen;
    private static final Set<RuntimeLibraries.Pack> PREVIEW_PROMPTED = EnumSet.noneOf(RuntimeLibraries.Pack.class);
    private static final ThreadLocal<Boolean> SUPPRESS_APPLY_HOOK = ThreadLocal.withInitial(() -> Boolean.FALSE);

    static void clearState() {
        SKIPPED_PROMPT.clear();
        PREVIEW_PROMPTED.clear();
        lastPreviewScreen = null;
    }

    static boolean shouldPromptOnCommit(Config baseline, Config candidate, List<RuntimeLibraries.Pack> missing) {
        if (missing.isEmpty()) return false;
        boolean modeChanged = baseline == null
                || candidate.upscaler() != baseline.upscaler()
                || candidate.reconstruction() != baseline.reconstruction()
                || candidate.frameGen() != baseline.frameGen();
        if (modeChanged) {
            SKIPPED_PROMPT.removeAll(missing);
        }
        return modeChanged || !SKIPPED_PROMPT.containsAll(missing);
    }

    static void markSkipped(Collection<RuntimeLibraries.Pack> packs) {
        SKIPPED_PROMPT.addAll(packs);
    }

    @FunctionalInterface
    interface IoRunnable {
        void run() throws java.io.IOException;
    }

    static void applyWithoutPostHook(IoRunnable action) throws java.io.IOException {
        SUPPRESS_APPLY_HOOK.set(Boolean.TRUE);
        try {
            action.run();
        } finally {
            SUPPRESS_APPLY_HOOK.set(Boolean.FALSE);
        }
    }

    /**
     * Called from PathRenderer when Config.current() changes while a third-party config panel
     * (e.g. Hyperion VoxPanel) is open and live-previewing a newly selected backend whose DLL is missing.
     */
    static void onPreviewChange(Minecraft minecraft, Config previous, Config updated) {
        if (minecraft == null || previous == null || updated == null) return;
        Screen current = minecraft.gui.screen();
        if (current == null || current instanceof SettingsScreen || current instanceof LibraryDownloadScreen) {
            return;
        }
        if (current != lastPreviewScreen) {
            lastPreviewScreen = current;
            PREVIEW_PROMPTED.clear();
        }

        RuntimeLibraries.Pack missingPack = null;
        Component techName = null;
        boolean upscalerChanged = updated.upscaler() != previous.upscaler()
                || (previous.reconstruction() == Reconstruction.NATIVE && updated.reconstruction() != Reconstruction.NATIVE);
        if (upscalerChanged && updated.upscaler().library != null
                && updated.reconstruction() != Reconstruction.NATIVE
                && !RuntimeLibraries.isInstalled(updated.upscaler().library)
                && !PREVIEW_PROMPTED.contains(updated.upscaler().library)) {
            missingPack = updated.upscaler().library;
            techName = SettingsScreen.text("upscaler." + updated.upscaler().name().toLowerCase(Locale.ROOT));
        } else if (updated.frameGen() != previous.frameGen()
                && updated.frameGen().library != null
                && !RuntimeLibraries.isInstalled(updated.frameGen().library)
                && !PREVIEW_PROMPTED.contains(updated.frameGen().library)) {
            missingPack = updated.frameGen().library;
            techName = SettingsScreen.text("frameGen." + updated.frameGen().name().toLowerCase(Locale.ROOT));
        }

        if (missingPack != null) {
            PREVIEW_PROMPTED.add(missingPack);
            final RuntimeLibraries.Pack pack = missingPack;
            final Component title = techName;
            minecraft.execute(() -> {
                Screen screenNow = minecraft.gui.screen();
                if (screenNow == current && !RuntimeLibraries.isInstalled(pack)) {
                    minecraft.gui.setScreen(LibraryDownloadScreen.forTechnology(screenNow, pack, title, null));
                }
            });
        }
    }

    /**
     * Called from Config.apply() when saved by an external UI (such as Hyperion's VoxPanel)
     * so missing libraries still open the download / local-path popup even on the title screen.
     */
    static void onExternalApply(Config previous, Config applied) {
        if (Boolean.TRUE.equals(SUPPRESS_APPLY_HOOK.get()) || applied == null) return;
        var missing = RuntimeLibraries.missingFor(applied);
        if (!shouldPromptOnCommit(previous, applied, missing)) return;
        try {
            var mc = Minecraft.getInstance();
            if (mc == null || mc.gui == null) return;
            mc.execute(() -> {
                var stillMissing = RuntimeLibraries.missingFor(applied);
                if (stillMissing.isEmpty()) return;
                Screen screenNow = mc.gui.screen();
                if (screenNow instanceof LibraryDownloadScreen) return;
                mc.gui.setScreen(LibraryDownloadScreen.forPostApply(
                        screenNow, stillMissing, () -> markSkipped(RuntimeLibraries.missingFor(applied))));
            });
        } catch (Throwable ignored) {
            // Headless tests have no initialized Minecraft client singleton.
        }
    }
}
