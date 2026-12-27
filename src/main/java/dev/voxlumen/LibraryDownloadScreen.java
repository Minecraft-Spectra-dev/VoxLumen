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

import static dev.voxlumen.SettingsScreen.hint;
import static dev.voxlumen.SettingsScreen.text;

/** A resource operation, separate from the two-level settings draft. */
final class LibraryDownloadScreen extends Screen {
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
    private HyperionSkin skin;
    private DialogButton requestedTip, currentTip;
    private long tipSince;
    private boolean compactDone;
    private boolean themed, readyNotified, applyWhenReady;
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
        themed = !(parent instanceof SettingsScreen) && HyperionSkin.available();
        RuntimeLibraries.refreshInstalled(packs);
        requestedTip = currentTip = null;
        actions.clear();
        sources.clear();
        states.clear();
        if (packs.size() > 1) {
            for (var pack : packs) actions.put(pack, button(() -> toggle(pack), false));
        }
        for (var vendor : channels.keySet()) {
            sources.put(vendor, button(() -> cycleSource(vendor), false));
        }
        browse = local("browse", this::chooseFile);
        paste = local("paste", this::pastePaths);
        folder = local("openFolder", () -> {
            feedback = RuntimeLibraries.openDirectory() ? null : text("lib.dialog.folderFailed");
            feedbackColor = ERROR;
        });
        back = button(this::onClose, false);
        skip = onProceed == null ? null : button(onProceed, false);
        primary = button(this::primaryAction, true);
        update(true);
    }

    private DialogButton button(Runnable callback, boolean prominent) {
        return addRenderableWidget(new DialogButton(callback, prominent));
    }

    private DialogButton local(String key, Runnable callback) {
        var b = button(callback, false);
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
        if (themed && !HyperionSkin.available()) {
            rebuildWidgets();
            return;
        }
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
        box = LibraryLayout.fit(width, height, packs.size(), minecraft.getWindow().getGuiScale(), themed, toolbar, compactDone);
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
        back.prominent = busy;
        primary.prominent = !busy;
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
        skin = themed ? HyperionSkin.start(g, font) : null;
        if (themed && skin == null) return; // rebuild at native scale on the next tick
        g.pose().pushMatrix();
        try {
            g.pose().scale(box.scale());
            drawDialog(g);
            g.nextStratum();
            if (skin != null) {
                requestedTip = null;
                super.extractRenderState(g);
                if (currentTip != requestedTip) {
                    currentTip = requestedTip;
                    tipSince = System.nanoTime();
                }
                if (currentTip != null && (currentTip.isFocused() || System.nanoTime() - tipSince >= 350_000_000L)) {
                    skin.finish();
                    g.nextStratum();
                    currentTip.drawHelp();
                }
            }
        } catch (RuntimeException | LinkageError error) {
            if (skin == null) throw error;
            HyperionSkin.disable(error);
        } finally {
            g.pose().popMatrix();
            if (skin != null) {
                try { skin.finish(); }
                catch (RuntimeException | LinkageError failure) { HyperionSkin.disable(failure); }
                skin = null;
            }
        }
        if (!themed) super.extractRenderState(g);
    }

    private void drawDialog(GuiGraphicsExtractor g) {
        int center = box.x() + box.width() / 2, top = box.y() + box.padding();
        int left = box.left(), inner = box.inner();
        boolean ready = allReady();
        Component headingText = !manager && ready ? text("lib.dialog.allReady") : title;
        if (compactDone && feedback != null && feedbackColor == OK) headingText = feedback;
        String heading = headingText.getString();
        if (skin != null) {
            skin.shell(box.x(), box.y(), box.width(), box.height());
            skin.slice("tile", left, top - 3, 20, 20, skin.accent, .14f);
            skin.icon("voxlumen", left + 10, top + 7, 18, WHITE);
            boolean count = packs.size() > 1 && (!ready || manager);
            skin.text(heading, left + 26, top + 7, 12f, true, WHITE, inner - (count ? 100 : 26));
            if (count) {
                long installed = states.values().stream().filter(s -> s.state() == State.READY).count();
                skin.centered(text("lib.dialog.count", installed, packs.size()).getString(), box.right() - 36, top + 7,
                        9f, true, skin.light, 72);
            }
            skin.line(left, box.rowsY() - 3, inner);
        } else {
            g.blitSprite(GuiPipeline.TEXTURED, BACKGROUND, box.x(), box.y(), box.width(), box.height());
            g.centeredText(font, Component.literal(fit(heading, inner)).withStyle(ChatFormatting.BOLD), center, top + 2, WHITE);
        }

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
        if (skin != null) {
            skin.centered(notice.getString(), center, box.noticeY() + 4, 8.5f, false, color, inner);
        } else {
            g.centeredText(font, Component.literal(fit(notice.getString(), inner)), center, box.noticeY(), color);
        }
    }

    private void drawRow(GuiGraphicsExtractor g, Pack pack, int y) {
        var status = states.get(pack);
        boolean downloading = status.state() == State.DOWNLOADING;
        int color = switch (status.state()) {
            case READY -> OK;
            case ERROR -> ERROR;
            case DOWNLOADING -> skin == null ? WHITE : skin.light;
            case CANCELLED -> 0xFFFFDD77;
            default -> MUTED;
        };
        boolean hasAction = !actions.isEmpty() && status.state() != State.READY;
        int left = box.left(), right = box.right() - (hasAction ? box.actionWidth() + 6 : 0);
        int offset = downloading ? 3 : 0;
        int middle = y + box.rowHeight() / 2 - offset;
        String name = text(pack.key()).getString();
        String state = hasAction && status.state() == State.MISSING ? "" : describe(status);
        int limit = (right - left) / 2;
        if (skin != null) {
            int space = state.isBlank() ? 0 : downloading ? limit : Math.min(limit, 68);
            skin.text(name, left + 2, middle, 10f, true, HyperionSkin.TEXT, right - left - space - 6);
            if (space > 0) skin.centered(state, right - space / 2f, middle, 9f, false, color, space);
        } else {
            if (downloading && status.totalBytes() > 0 && font.width(state) + font.width(name) + 8 > right - left) {
                state = Math.round(status.progress() * 100) + "%";
            }
            state = fit(state, right - left - Math.min(font.width(name) + 8, limit));
            int statusWidth = font.width(state);
            g.text(font, fit(name, right - left - statusWidth - 8), left, middle - 4, WHITE);
            g.text(font, state, right - statusWidth, middle - 4, color);
        }
        if (downloading) {
            int w = right - left, barY = middle + 6;
            boolean known = status.totalBytes() > 0;
            int amount = known ? Math.round(status.progress() * w) : w / 4;
            int start = known ? 0 : (int) ((System.nanoTime() / 10_000_000L) % (w - amount));
            if (skin != null) {
                skin.rail(left, barY, w, 2.5f, WHITE, .18f);
                skin.rail(left + start, barY, amount, 2.5f, skin.accent, 1f);
            } else {
                g.blitSprite(GuiPipeline.TEXTURED, BAR, left, barY, w, 5);
                if (amount > 0) {
                    g.enableScissor(left + start, barY, left + start + amount, barY + 5);
                    g.blitSprite(GuiPipeline.TEXTURED, PROGRESS, left, barY, w, 5);
                    g.disableScissor();
                }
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
        private Component description;
        private HyperionSkin.Help measured;
        private boolean prominent;
        private float hot;
        private long lastFrame;

        DialogButton(Runnable action, boolean prominent) {
            super(0, 0, 1, 1, Component.empty(), button -> action.run(), DEFAULT_NARRATION);
            this.prominent = prominent;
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
            measured = null;
            setTooltip(Tooltip.create(value)); // Keep vanilla narration in both themes.
        }

        @Override protected void extractTooltipForNextRenderPass(GuiGraphicsExtractor g) {
            if (skin == null) super.extractTooltipForNextRenderPass(g);
            else if (isHighlighted() && description != null) requestedTip = this;
        }

        void drawHelp() {
            if (measured == null) measured = skin.measure(description.getString());
            float scale = box.scale();
            skin.tooltip(measured, (getX() + getWidth() * .5f) / scale, getY() / scale,
                    (getY() + getHeight()) / scale, LibraryDownloadScreen.this.width / scale,
                    LibraryDownloadScreen.this.height / scale);
        }

        @Override protected void extractContents(GuiGraphicsExtractor g) {
            if (skin == null) {
                super.extractContents(g);
                return;
            }
            long now = System.nanoTime();
            float hover = isHighlighted() && active ? 1f : 0f;
            hot = !skin.motion || lastFrame == 0 ? hover :
                    hover + (hot - hover) * (float) Math.exp((lastFrame - now) * 2.2e-8);
            lastFrame = now;
            float scale = box.scale();
            skin.button(getX() / scale, getY() / scale, getWidth() / scale, getHeight() / scale,
                    getMessage().getString(), prominent, active, hot, isFocused());
        }
    }
}
