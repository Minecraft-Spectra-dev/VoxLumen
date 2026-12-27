package dev.voxlumen;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

import java.nio.file.Path;
import java.util.*;

/**
 * SR-inspired modal download dialog for missing vendor runtime libraries.
 * Supports:
 * - Single-tech immediate popup (choose download channel, start download, or pick/enter a local DLL or folder path)
 * - Multi-pack popup (used by Apply safety-net and the Runtime Library Manager)
 * - Drag-and-drop DLL import and automatic activation once all required libraries are ready.
 */
final class LibraryDownloadScreen extends Screen {
    private record RowLayout(RuntimeLibraries.Pack pack, int x, int y, int w, int h) {}

    private final Screen parent;
    private final List<RuntimeLibraries.Pack> packs;
    private final Component headerTitle;
    private final Runnable onReady;
    private final Runnable onProceed;
    private final Runnable onDismiss;
    private final boolean managerMode;

    private final EnumMap<RuntimeLibraries.Pack, Button> actionButtons = new EnumMap<>(RuntimeLibraries.Pack.class);
    private final List<RowLayout> rows = new ArrayList<>();
    private EditBox localPathBox;
    private Button browseButton;
    private Button importButton;
    private Button primaryActionButton;
    private Button proceedButton;
    private Button closeButton;

    private String savedPathInput = "";
    private Component feedback;
    private int feedbackColor = 0xFF86EFAC;
    private boolean readyNotified;
    private int panelX, panelY, panelW, panelH, descY, headerBottomY;
    private int onlineLabelY, dividerY, localLabelY, feedbackY;
    private int tickCounter;

    /** Immediate popup when selecting a specific technology whose library is missing. */
    static LibraryDownloadScreen forTechnology(Screen parent, RuntimeLibraries.Pack pack,
                                               Component techName, Runnable onReady) {
        return new LibraryDownloadScreen(parent, List.of(pack),
                SettingsScreen.text("lib.dialog.titleTech", techName), onReady, null, null, false);
    }

    /** Safety-net popup when clicking Apply in native SettingsScreen while libraries are missing. */
    static LibraryDownloadScreen forApply(Screen parent, List<RuntimeLibraries.Pack> missing, Runnable onProceed) {
        Component title = missing.size() == 1
                ? SettingsScreen.text("lib.dialog.titleTech", SettingsScreen.text(missing.getFirst().key()))
                : SettingsScreen.text("lib.dialog.title");
        return new LibraryDownloadScreen(parent, missing, title, null, onProceed, null, false);
    }

    /** Post-apply popup triggered when an external settings UI (e.g. Hyperion) saves a config with missing libraries. */
    static LibraryDownloadScreen forPostApply(Screen parent, List<RuntimeLibraries.Pack> missing, Runnable onDismiss) {
        Component title = missing.size() == 1
                ? SettingsScreen.text("lib.dialog.titleTech", SettingsScreen.text(missing.getFirst().key()))
                : SettingsScreen.text("lib.dialog.title");
        return new LibraryDownloadScreen(parent, missing, title, null, null, onDismiss, false);
    }

    /** Full runtime library manager modal. */
    static LibraryDownloadScreen forManager(Screen parent) {
        return new LibraryDownloadScreen(parent, List.of(RuntimeLibraries.Pack.values()),
                SettingsScreen.text("lib.dialog.titleManage"), null, null, null, true);
    }

    private LibraryDownloadScreen(Screen parent, List<RuntimeLibraries.Pack> packs, Component title,
                                  Runnable onReady, Runnable onProceed, Runnable onDismiss, boolean managerMode) {
        super(title);
        this.parent = parent;
        this.packs = List.copyOf(packs);
        this.headerTitle = title;
        this.onReady = onReady;
        this.onProceed = onProceed;
        this.onDismiss = onDismiss;
        this.managerMode = managerMode;
    }

    private boolean isSingleMode() {
        return packs.size() == 1 && !managerMode;
    }

    @Override
    protected void init() {
        if (localPathBox != null) savedPathInput = localPathBox.getValue();
        actionButtons.clear();
        rows.clear();
        primaryActionButton = null;
        proceedButton = null;
        closeButton = null;
        RuntimeLibraries.refreshInstalled(packs);

        if (isSingleMode()) {
            initSingleMode();
        } else {
            initMultiMode();
        }
        refreshState();
    }

    private void initSingleMode() {
        RuntimeLibraries.Pack pack = packs.getFirst();
        boolean compact = height > 0 && height < 290;
        panelW = Math.min(430, Math.max(310, width - 24));
        int innerW = panelW - 28;
        int headerH = compact ? 36 : 42;
        int cardH = compact ? 38 : 44;
        int onlineH = compact ? 32 : 36;
        int dividerH = compact ? 10 : 14;
        int localH = compact ? 44 : 48;
        int footerH = compact ? 26 : 30;
        int gap = compact ? 5 : 8;
        int desiredH = headerH + gap + cardH + gap + onlineH + dividerH + localH + gap + footerH + 6;
        panelH = Math.min(desiredH, Math.max(210, height - 12));
        panelX = (width - panelW) / 2;
        panelY = Math.max(6, (height - panelH) / 2);

        int innerX = panelX + 14;
        descY = panelY + (compact ? 22 : 26);
        headerBottomY = panelY + headerH;
        int y = headerBottomY + gap;

        // File & progress card (full inner width, no cramped button inside)
        rows.add(new RowLayout(pack, innerX, y, innerW, cardH));
        y += cardH + gap;

        // Section 1: Online download channel selector + Start Download button side-by-side
        onlineLabelY = y;
        y += compact ? 11 : 13;
        int dlBtnW = Math.max(96, innerW * 32 / 100);
        int channelW = innerW - dlBtnW - 6;
        addVendorSourceButton(pack.vendor, innerX, y, channelW, true);
        primaryActionButton = addRenderableWidget(Button.builder(singleDownloadLabel(pack), b -> onPackAction(pack))
                .bounds(innerX + channelW + 6, y, dlBtnW, 20)
                .tooltip(packTooltip(pack))
                .build());
        actionButtons.put(pack, primaryActionButton);
        y += 20;

        // Divider with "OR"
        dividerY = y + dividerH / 2;
        y += dividerH;

        // Section 2: Optional local path EditBox + Browse + Import
        localLabelY = y;
        y += compact ? 11 : 13;
        addLocalPathRow(innerX, y, innerW);
        feedbackY = y + 23;

        // Footer: Open Folder on left, Action / Close on right
        int footerY = panelY + panelH - (compact ? 25 : 28);
        int folderW = 104;
        addRenderableWidget(Button.builder(SettingsScreen.text("lib.dialog.openFolder"), b -> RuntimeLibraries.openDirectory())
                .bounds(innerX, footerY, folderW, 20)
                .tooltip(Tooltip.create(SettingsScreen.hint("lib.openFolder")))
                .build());

        if (onProceed != null) {
            int backW = 72;
            int procW = innerW - folderW - backW - 12;
            proceedButton = addRenderableWidget(Button.builder(proceedLabel(), b -> onProceed.run())
                    .bounds(innerX + folderW + 6, footerY, procW, 20)
                    .build());
            closeButton = addRenderableWidget(Button.builder(SettingsScreen.text("back"), b -> onClose())
                    .bounds(innerX + innerW - backW, footerY, backW, 20)
                    .build());
        } else {
            int doneW = 110;
            closeButton = addRenderableWidget(Button.builder(closeLabel(), b -> onClose())
                    .bounds(innerX + innerW - doneW, footerY, doneW, 20)
                    .build());
        }
    }

    private void initMultiMode() {
        var vendors = RuntimeLibraries.vendorsFor(packs);
        boolean compact = height > 0 && height < 340;
        panelW = Math.min(440, Math.max(320, width - 24));
        int innerW = panelW - 28;
        int headerH = compact ? 34 : 40;
        int sourceH = vendors.isEmpty() ? 0 : 22;
        int rowH = packs.size() <= 2 ? (compact ? 36 : 40) : (compact ? 28 : 31);
        int rowGap = packs.size() <= 2 ? 6 : 4;
        int rowsH = packs.size() * rowH + Math.max(0, packs.size() - 1) * rowGap;
        int localH = compact ? 42 : 46;
        int footerH = compact ? 26 : 30;
        int gap = compact ? 5 : 7;
        int desiredH = headerH + gap + sourceH + (sourceH > 0 ? gap : 0) + rowsH + gap + localH + gap + footerH + 4;
        panelH = Math.min(desiredH, Math.max(220, height - 12));
        panelX = (width - panelW) / 2;
        panelY = Math.max(6, (height - panelH) / 2);

        int innerX = panelX + 14;
        descY = panelY + (compact ? 21 : 25);
        headerBottomY = panelY + headerH;
        onlineLabelY = -1;
        dividerY = -1;
        int y = headerBottomY + gap;

        if (!vendors.isEmpty()) {
            if (vendors.size() == 1) {
                addVendorSourceButton(vendors.getFirst(), innerX, y, innerW, false);
            } else {
                int half = (innerW - 6) / 2;
                addVendorSourceButton(vendors.get(0), innerX, y, half, false);
                addVendorSourceButton(vendors.get(1), innerX + half + 6, y, innerW - half - 6, false);
            }
            y += sourceH + gap;
        }

        int actionW = 76;
        for (var pack : packs) {
            rows.add(new RowLayout(pack, innerX, y, innerW, rowH));
            var btn = Button.builder(multiPackActionLabel(pack), b -> onPackAction(pack))
                    .bounds(innerX + innerW - actionW - 4, y + (rowH - 20) / 2, actionW, 20)
                    .tooltip(packTooltip(pack))
                    .build();
            actionButtons.put(pack, btn);
            addRenderableWidget(btn);
            y += rowH + rowGap;
        }

        y += gap - rowGap;
        localLabelY = y;
        y += compact ? 11 : 12;
        addLocalPathRow(innerX, y, innerW);
        feedbackY = y + 23;

        int footerY = panelY + panelH - (compact ? 25 : 28);
        int g = 5;
        if (onProceed != null) {
            int dlW = 92;
            int backW = 64;
            int folderW = 90;
            int procW = innerW - dlW - backW - folderW - g * 3;
            addRenderableWidget(Button.builder(SettingsScreen.text("lib.dialog.openFolder"), b -> RuntimeLibraries.openDirectory())
                    .bounds(innerX, footerY, folderW, 20)
                    .tooltip(Tooltip.create(SettingsScreen.hint("lib.openFolder")))
                    .build());
            primaryActionButton = addRenderableWidget(Button.builder(downloadAllLabel(), b -> onDownloadAllClick())
                    .bounds(innerX + folderW + g, footerY, dlW, 20)
                    .build());
            proceedButton = addRenderableWidget(Button.builder(proceedLabel(), b -> onProceed.run())
                    .bounds(innerX + folderW + g + dlW + g, footerY, procW, 20)
                    .build());
            closeButton = addRenderableWidget(Button.builder(SettingsScreen.text("back"), b -> onClose())
                    .bounds(innerX + innerW - backW, footerY, backW, 20)
                    .build());
        } else {
            int folderW = 104;
            int dlW = 110;
            int doneW = innerW - folderW - dlW - g * 2;
            addRenderableWidget(Button.builder(SettingsScreen.text("lib.dialog.openFolder"), b -> RuntimeLibraries.openDirectory())
                    .bounds(innerX, footerY, folderW, 20)
                    .tooltip(Tooltip.create(SettingsScreen.hint("lib.openFolder")))
                    .build());
            primaryActionButton = addRenderableWidget(Button.builder(downloadAllLabel(), b -> onDownloadAllClick())
                    .bounds(innerX + folderW + g, footerY, dlW, 20)
                    .build());
            closeButton = addRenderableWidget(Button.builder(closeLabel(), b -> onClose())
                    .bounds(innerX + folderW + g + dlW + g, footerY, doneW, 20)
                    .build());
        }
    }

    private void addVendorSourceButton(RuntimeLibraries.Vendor vendor, int x, int y, int w, boolean shortLabel) {
        var names = RuntimeLibraries.sourceNames(vendor);
        Integer[] indices = new Integer[names.size()];
        for (int i = 0; i < indices.length; i++) indices[i] = i;
        String hintKey = vendor == RuntimeLibraries.Vendor.NVIDIA ? "lib.source.nvidia" : "lib.source.amd";
        Component label = shortLabel
                ? SettingsScreen.text("lib.dialog.channel")
                : SettingsScreen.text(vendor == RuntimeLibraries.Vendor.NVIDIA ? "lib.dialog.channelNv" : "lib.dialog.channelAmd");
        addRenderableWidget(CycleButton.<Integer>builder(
                    i -> Component.literal(names.get(i)),
                    RuntimeLibraries.sourceIndex(vendor))
                .withValues(indices)
                .withTooltip(v -> Tooltip.create(SettingsScreen.hint(hintKey)))
                .create(x, y, w, 20, label, (b, v) -> {
                    RuntimeLibraries.setSourceIndex(vendor, v);
                    refreshState();
                }));
    }

    private void addLocalPathRow(int x, int y, int w) {
        int browseW = 64;
        int importW = 58;
        int boxW = Math.max(100, w - browseW - importW - 8);
        localPathBox = new EditBox(font, x, y, boxW, 20, SettingsScreen.text("lib.dialog.localPath"));
        localPathBox.setMaxLength(512);
        localPathBox.setValue(savedPathInput);
        localPathBox.setHint(SettingsScreen.text("lib.dialog.localPlaceholder"));
        localPathBox.setTooltip(Tooltip.create(SettingsScreen.hint("lib.dialog.localPath")));
        addRenderableWidget(localPathBox);

        browseButton = addRenderableWidget(Button.builder(SettingsScreen.text("lib.dialog.browse"), b -> onBrowseClick())
                .bounds(x + boxW + 4, y, browseW, 20)
                .tooltip(Tooltip.create(SettingsScreen.hint("lib.dialog.browse")))
                .build());
        importButton = addRenderableWidget(Button.builder(SettingsScreen.text("lib.dialog.import"), b -> onImportPathClick())
                .bounds(x + boxW + 4 + browseW + 4, y, importW, 20)
                .tooltip(Tooltip.create(SettingsScreen.hint("lib.dialog.import")))
                .build());
    }

    private void onBrowseClick() {
        String title = SettingsScreen.text("lib.dialog.pickerTitle").getString();
        String filter = packs.size() == 1 ? RuntimeLibraries.fileList(packs.getFirst()) + " (*.dll)" : "DLL (*.dll)";
        String current = localPathBox != null ? localPathBox.getValue() : "";
        RuntimeLibraries.pickLocalDllFileAsync(title, filter, current).thenAccept(opt -> {
            if (opt.isPresent()) {
                String picked = opt.get().toAbsolutePath().toString();
                minecraft.execute(() -> {
                    savedPathInput = picked;
                    if (localPathBox != null) localPathBox.setValue(picked);
                    applyImportResult(RuntimeLibraries.importFromPath(picked, packs));
                });
            }
        });
    }

    private void onImportPathClick() {
        String raw = localPathBox != null ? localPathBox.getValue() : savedPathInput;
        if (raw == null || raw.isBlank()) {
            feedback = SettingsScreen.text("lib.dialog.localEmpty");
            feedbackColor = 0xFFFDE047;
            return;
        }
        applyImportResult(RuntimeLibraries.importFromPath(raw, packs));
    }

    private void applyImportResult(RuntimeLibraries.ImportResult result) {
        if (result.importedCount() > 0) {
            feedback = SettingsScreen.text("lib.dialog.imported",
                    result.importedCount(), String.join(", ", result.importedFiles()));
            feedbackColor = 0xFF86EFAC;
        } else {
            String detail = result.rejectedFiles().isEmpty() ? "" : String.join(", ", result.rejectedFiles());
            feedback = SettingsScreen.text("lib.dialog.importRejected", detail);
            feedbackColor = 0xFFFCA5A5;
        }
        refreshState();
    }

    private boolean allReady() {
        for (var pack : packs) {
            if (RuntimeLibraries.status(pack).state() != RuntimeLibraries.State.READY) return false;
        }
        return true;
    }

    private boolean anyDownloading() {
        for (var pack : packs) {
            if (RuntimeLibraries.status(pack).state() == RuntimeLibraries.State.DOWNLOADING) return true;
        }
        return false;
    }

    private Component singleDownloadLabel(RuntimeLibraries.Pack pack) {
        return switch (RuntimeLibraries.status(pack).state()) {
            case READY -> SettingsScreen.text("lib.dialog.btn.ready").copy().withColor(0xFF86EFAC);
            case DOWNLOADING -> SettingsScreen.text("lib.dialog.btn.cancelDownload");
            case ERROR, CANCELLED -> SettingsScreen.text("lib.dialog.btn.retryDownload");
            case MISSING -> SettingsScreen.text("lib.dialog.btn.startDownload");
        };
    }

    private Component multiPackActionLabel(RuntimeLibraries.Pack pack) {
        return switch (RuntimeLibraries.status(pack).state()) {
            case READY -> SettingsScreen.text("lib.dialog.btn.ready");
            case DOWNLOADING -> SettingsScreen.text("lib.dialog.btn.cancel");
            case ERROR, CANCELLED -> SettingsScreen.text("lib.dialog.btn.retry");
            case MISSING -> SettingsScreen.text("lib.dialog.btn.download");
        };
    }

    private Tooltip packTooltip(RuntimeLibraries.Pack pack) {
        var tip = SettingsScreen.hint(pack.key()).copy()
                .append(Component.literal("\n" + RuntimeLibraries.fileList(pack)))
                .append(Component.literal("\n"))
                .append(SettingsScreen.text("lib.source.current", RuntimeLibraries.selectedSourceName(pack.vendor)));
        var st = RuntimeLibraries.status(pack);
        if (st.state() == RuntimeLibraries.State.ERROR && !st.errorDetail().isBlank()) {
            tip.append(Component.literal("\n" + st.errorDetail()));
        }
        return Tooltip.create(tip);
    }

    private Component downloadAllLabel() {
        if (anyDownloading()) return SettingsScreen.text("lib.dialog.cancelAll");
        if (allReady()) return SettingsScreen.text("lib.dialog.allReady");
        return SettingsScreen.text("lib.dialog.downloadAll");
    }

    private Component proceedLabel() {
        if (allReady()) return SettingsScreen.text("lib.dialog.applyReady").copy().withColor(0xFF86EFAC);
        return SettingsScreen.text("lib.dialog.skipApply");
    }

    private Component closeLabel() {
        if (managerMode) return SettingsScreen.text("lib.dialog.done");
        return allReady()
                ? SettingsScreen.text("lib.dialog.enableDone").copy().withColor(0xFF86EFAC)
                : SettingsScreen.text("cancel");
    }

    private void onPackAction(RuntimeLibraries.Pack pack) {
        var state = RuntimeLibraries.status(pack).state();
        if (state == RuntimeLibraries.State.DOWNLOADING) {
            RuntimeLibraries.cancelDownload(pack);
        } else if (state != RuntimeLibraries.State.READY) {
            RuntimeLibraries.startDownload(pack);
        }
        refreshState();
    }

    private void onDownloadAllClick() {
        if (anyDownloading()) {
            for (var pack : packs) {
                if (RuntimeLibraries.status(pack).state() == RuntimeLibraries.State.DOWNLOADING) {
                    RuntimeLibraries.cancelDownload(pack);
                }
            }
        } else {
            for (var pack : packs) {
                if (RuntimeLibraries.status(pack).state() != RuntimeLibraries.State.READY) {
                    RuntimeLibraries.startDownload(pack);
                }
            }
        }
        refreshState();
    }

    private void refreshState() {
        boolean ready = allReady();
        if (ready && !readyNotified && onReady != null) {
            readyNotified = true;
            onReady.run();
        }
        if (isSingleMode()) {
            RuntimeLibraries.Pack pack = packs.getFirst();
            if (primaryActionButton != null) {
                primaryActionButton.setMessage(singleDownloadLabel(pack));
                primaryActionButton.setTooltip(packTooltip(pack));
                primaryActionButton.active = RuntimeLibraries.status(pack).state() != RuntimeLibraries.State.READY;
            }
        } else {
            for (var entry : actionButtons.entrySet()) {
                var pack = entry.getKey();
                var btn = entry.getValue();
                btn.setMessage(multiPackActionLabel(pack));
                btn.setTooltip(packTooltip(pack));
                btn.active = RuntimeLibraries.status(pack).state() != RuntimeLibraries.State.READY;
            }
            if (primaryActionButton != null) {
                primaryActionButton.setMessage(downloadAllLabel());
                primaryActionButton.active = anyDownloading() || !ready;
                primaryActionButton.setTooltip(Tooltip.create(SettingsScreen.hint(
                        anyDownloading() ? "lib.dialog.cancelAll" : "lib.dialog.downloadAll")));
            }
        }
        if (proceedButton != null) {
            proceedButton.setMessage(proceedLabel());
            proceedButton.setTooltip(Tooltip.create(SettingsScreen.hint(
                    ready ? "lib.dialog.applyReady" : "lib.dialog.skipApply")));
        }
        if (closeButton != null && onProceed == null) {
            closeButton.setMessage(closeLabel());
        }
    }

    @Override
    public void tick() {
        super.tick();
        if (++tickCounter % 20 == 0) {
            RuntimeLibraries.refreshInstalled(packs);
        }
        refreshState();
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (localPathBox != null && localPathBox.isFocused() && (event.key() == 257 || event.key() == 335)) {
            onImportPathClick();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public void onFilesDrop(List<Path> paths) {
        if (paths != null && !paths.isEmpty() && localPathBox != null) {
            String first = paths.getFirst().toAbsolutePath().toString();
            savedPathInput = first;
            localPathBox.setValue(first);
        }
        applyImportResult(RuntimeLibraries.importFiles(paths));
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor g) {
        super.extractBackground(g);
        g.fill(0, 0, width, height, 0x80000000);
        // Subtle drop shadow
        g.fill(panelX + 4, panelY + 5, panelX + panelW + 4, panelY + panelH + 5, 0x66000000);
        // Main dialog card
        g.fill(panelX, panelY, panelX + panelW, panelY + panelH, 0xF212161E);
        drawBorder(g, panelX, panelY, panelW, panelH, 0xFF334155);
        // Top accent strip
        int accent = allReady() ? 0xFF22C55E : (anyDownloading() ? 0xFF60A5FA : 0xFF3B82F6);
        g.fill(panelX + 1, panelY + 1, panelX + panelW - 1, panelY + 3, accent);
        // Header separator
        g.fill(panelX + 14, headerBottomY, panelX + panelW - 14, headerBottomY + 1, 0xFF243044);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g) {
        int innerX = panelX + 14;
        int innerW = panelW - 28;
        g.centeredText(font, headerTitle, panelX + panelW / 2, panelY + 10, 0xFFF8FAFC);

        Component sub = isSingleMode()
                ? SettingsScreen.text("lib.dialog.descSingle")
                : (managerMode ? SettingsScreen.text("lib.dialog.descManage") : SettingsScreen.text("lib.dialog.desc"));
        g.centeredText(font, Component.literal(clip(sub.getString(), innerW)), panelX + panelW / 2, descY, 0xFF94A3B8);

        for (var row : rows) {
            drawPackCard(g, row, isSingleMode());
        }

        if (onlineLabelY > 0) {
            g.text(font, SettingsScreen.text("lib.dialog.sectionOnline").getString(), innerX, onlineLabelY, 0xFFCBD5E1);
        }
        if (dividerY > 0) {
            String orText = SettingsScreen.text("lib.dialog.or").getString();
            int orW = font == null ? 16 : font.width(orText);
            int cx = panelX + panelW / 2;
            g.fill(innerX, dividerY, cx - orW / 2 - 6, dividerY + 1, 0xFF243044);
            g.fill(cx + orW / 2 + 6, dividerY, innerX + innerW, dividerY + 1, 0xFF243044);
            g.centeredText(font, Component.literal(orText), cx, dividerY - 4, 0xFF64748B);
        }
        if (localLabelY > 0) {
            g.text(font, clip(SettingsScreen.text("lib.dialog.sectionLocal").getString(), innerW), innerX, localLabelY, 0xFFCBD5E1);
        }
        if (feedbackY > 0) {
            Component hintText = feedback != null ? feedback : SettingsScreen.text("lib.dialog.dropHint");
            int hintColor = feedback != null ? feedbackColor : 0xFF64748B;
            g.text(font, clip(hintText.getString(), innerW), innerX, feedbackY, hintColor);
        }

        super.extractRenderState(g);
    }

    private void drawPackCard(GuiGraphicsExtractor g, RowLayout row, boolean fullWidth) {
        var st = RuntimeLibraries.status(row.pack());
        g.fill(row.x(), row.y(), row.x() + row.w(), row.y() + row.h(), 0xCC1A202C);
        int border = switch (st.state()) {
            case READY -> 0xFF22C55E;
            case DOWNLOADING -> 0xFF3B82F6;
            case ERROR -> 0xFFEF4444;
            default -> 0xFF2D3748;
        };
        drawBorder(g, row.x(), row.y(), row.w(), row.h(), border);

        int textX = row.x() + 8;
        int textMaxW = fullWidth ? (row.w() - 16) : (row.w() - 92);
        boolean tight = row.h() <= 32;
        String titleStr = SettingsScreen.text(row.pack().key()).getString();
        String filesStr = RuntimeLibraries.fileList(row.pack());
        String statusStr = rowStatusText(st);
        int statusColor = switch (st.state()) {
            case READY -> 0xFF86EFAC;
            case DOWNLOADING -> 0xFF93C5FD;
            case ERROR -> 0xFFFCA5A5;
            case CANCELLED -> 0xFFFDE047;
            case MISSING -> 0xFF94A3B8;
        };

        if (fullWidth) {
            int statusW = font == null ? 60 : font.width(statusStr);
            String leftTitle = clip(filesStr, Math.max(40, textMaxW - statusW - 10));
            g.text(font, leftTitle, textX, row.y() + (tight ? 5 : 7), 0xFFF1F5F9);
            g.text(font, statusStr, row.x() + row.w() - 8 - statusW, row.y() + (tight ? 5 : 7), statusColor);
            if (!tight) {
                String sourceLine = SettingsScreen.text("lib.source.current",
                        RuntimeLibraries.selectedSourceName(row.pack().vendor)).getString();
                g.text(font, clip(sourceLine, textMaxW), textX, row.y() + 19, 0xFF64748B);
            }
        } else if (tight) {
            String line = clip(titleStr + "  ·  " + statusStr, textMaxW);
            g.text(font, line, textX, row.y() + 5, st.state() == RuntimeLibraries.State.READY ? 0xFF86EFAC : 0xFFF1F5F9);
        } else {
            g.text(font, clip(titleStr + "  [" + filesStr + "]", textMaxW), textX, row.y() + 5, 0xFFF1F5F9);
            g.text(font, clip(statusStr, textMaxW), textX, row.y() + 17, statusColor);
        }

        int barX = textX;
        int barH = fullWidth ? 5 : 3;
        int barY = row.y() + row.h() - (fullWidth ? 9 : 6);
        int barW = Math.max(20, textMaxW);
        g.fill(barX, barY, barX + barW, barY + barH, 0xFF283141);
        if (st.state() == RuntimeLibraries.State.READY) {
            g.fill(barX, barY, barX + barW, barY + barH, 0xFF22C55E);
        } else if (st.state() == RuntimeLibraries.State.DOWNLOADING) {
            if (st.totalBytes() > 0) {
                int fillW = Math.max(2, Math.round(barW * st.progress()));
                g.fill(barX, barY, barX + fillW, barY + barH, 0xFF3B82F6);
            } else {
                int segW = Math.max(22, barW / 4);
                int offset = (int) ((System.currentTimeMillis() / 10L) % Math.max(1, barW - segW));
                g.fill(barX + offset, barY, barX + offset + segW, barY + barH, 0xFF60A5FA);
            }
        } else if (st.state() == RuntimeLibraries.State.ERROR) {
            g.fill(barX, barY, barX + barW, barY + barH, 0x99EF4444);
        }
    }

    private String rowStatusText(RuntimeLibraries.Status st) {
        return switch (st.state()) {
            case READY -> SettingsScreen.text("lib.state.ready").getString();
            case MISSING -> SettingsScreen.text("lib.dialog.status.missingShort").getString();
            case CANCELLED -> SettingsScreen.text("lib.dialog.status.cancelledShort").getString();
            case ERROR -> st.errorDetail().isBlank()
                    ? SettingsScreen.text("lib.dialog.status.errorShort").getString()
                    : SettingsScreen.text("lib.dialog.status.errorDetail", st.errorDetail()).getString();
            case DOWNLOADING -> {
                if (st.totalBytes() > 0) {
                    int pct = Math.round(st.progress() * 100f);
                    yield SettingsScreen.text("lib.dialog.status.progress", pct,
                            RuntimeLibraries.formatBytes(st.downloadedBytes()),
                            RuntimeLibraries.formatBytes(st.totalBytes())).getString();
                }
                if (st.downloadedBytes() > 0) {
                    yield SettingsScreen.text("lib.dialog.status.bytes",
                            RuntimeLibraries.formatBytes(st.downloadedBytes())).getString();
                }
                yield SettingsScreen.text("lib.dialog.status.connecting").getString();
            }
        };
    }

    private String clip(String text, int maxW) {
        if (font == null || font.width(text) <= maxW) return text;
        int ellipsisW = font.width("…");
        return font.plainSubstrByWidth(text, Math.max(0, maxW - ellipsisW)) + "…";
    }

    private static void drawBorder(GuiGraphicsExtractor g, int x, int y, int w, int h, int color) {
        g.fill(x, y, x + w, y + 1, color);
        g.fill(x, y + h - 1, x + w, y + h, color);
        g.fill(x, y, x + 1, y + h, color);
        g.fill(x + w - 1, y, x + w, y + h, color);
    }

    @Override
    public void onClose() {
        if (onDismiss != null) onDismiss.run();
        minecraft.gui.setScreen(parent);
    }
}
