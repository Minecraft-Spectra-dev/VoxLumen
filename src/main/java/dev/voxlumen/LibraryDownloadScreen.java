package dev.voxlumen;

import dev.voxlumen.RuntimeLibraries.Pack;
import dev.voxlumen.RuntimeLibraries.State;
import dev.voxlumen.RuntimeLibraries.Status;
import dev.voxlumen.RuntimeLibraries.Vendor;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static dev.voxlumen.SettingsScreen.text;

/** A resource operation, separate from the two-level settings draft. */
final class LibraryDownloadScreen extends Screen {
    private static Component hint(String key) { return text("hint." + key); }

    private static final Identifier BACKGROUND = Identifier.withDefaultNamespace("popup/background");
    private static final Identifier BAR = Identifier.withDefaultNamespace("boss_bar/green_background");
    private static final Identifier PROGRESS = Identifier.withDefaultNamespace("boss_bar/green_progress");
    private static final int WHITE = 0xFFFFFFFF, MUTED = 0xFFCCCCCC, OK = 0xFF80E49A, ERROR = 0xFFFF8888;

    private final Screen parent;
    private final List<Pack> packs;
    private final Runnable onReady, onProceed, onDismiss;
    private final boolean manager;
    private final Map<Pack, DialogButton> actions = new EnumMap<>(Pack.class);
    private final Map<Vendor, List<String>> channels = new EnumMap<>(Vendor.class);
    private final Map<Vendor, DialogButton> sources = new EnumMap<>(Vendor.class);
    private final Map<Pack, Status> states = new EnumMap<>(Pack.class);
    private DialogButton browse, paste, folder, back, skip, primary;
    private LibraryLayout box;
    private boolean compactDone;
    private boolean readyNotified, applyWhenReady;
    private int ticks;
    private Component feedback;
    private int feedbackColor;
    private CompletableFuture<Optional<Path>> picking;
    private CompletableFuture<RuntimeLibraries.ImportResult> importing;

    Screen opener() { return parent; }

    static LibraryDownloadScreen forTechnology(Screen parent, Pack pack, Component name, Runnable onReady) {
        return new LibraryDownloadScreen(parent, List.of(pack), text("lib.dialog.titleTech", name), onReady, null, null, false);
    }

    static LibraryDownloadScreen forApply(Screen parent, List<Pack> missing, Runnable onProceed) {
        return new LibraryDownloadScreen(parent, missing, text("lib.dialog.title"), null, onProceed, null, false);
    }

    static LibraryDownloadScreen forPostApply(Screen parent, List<Pack> missing, Runnable onDismiss) {
        return new LibraryDownloadScreen(parent, missing, text("lib.dialog.title"), null, null, onDismiss, false);
    }

    static LibraryDownloadScreen forSelection(Screen parent, List<Pack> missing) {
        return missing.isEmpty() ? forManager(parent)
                : new LibraryDownloadScreen(parent, missing, text("lib.dialog.title"), null, null, null, false);
    }

    static LibraryDownloadScreen forManager(Screen parent) {
        return new LibraryDownloadScreen(parent, List.of(Pack.values()), text("lib.dialog.titleManage"), null, null, null, true);
    }

    private LibraryDownloadScreen(Screen parent, List<Pack> packs, Component title,
                                  Runnable onReady, Runnable onProceed, Runnable onDismiss, boolean manager) {
        super(title);
        this.parent = parent;
        this.packs = List.copyOf(packs);
        for (var vendor : RuntimeLibraries.vendorsFor(this.packs)) {
            channels.put(vendor, RuntimeLibraries.sourceNames(vendor, this.packs));
        }
        this.onReady = onReady;
        this.onProceed = onProceed;
        this.onDismiss = onDismiss;
        this.manager = manager;
    }

    @Override protected void init() {
        if (parent != null && (parent.width != width || parent.height != height)) parent.init(width, height);
        RuntimeLibraries.refreshInstalled(packs);
        actions.clear();
        sources.clear();
        states.clear();
        if (packs.size() > 1) {
            for (var pack : packs) actions.put(pack, button(() -> toggle(pack)));
        }
        for (var vendor : channels.keySet()) {
            sources.put(vendor, button(() -> cycleSource(vendor)));
        }
        browse = local("browse", this::chooseFile);
        paste = local("paste", this::pastePaths);
        folder = local("openFolder", () -> {
            feedback = RuntimeLibraries.openDirectory() ? null : text("lib.dialog.folderFailed");
            feedbackColor = ERROR;
        });
        back = button(this::onClose);
        skip = onProceed == null ? null : button(onProceed);
        primary = button(this::primaryAction);
        update(true);
    }

    private DialogButton button(Runnable callback) {
        return addRenderableWidget(new DialogButton(callback));
    }

    private DialogButton local(String key, Runnable callback) {
        var b = button(callback);
        b.label(text("lib.dialog." + key), hint("lib.dialog." + key));
        return b;
    }

    private int preferred(Vendor vendor) {
        return RuntimeLibraries.sourceIndex(vendor) % channels.get(vendor).size();
    }

    private void cycleSource(Vendor vendor) {
        int count = channels.get(vendor).size();
        RuntimeLibraries.setSourceIndex(vendor, (preferred(vendor) + 1) % count);
        update(true);
    }

    private void chooseFile() {
        if (!canImport()) return;
        feedback = null;
        picking = RuntimeLibraries.pickLocalDllFileAsync(text("lib.dialog.pickerTitle").getString(), "DLL (*.dll)", "");
        update(true);
    }

    private void pastePaths() {
        if (!canImport()) return;
        String clipboard = minecraft.keyboardHandler.getClipboard();
        if (clipboard == null || clipboard.isBlank()) {
            feedback = text("lib.dialog.emptyClipboard");
            feedbackColor = ERROR;
            return;
        }
        startImport(clipboard.lines().toList());
    }

    private void startImport(List<String> paths) {
        if (paths.isEmpty() || !canImport()) return;
        feedback = null;
        // The UI thread only polls for completion. Directory scans and file copies may take seconds.
        importing = CompletableFuture.supplyAsync(() ->
                RuntimeLibraries.importPaths(paths, packs, RuntimeLibraries.directory()),
                task -> Thread.ofVirtual().name("VoxLumen-LibraryImport").start(task));
        update(true);
    }

    private void finishImport() {
        var task = importing;
        importing = null;
        try {
            var result = task.join();
            boolean accepted = result.importedCount() > 0;
            feedbackColor = accepted ? OK : ERROR;
            if (!accepted) feedback = text("lib.dialog.importRejected");
            else if (!result.rejectedFiles().isEmpty()) {
                feedback = text("lib.dialog.partial", result.importedCount(), result.rejectedFiles().size());
            } else {
                feedback = result.importedCount() == 1 ? text("lib.dialog.importedOne")
                        : text("lib.dialog.imported", result.importedCount());
            }
        } catch (RuntimeException failure) {
            Config.LOG.warn("Runtime import failed", failure);
            feedback = text("lib.dialog.importRejected");
            feedbackColor = ERROR;
        }
        RuntimeLibraries.refreshInstalled(packs);
        update(true);
    }

    @Override public void onFilesDrop(List<Path> paths) {
        if (paths != null) startImport(paths.stream().map(Path::toString).toList());
    }

    @Override public boolean keyPressed(KeyEvent event) {
        if (event.isPaste()) {
            pastePaths();
            return true;
        }
        return super.keyPressed(event);
    }

    private boolean allReady() { return packs.stream().allMatch(p -> states.get(p).state() == State.READY); }
    private boolean running() { return packs.stream().anyMatch(p -> states.get(p).state() == State.DOWNLOADING); }
    private boolean localBusy() { return picking != null || importing != null; }
    private boolean canImport() { return !localBusy() && !running() && packs.stream().noneMatch(RuntimeLibraries::downloading); }

    private void toggle(Pack pack) {
        feedback = null;
        applyWhenReady = false;
        var state = states.get(pack).state();
        if (state == State.DOWNLOADING) RuntimeLibraries.cancelDownload(pack);
        else if (!localBusy() && state != State.READY) RuntimeLibraries.startDownload(pack, preferred(pack.vendor));
        update(true);
    }

    private void primaryAction() {
        if (localBusy()) return;
        feedback = null;
        if (allReady()) {
            if (onProceed != null) onProceed.run();
            else onClose();
            return;
        }
        boolean cancel = running();
        applyWhenReady = !cancel && onProceed != null;
        for (var pack : packs) {
            var state = states.get(pack).state();
            if (cancel && state == State.DOWNLOADING) RuntimeLibraries.cancelDownload(pack);
            if (!cancel && state != State.READY) RuntimeLibraries.startDownload(pack, preferred(pack.vendor));
        }
        update(true);
    }

    @Override public void tick() {
        super.tick();
        if (picking != null && picking.isDone()) {
            var task = picking;
            picking = null;
            try {
                task.join().ifPresent(file -> startImport(List.of(file.toString())));
            } catch (CompletionException failure) {
                feedback = text("lib.dialog.pickerFailed");
                feedbackColor = ERROR;
            }
            update(true);
        }
        if (importing != null && importing.isDone()) finishImport();
        if (++ticks % 20 == 0) RuntimeLibraries.refreshInstalled(packs);
        update(false);
        if (minecraft.gui.screen() != this) return;
        if (allReady() && !localBusy()) {
            if (applyWhenReady) {
                applyWhenReady = false;
                onProceed.run();
            } else if (onReady != null && !readyNotified) {
                readyNotified = true;
                onReady.run();
            }
        } else if (!running()) {
            applyWhenReady = false;
        }
    }

    private void update(boolean force) {
        for (var pack : packs) {
            Status next = RuntimeLibraries.snapshot(pack);
            Status prev = states.put(pack, next);
            if (prev == null || next.state() != prev.state() || !next.activeFile().equals(prev.activeFile())
                    || !next.errorDetail().equals(prev.errorDetail())) force = true;
        }
        boolean canImport = canImport();
        if (!force && primary.active == (!localBusy() && (running() || canImport))) {
            if (running() && ticks % 5 == 0) {
                for (var pack : packs) {
                    if (states.get(pack).state() == State.DOWNLOADING) {
                        actions.getOrDefault(pack, primary).help(detail(pack));
                    }
                }
            }
            return;
        }
        boolean ready = allReady(), busy = running();
        boolean toolbar = !busy && (!ready || manager || localBusy());
        compactDone = ready && !manager && onProceed == null && !localBusy();
        box = LibraryLayout.fit(width, height, packs.size(), toolbar, compactDone);
        // When downloads are active the progress and cancel actions take priority.
        // Only vendors still needed for this selection get a source selector.
        List<DialogButton> tools = new ArrayList<>(4);
        for (var entry : sources.entrySet()) {
            var vendor = entry.getKey();
            var names = channels.get(vendor);
            int source = preferred(vendor);
            String key = vendor == Vendor.NVIDIA ? "nvidia" : "amd";
            var b = entry.getValue();
            boolean needed = packs.stream().anyMatch(p -> p.vendor == vendor && states.get(p).state() != State.READY);
            b.setVisible(toolbar && needed);
            b.active = b.isVisible() && !localBusy();
            if (b.isVisible()) tools.add(b);
            b.label(text("lib.dialog.source", vendor.name(), text("lib.channel." + key + "." + source)),
                    hint("lib.source." + key).copy().append(Component.literal("\n" + names.get(source))));
        }
        browse.setVisible(toolbar);
        folder.setVisible(toolbar);
        paste.setVisible(toolbar && tools.isEmpty());
        browse.active = toolbar && canImport;
        folder.active = toolbar;
        paste.active = paste.isVisible() && canImport;
        if (toolbar) {
            tools.add(browse);
            if (paste.isVisible()) tools.add(paste);
            tools.add(folder);
            for (int i = 0; i < tools.size(); i++) {
                tools.get(i).place(box.column(i, tools.size()), box.toolsY(), box.cellWidth(i, tools.size()));
            }
        }

        for (var entry : actions.entrySet()) {
            var pack = entry.getKey();
            var state = states.get(pack).state();
            var b = entry.getValue();
            b.place(box.right() - box.actionWidth(), box.row(packs.indexOf(pack)) + (box.rowHeight() - 20) / 2, box.actionWidth());
            b.setVisible(state != State.READY);
            b.active = !localBusy() && state != State.READY && (state == State.DOWNLOADING || !RuntimeLibraries.downloading(pack));
            String key = switch (state) {
                case READY -> "ready";
                case DOWNLOADING -> "cancel";
                case CANCELLED, ERROR -> "retry";
                case MISSING -> "download";
            };
            b.label(text("lib.dialog.btn." + key), detail(pack));
        }
        back.label(text(busy ? "lib.dialog.background" : "back"), hint(busy ? "lib.dialog.background" : "lib.dialog.back"));
        boolean offerSkip = skip != null && !busy && !ready;
        if (skip != null) {
            skip.setVisible(offerSkip);
            skip.active = offerSkip && !localBusy();
            skip.label(text("lib.dialog.skipApply"), hint("lib.dialog.skipApply"));
        }
        boolean singleDone = ready && onProceed == null && !localBusy();
        back.setVisible(!singleDone);
        back.active = !singleDone;
        boolean error = states.values().stream().anyMatch(s -> s.state() == State.ERROR || s.state() == State.CANCELLED);
        String key = ready ? (onProceed == null ? "done" : "applyReady")
                : busy ? (packs.size() == 1 ? "btn.cancelDownload" : "cancelAll")
                : onProceed != null ? (error ? "retryApply" : "downloadApply")
                : packs.size() > 1 ? "downloadAll" : error ? "btn.retryDownload" : "btn.startDownload";
        Component help = packs.size() == 1 && !ready ? detail(packs.getFirst()) :
                hint(ready ? (onProceed == null ? "lib.dialog.back" : "lib.dialog.applyReady") :
                        busy ? "lib.dialog.cancelAll" : onProceed != null ? "lib.dialog.downloadApply" : "lib.dialog.downloadAll");
        primary.label(text("lib.dialog." + key), help);
        primary.active = !localBusy() && (busy || canImport);
        int n = offerSkip ? 3 : 2;
        back.place(busy ? box.column(1, n) : box.left(), box.footerY(), box.cellWidth(0, n));
        if (offerSkip) skip.place(box.column(1, n), box.footerY(), box.cellWidth(1, n));
        int w = box.cellWidth(n - 1, n);
        primary.place(singleDone ? box.x() + (box.width() - w) / 2 : busy ? box.left() : box.right() - w, box.footerY(), w);
    }

    private Component detail(Pack pack) {
        var tip = hint(pack.key()).copy().append(Component.literal("\n" + RuntimeLibraries.fileList(pack)));
        var state = states.get(pack);
        if (!state.errorDetail().isBlank()) tip.append(Component.literal("\n" + state.errorDetail()).copy().withColor(ERROR));
        if (state.state() == State.DOWNLOADING) {
            tip.append(Component.literal("\n" + state.activeFile() + "  " + describe(state)));
        } else if (packs.size() == 1 && onProceed != null) {
            tip.append(Component.literal("\n")).append(hint("lib.dialog.downloadApply"));
        }
        return tip;
    }

    @Override public void removed() {
        applyWhenReady = false;
        picking = null;
    }

    @Override public void onClose() {
        applyWhenReady = false;
        if (onDismiss != null) onDismiss.run();
        minecraft.gui.setScreen(parent);
    }

    @Override public void extractBackground(GuiGraphicsExtractor g) {
        if (parent == null) {
            super.extractBackground(g);
        } else {
            extractBackgroundScreen(g, parent);
            g.nextStratum();
            extractTransparentBackground(g);
        }
        g.nextStratum();
    }

    @Override public void extractRenderState(GuiGraphicsExtractor g) {
        g.pose().pushMatrix();
        try {
            g.pose().scale(box.scale());
            drawDialog(g);
            g.nextStratum();
        } finally {
            g.pose().popMatrix();
        }
        super.extractRenderState(g);
    }

    private void drawDialog(GuiGraphicsExtractor g) {
        int center = box.x() + box.width() / 2, top = box.y() + box.padding();
        int inner = box.inner();
        boolean ready = allReady();
        Component headingText = !manager && ready ? text("lib.dialog.allReady") : title;
        if (compactDone && feedback != null && feedbackColor == OK) headingText = feedback;
        String heading = headingText.getString();
        g.blitSprite(GuiPipeline.TEXTURED, BACKGROUND, box.x(), box.y(), box.width(), box.height());
        g.centeredText(font, Component.literal(fit(heading, inner)).withStyle(ChatFormatting.BOLD), center, top + 2, WHITE);

        for (int i = 0; i < packs.size(); i++) drawRow(g, packs.get(i), box.row(i));
        if (compactDone) return;
        Component notice = feedback == null ? text("lib.dialog.dropHint") : feedback;
        int color = feedback == null ? MUTED : feedbackColor;
        if (localBusy() || running()) {
            notice = text(picking != null ? "lib.dialog.selecting" : importing != null ? "lib.dialog.importing"
                    : applyWhenReady ? "lib.dialog.waitApply" : "lib.dialog.wait");
            color = MUTED;
        } else if (ready && !manager) {
            notice = text("lib.dialog.confirm");
            color = OK;
        } else if (feedback == null && states.values().stream().anyMatch(s -> s.state() == State.ERROR)) {
            notice = text("lib.dialog.failure");
            color = ERROR;
        }
        g.centeredText(font, Component.literal(fit(notice.getString(), inner)), center, box.noticeY(), color);
    }

    private void drawRow(GuiGraphicsExtractor g, Pack pack, int y) {
        var status = states.get(pack);
        boolean hasAction = !actions.isEmpty() && status.state() != State.READY;
        int left = box.left(), right = box.right() - (hasAction ? box.actionWidth() + 6 : 0);
        String name = text(pack.key()).getString();
        String state = hasAction && status.state() == State.MISSING ? "" : describe(status);
        int center = y + box.rowHeight() / 2;
        boolean downloading = status.state() == State.DOWNLOADING;
        int color = switch (status.state()) {
            case READY -> OK;
            case ERROR -> ERROR;
            case DOWNLOADING -> WHITE;
            case CANCELLED -> 0xFFFFDD77;
            default -> MUTED;
        };
        int middle = center - (downloading ? 3 : 0);
        int limit = (right - left) / 2;
        if (downloading && status.totalBytes() > 0 && font.width(state) + font.width(name) + 8 > right - left) {
            state = Math.round(status.progress() * 100) + "%";
        }
        state = fit(state, right - left - Math.min(font.width(name) + 8, limit));
        int statusWidth = font.width(state);
        g.text(font, fit(name, right - left - statusWidth - 8), left, middle - 4, WHITE);
        g.text(font, state, right - statusWidth, middle - 4, color);
        if (downloading) {
            int w = right - left, barY = middle + 6;
            boolean known = status.totalBytes() > 0;
            int amount = known ? Math.round(status.progress() * w) : w / 4;
            int start = known ? 0 : (int) ((System.nanoTime() / 10_000_000L) % (w - amount));
            g.blitSprite(GuiPipeline.TEXTURED, BAR, left, barY, w, 5);
            if (amount > 0) {
                g.enableScissor(left + start, barY, left + start + amount, barY + 5);
                g.blitSprite(GuiPipeline.TEXTURED, PROGRESS, left, barY, w, 5);
                g.disableScissor();
            }
        }
    }

    private String describe(Status s) {
        return switch (s.state()) {
            case READY -> text("lib.state.ready").getString();
            case MISSING -> text("lib.dialog.status.missingShort").getString();
            case CANCELLED -> text("lib.dialog.status.cancelledShort").getString();
            case ERROR -> text("lib.dialog.status.errorShort").getString();
            case DOWNLOADING -> s.totalBytes() > 0 ? text("lib.dialog.status.progress",
                    Math.round(s.progress() * 100), RuntimeLibraries.formatBytes(s.downloadedBytes()),
                    RuntimeLibraries.formatBytes(s.totalBytes())).getString()
                    : s.downloadedBytes() > 0 ? RuntimeLibraries.formatBytes(s.downloadedBytes())
                    : text("lib.dialog.status.connecting").getString();
        };
    }

    private String fit(String value, int width) {
        if (font.width(value) <= width) return value;
        return font.plainSubstrByWidth(value, Math.max(0, width - font.width("…"))) + "…";
    }

    private final class DialogButton extends Button.Plain {
        // Hyperion uses the same description for its own tooltips.
        private Component description;

        DialogButton(Runnable action) {
            super(0, 0, 1, 1, Component.empty(), button -> action.run(), DEFAULT_NARRATION);
        }

        void place(int x, int y, int w) {
            setRectangle(box.px(x + w) - box.px(x), box.px(y + LibraryLayout.BUTTON) - box.px(y), box.px(x), box.px(y));
        }

        void label(Component message, Component description) {
            setMessage(message);
            help(description);
        }

        void help(Component value) {
            description = value;
            setTooltip(Tooltip.create(value));
        }
    }
}
