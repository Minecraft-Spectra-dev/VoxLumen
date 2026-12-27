package dev.voxlumen;

import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;
import java.nio.file.*;
import java.util.*;
import java.lang.invoke.MethodHandles;

/**
 * Exercise the released SettingsScreen, LibraryPrompts and LibraryDownloadScreen bytecode
 * with in-memory widgets, verifying both AGENTS.md strict two-level rules and Hyperion's
 * VoxMenus reflection contract. No Minecraft singleton or real option files are initialized.
 */
public final class MenuChecks {
    static Config saved;
    private static final Map<RuntimeLibraries.Pack, RuntimeLibraries.Status> downloads =
            new EnumMap<>(RuntimeLibraries.Pack.class);

    public static RuntimeLibraries.Status snapshot(RuntimeLibraries.Pack pack) {
        RuntimeLibraries.Status simulated = downloads.get(pack);
        return simulated == null ? RuntimeLibraries.snapshot(pack) : simulated;
    }

    public static void startDownload(RuntimeLibraries.Pack pack) {
        downloads.put(pack, new RuntimeLibraries.Status(RuntimeLibraries.State.DOWNLOADING, 2048, 8192,
                pack.resources.getFirst().fileName(), ""));
    }

    public static void cancelDownload(RuntimeLibraries.Pack pack) {
        downloads.put(pack, new RuntimeLibraries.Status(RuntimeLibraries.State.CANCELLED, 0, 0, "", ""));
    }
    public static Config current() { return saved; }
    public static void apply(Config config) { saved = config; }
    public interface FormattedText {
        String getString();
    }
    public interface Component extends FormattedText {
        static MutableComponent empty() { return new MutableComponent(""); }
        static MutableComponent literal(String text) { return new MutableComponent(text); }
        static MutableComponent translatableWithFallback(String key, String text) { return new MutableComponent(text, key); }
        static MutableComponent translatableWithFallback(String key, String text, Object... args) {
            return new MutableComponent(args.length == 0 ? text : text.formatted(args), key);
        }
        default MutableComponent copy() { return literal(toString()); }
        @Override default String getString() { return toString(); }
        default String translationKey() { return ""; }
    }
    public static final class MutableComponent implements Component {
        private String value;
        private final String key;
        public MutableComponent(String value) { this(value, ""); }
        public MutableComponent(String value, String key) { this.value = value; this.key = key; }
        public MutableComponent withStyle(ChatFormatting style) { return this; }
        public MutableComponent withColor(int color) { return this; }
        public MutableComponent append(Component other) { value += other; return this; }
        @Override public String translationKey() { return key; }
        @Override public String toString() { return value; }
    }
    public static class KeyEvent {
        final int key;
        public KeyEvent(int key) { this.key = key; }
        public int key() { return key; }
        public boolean isPaste() { return key == 25; }
    }
    public enum ChatFormatting { BOLD }
    public enum GuiPipeline { TEXTURED }
    public record Identifier(String path) {
        public static Identifier withDefaultNamespace(String path) { return new Identifier(path); }
    }
    public static class GuiGraphicsExtractor {
        final org.joml.Matrix3x2fStack pose = new org.joml.Matrix3x2fStack(8);
        final Set<String> sprites = new HashSet<>();
        public org.joml.Matrix3x2fStack pose() { return pose; }
        public void nextStratum() {}
        public void enableScissor(int x1, int y1, int x2, int y2) {}
        public void disableScissor() {}
        public void blitSprite(GuiPipeline p, Identifier id, int x, int y, int width, int height) { sprites.add(id.path()); }
        public void fill(int x1, int y1, int x2, int y2, int color) {}
        public void text(Font f, String s, int x, int y, int color) {}
        public void centeredText(Font f, Component c, int x, int y, int color) {}
        public int textWithWordWrap(Font f, FormattedText t, int x, int y, int maxW, int color) { return 20; }
    }
    public static class Screen {
        protected final Component title;
        protected final Minecraft minecraft = Minecraft.getInstance();
        protected final Font font = minecraft.font;
        public int width = 640, height = 360;
        List<AbstractWidget> widgets = new ArrayList<>();
        protected Screen() { this(Component.empty()); }
        protected Screen(Component title) { this.title = title; }
        protected void init() {}
        public void init(int w,int h) { width=w; height=h; rebuildWidgets(); }
        protected void rebuildWidgets() { widgets.clear(); init(); }
        public void removed() {}
        protected static void extractBackgroundScreen(GuiGraphicsExtractor g, Screen parent) {}
        protected void extractTransparentBackground(GuiGraphicsExtractor g) {}
        public void tick() {}
        public void onClose() {}
        public boolean keyPressed(KeyEvent e) { return false; }
        public void onFilesDrop(List<Path> files) {}
        public void extractBackground(GuiGraphicsExtractor g) {}
        public void extractRenderState(GuiGraphicsExtractor g) {}
        protected <T extends GuiEventListener & Renderable & NarratableEntry> T addRenderableWidget(T widget) {
            widgets.add((AbstractWidget) widget);
            return widget;
        }
    }
    public static class Options {}
    public static class Font {
        public int wordWrapHeight(FormattedText text, int maxW) { return 20; }
        public int width(String text) { return text.length() * 6; }
        public String plainSubstrByWidth(String text, int maxW) {
            return text.substring(0, Math.min(text.length(), Math.max(0, maxW / 6)));
        }
    }
    public static class Gui {
        Screen current;
        public Screen screen() { return current; }
        public void setScreen(Screen next) {
            if (current != null && current != next) current.removed();
            current = next;
        }
    }
    public static class KeyboardHandler {
        String value = "";
        public String getClipboard() { return value; }
    }
    public static class Minecraft {
        public final KeyboardHandler keyboardHandler = new KeyboardHandler();
        static final Minecraft INSTANCE = new Minecraft();
        public static Minecraft getInstance() { return INSTANCE; }
        public LanguageManager getLanguageManager() { return new LanguageManager(); }
        public final Gui gui = new Gui();
        public final Font font = new Font();
        public Window getWindow() { return new Window(); }
        public void execute(Runnable r) { r.run(); }
    }
    public static class LanguageManager { public String getSelected() { return "zh_cn"; } }
    public static class Window { public int getGuiScale() { return 2; } public int getWidth() { return 3840; } public int getHeight() { return 2160; } }
    public abstract static class OptionsSubScreen extends Screen {
        protected OptionsList list = new OptionsList();
        protected HeaderAndFooterLayout layout = new HeaderAndFooterLayout();
        boolean closed;
        protected final Options options;
        final Screen parent;
        public OptionsSubScreen(Screen previous, Options options, Component title) {
            super(title);
            this.options = options;
            parent = previous;
        }
        protected abstract void addOptions();
        protected abstract void addFooter();
        protected void repositionElements() {}
        @Override public void onClose() { closed = true; minecraft.gui.setScreen(parent); }
    }
    public interface LayoutElement {}
    public interface GuiEventListener {}
    public interface Renderable {}
    public interface NarratableEntry {}
    public static class AbstractWidget implements LayoutElement, GuiEventListener, Renderable, NarratableEntry {
        protected Component message = Component.empty();
        String text = "";
        public boolean active = true;
        private boolean focused;
        int x,y,w,h;
        boolean visible=true;
        public boolean isVisible() { return visible; }
        public void setVisible(boolean v) { visible=v; }
        public int getX() { return x; }
        public int getY() { return y; }
        public int getWidth() { return w; }
        public int getHeight() { return h; }
        public void setWidth(int width) { w=width; }
        public boolean isHighlighted() { return focused; }
        public void setRectangle(int width,int height,int x,int y) { this.x=x;this.y=y;w=width;h=height; }
        public void setMessage(Component message) { this.message = message; text = message.toString(); }
        public Component getMessage() { return message; }
        public void setTooltip(Tooltip tooltip) {}
        public boolean isFocused() { return focused; }
        public void setFocused(boolean f) { focused = f; }
    }
    public static class Button extends AbstractWidget {
        public interface OnPress { void onPress(Button b); }
        public interface CreateNarration {}
        protected static final CreateNarration DEFAULT_NARRATION = null;
        protected OnPress action;
        public static class Plain extends Button {
            protected Plain(int x,int y,int width,int height,Component c,OnPress action,CreateNarration narration) {
                setRectangle(width,height,x,y);
                setMessage(c);
                this.action=action;
            }
            protected void extractContents(GuiGraphicsExtractor g) {}
        }
        public static Builder builder(Component message, OnPress onPress) {
            var builder = new Builder();
            builder.button.setMessage(message); builder.button.action = onPress;
            return builder;
        }
        public static class Builder {
            private final Button button = new Button();
            public Builder width(int w) { return this; }
            public Builder bounds(int x, int y, int w, int h) { return this; }
            public Builder tooltip(Component c) { return this; }
            public Builder tooltip(Tooltip t) { return this; }
            public Button build() { return button; }
        }
        void press() { action.onPress(this); }
    }
    public static class Tooltip { public static Tooltip create(Component c) { return new Tooltip(); } }
    public static class OptionInstance {
        public interface TooltipSupplier { Tooltip apply(Object value); }
    }
    public static class AbstractCycleButton extends AbstractWidget {
        public interface OnValueChange { void onValueChange(AbstractCycleButton widget, Object v); }
        public static class Builder {
            Object[] values;
            OptionInstance.TooltipSupplier hint;
            public Builder withValues(Object... values) { this.values = values; return this; }
            public Builder withTooltip(OptionInstance.TooltipSupplier hint) { this.hint = hint; return this; }
        }
    }
    public static class CycleButton extends AbstractCycleButton {
        Object value;
        Object[] values;
        OnValueChange action;
        OptionInstance.TooltipSupplier hint;
        Component name;
        public static class Builder extends AbstractCycleButton.Builder {
            Object initial;
            public CycleButton create(int x, int y, int w, int h, Component label, OnValueChange action) {
                var b = new CycleButton();
                b.name = label; b.setMessage(label); b.value = initial; b.action = action; b.values = values; b.hint = hint;
                require(Arrays.asList(values).contains(initial) && hint.apply(initial) != null, "initial cycle value or tooltip");
                return b;
            }
        }
        public static Builder onOffBuilder(boolean initial) {
            var b = new Builder(); b.initial = initial; b.withValues(true, false); return b;
        }
        public static Builder builder(java.util.function.Function<?, ?> fn, Object initial) {
            var b = new Builder(); b.initial = initial; return b;
        }
        void next() {
            value = values[(Arrays.asList(values).indexOf(value) + 1) % values.length];
            action.onValueChange(this, value);
            require(hint.apply(value) != null, "missing choice tooltip");
        }
    }
    public abstract static class AbstractSliderButton extends AbstractWidget {
        protected double value;
        public AbstractSliderButton(int x, int y, int w, int h, Component c, double v) { value = v; }
        protected abstract void updateMessage();
        protected abstract void applyValue();
        void move(double v) { value = v; applyValue(); updateMessage(); }
    }
    public static class OptionsList {
        List<AbstractWidget> controls = new ArrayList<>();
        public void addBig(AbstractWidget w) { controls.add(w); }
    }
    public static class LinearLayout implements LayoutElement {
        List<Button> buttons = new ArrayList<>();
        public static LinearLayout horizontal() { return new LinearLayout(); }
        public LinearLayout spacing(int gap) { return this; }
        public LayoutElement addChild(LayoutElement b) { buttons.add((Button) b); return b; }
    }
    public static class HeaderAndFooterLayout {
        LinearLayout footer;
        public LayoutElement addToFooter(LayoutElement row) { footer = (LinearLayout) row; return row; }
    }
    private static void require(boolean ok, String detail) { if (!ok) throw new AssertionError("Settings: " + detail); }
    static void run() throws Exception {
        var names = new Remapper() {
            public String map(String name) {
                if (name.equals("dev/voxlumen/SettingsScreen")) return "dev/voxlumen/WidgetTestScreen";
                if (name.equals("dev/voxlumen/SettingSlider")) return "dev/voxlumen/WidgetTestSlider";
                if (name.equals("dev/voxlumen/LibraryPrompts")) return "dev/voxlumen/WidgetTestPrompts";
                if (name.startsWith("dev/voxlumen/LibraryPrompts$"))
                    return "dev/voxlumen/WidgetTestPrompts" + name.substring("dev/voxlumen/LibraryPrompts".length());
                if (name.equals("dev/voxlumen/LibraryDownloadScreen")) return "dev/voxlumen/WidgetTestDownloadScreen";
                if (name.startsWith("dev/voxlumen/LibraryDownloadScreen$"))
                    return "dev/voxlumen/WidgetTestDownloadScreen" + name.substring("dev/voxlumen/LibraryDownloadScreen".length());
                if (name.startsWith("net/minecraft/") || name.startsWith("com/mojang/blaze3d/platform/"))
                    return "dev/voxlumen/MenuChecks$" + name.substring(name.lastIndexOf('/') + 1);
                return name;
            }
        };
        defineRemapped("/dev/voxlumen/SettingSlider.class", names, false);
        defineRemapped("/dev/voxlumen/LibraryDownloadScreen$1.class", names, false);
        defineRemapped("/dev/voxlumen/LibraryDownloadScreen$DialogButton.class", names, false);
        Class<?> downloadScreenClass = defineRemapped("/dev/voxlumen/LibraryDownloadScreen.class", names, false);
        defineRemapped("/dev/voxlumen/LibraryPrompts$IoRunnable.class", names, false);
        Class<?> promptsClass = defineRemapped("/dev/voxlumen/LibraryPrompts.class", names, false);
        Class<?> settingsScreenClass = defineRemapped("/dev/voxlumen/SettingsScreen.class", names, true);
        var ctor = settingsScreenClass.getConstructor(Screen.class, Options.class);
        // Hyperion's VoxMenus.discover() requires this exact 4-argument declared constructor!
        var hyperionPageCtor = settingsScreenClass.getDeclaredConstructor(Screen.class, Options.class, String.class, Properties.class);
        hyperionPageCtor.setAccessible(true);
        var clearPrompts = promptsClass.getDeclaredMethod("clearState");
        clearPrompts.setAccessible(true);
        var onPreviewChange = promptsClass.getDeclaredMethod("onPreviewChange", Minecraft.class, Config.class, Config.class);
        onPreviewChange.setAccessible(true);
        var onExternalApply = promptsClass.getDeclaredMethod("onExternalApply", Config.class, Config.class);
        onExternalApply.setAccessible(true);

        var props = Config.defaults().properties();
        for (String language : List.of("zh_cn", "en_us")) {
            try (var stream = MenuChecks.class.getResourceAsStream("/assets/voxlumen/lang/" + language + ".json")) {
                var messages = com.google.gson.JsonParser.parseReader(new java.io.InputStreamReader(stream,
                        java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
                for (String key : props.stringPropertyNames()) {
                    if (Set.of("reconstruction", "toneMap", "terrainMiB", "dynamicQuads").contains(key)) continue;
                    for (String prefix : List.of("voxlumen.", "voxlumen.hint."))
                        require(messages.has(prefix + key) && !messages.get(prefix + key).getAsString().isBlank(),
                                language + " missing " + prefix + key);
                }
                for(var mode:Config.AutoExposure.values()) {
                    String key="autoExposure."+mode.name().toLowerCase(Locale.ROOT);
                    for(String prefix:List.of("voxlumen.","voxlumen.hint."))
                        require(messages.has(prefix+key) && !messages.get(prefix+key).getAsString().isBlank(),
                                language+" missing "+prefix+key);
                }
            }
        }

        // Verify Hyperion VoxMenus discovery contract on every page and every control!
        var defaultProps = Config.defaults().properties();
        var options = new Options();
        var hyperionRoot = (OptionsSubScreen) hyperionPageCtor.newInstance(null, options, "", defaultProps.clone());
        hyperionRoot.addOptions(); hyperionRoot.addFooter();
        require(hyperionRoot.list.controls.size() == 5, "Hyperion expects 5 root categories");
        var discoveredKeys = new LinkedHashSet<String>();
        for (var catBtn : hyperionRoot.list.controls) {
            String pageKey = catBtn.getMessage().translationKey();
            require(pageKey.startsWith("voxlumen.page."), "Hyperion root button key: " + pageKey);
            String pageId = pageKey.substring("voxlumen.page.".length());
            var sub = (OptionsSubScreen) hyperionPageCtor.newInstance(null, options, pageId, defaultProps.clone());
            sub.addOptions(); sub.addFooter();
            require(sub.layout.footer.buttons.size() == 1, "AGENTS.md level-2 single Back footer on " + pageId);
            for (var w : sub.list.controls) {
                require(w instanceof CycleButton || w instanceof AbstractSliderButton,
                        "AGENTS.md & Hyperion only allow CycleButton/Slider on " + pageId + ", found " + w.getClass());
                if (w instanceof CycleButton cb) {
                    String k = cb.name.translationKey();
                    require(k.startsWith("voxlumen."), "Hyperion cycle key prefix: " + k);
                    String propKey = k.substring("voxlumen.".length());
                    if (propKey.equals("mode") && cb.value instanceof Enum) propKey = "reconstruction";
                    require(defaultProps.containsKey(propKey), "Hyperion unknown property: " + propKey);
                    discoveredKeys.add(propKey);
                }
            }
        }
        for (String expected : List.of("upscaler", "reconstruction", "frameGen", "frameGenMultiplier", "reflex", "firstPersonPlayer")) {
            require(discoveredKeys.contains(expected), "Hyperion discovery missed " + expected);
        }

        String prevLibDir = System.getProperty("voxlumen.libDir");
        Path tempLibDir = Files.createTempDirectory("vlmenu-libs");
        Path dropDir = Files.createTempDirectory("vlmenu-drop");
        byte[] fakePe = new byte[32768];
        fakePe[0] = 'M'; fakePe[1] = 'Z';
        try {
            System.setProperty("voxlumen.libDir", tempLibDir.toString());
            props.setProperty("terrainMiB", "512");
            saved = Config.parse(props);

            // 1. Hyperion live-preview missing library popup + local path import
            clearPrompts.invoke(null);
            RuntimeLibraries.refreshInstalled(List.of(RuntimeLibraries.Pack.values()), tempLibDir);
            Screen mockHyperionPanel = new Screen(Component.literal("Hyperion VoxPanel"));
            Minecraft.INSTANCE.gui.setScreen(mockHyperionPanel);
            var pRr = saved.properties();
            pRr.setProperty("upscaler", "DLSS_RR");
            pRr.setProperty("reconstruction", "QUALITY");
            Config rrCfg = Config.parse(pRr);
            onPreviewChange.invoke(null, Minecraft.INSTANCE, saved, rrCfg);
            Screen rrPopup = Minecraft.INSTANCE.gui.current;
            require(downloadScreenClass.isInstance(rrPopup), "Hyperion live-preview opened download popup for DLSS-RR");
            rrPopup.init();
            rrPopup.extractBackground(new GuiGraphicsExtractor());
            rrPopup.extractRenderState(new GuiGraphicsExtractor());
            checkDialog(rrPopup);
            var source = find(rrPopup, "lib.dialog.source");
            source.press();
            Path rrDll = dropDir.resolve("nvngx_dlssd.dll");
            Files.write(rrDll, fakePe);
            Minecraft.INSTANCE.keyboardHandler.value = "\"" + rrDll + "\"";
            require(rrPopup.keyPressed(new KeyEvent(25)), "Explicit paste imports a DLL");
            awaitImport(rrPopup, RuntimeLibraries.Pack.DLSS_RR, tempLibDir);
            find(rrPopup, "lib.dialog.done").press();
            require(Minecraft.INSTANCE.gui.current == mockHyperionPanel, "Closing popup returned to Hyperion panel");

            // 2. Hyperion post-apply hook (works on title screen when PathRenderer is inactive)
            var pFg = rrCfg.properties();
            pFg.setProperty("frameGen", "FSR_FG");
            Config fgCfg = Config.parse(pFg);
            Screen titleAfterClose = new Screen(Component.literal("VideoSettings"));
            Minecraft.INSTANCE.gui.setScreen(titleAfterClose);
            onExternalApply.invoke(null, rrCfg, fgCfg);
            Screen postPopup = Minecraft.INSTANCE.gui.current;
            require(downloadScreenClass.isInstance(postPopup), "Hyperion external Apply opened post-apply download popup");
            postPopup.init();
            Files.write(dropDir.resolve("amd_fidelityfx_loader_vk.dll"), fakePe);
            Path fgDll = dropDir.resolve("amd_fidelityfx_framegeneration_vk.dll");
            Files.write(fgDll, fakePe);
            checkDialog(postPopup);
            postPopup.onFilesDrop(List.of(dropDir));
            awaitImport(postPopup, RuntimeLibraries.Pack.FSR_FG, tempLibDir);
            find(postPopup, "lib.dialog.done").press();
            require(Minecraft.INSTANCE.gui.current == titleAfterClose, "Post-apply popup returned cleanly");

            // 3. Native SettingsScreen Apply popup + Skip & Apply (strict two-level menu)
            clearPrompts.invoke(null);
            var needsFsr = (Properties) props.clone();
            needsFsr.setProperty("upscaler", "FSR");
            saved = Config.parse(needsFsr); // FSR upscaler is missing even with bundled DLSS SR
            var root1 = (OptionsSubScreen) ctor.newInstance(new Screen(), options);
            root1.addOptions(); root1.addFooter();
            root1.layout.footer.buttons.get(2).press(); // Apply with missing FSR -> opens popup
            Screen applyPopup = root1.minecraft.gui.current;
            require(!root1.closed && downloadScreenClass.isInstance(applyPopup), "Native Apply opened download popup");
            applyPopup.init();
            applyPopup.extractBackground(new GuiGraphicsExtractor());
            applyPopup.extractRenderState(new GuiGraphicsExtractor());
            checkDialog(applyPopup);
            find(applyPopup, "lib.dialog.downloadApply");
            find(applyPopup, "lib.dialog.skipApply").press();
            require(root1.closed && saved.upscaler() == Upscaler.Backend.FSR, "Skip & Apply committed");

            var manager = downloadScreenClass.getDeclaredMethod("forManager", Screen.class);
            manager.setAccessible(true);
            Screen library = (Screen) manager.invoke(null, root1);
            Minecraft.INSTANCE.gui.setScreen(library);
            for (var size : List.of(new int[]{320,240},new int[]{427,240},new int[]{854,480},new int[]{640,360})) {
                library.init(size[0],size[1]);
                checkDialog(library);
            }
            find(library, "lib.dialog.downloadAll");
            library.onClose();
            require(library.minecraft.gui.current == root1, "Manager retained parent");

            testTransfers(downloadScreenClass,root1);
            // 4. Populate all 6 vendor DLLs so full 6-mode sweep runs cleanly across all 5 categories
            for (var pack : RuntimeLibraries.Pack.values()) {
                for (var res : pack.resources) {
                    Files.write(tempLibDir.resolve(res.fileName()), fakePe);
                }
            }
            RuntimeLibraries.refreshInstalled(List.of(RuntimeLibraries.Pack.values()), tempLibDir);
            clearPrompts.invoke(null);
            saved = Config.parse(props);

            testExposureDraft(ctor,options,props);
            for (int i = 0; i < 6; i++) {
                var root = (OptionsSubScreen) ctor.newInstance(new Screen(), options);
                root.addOptions(); root.addFooter();
                require(root.list.controls.size() == 5 && root.layout.footer.buttons.size() == 3, "two-level menu root");
                var original = saved;
                int[] expectedCounts = {11, 8, 8, 10, 14};
                for (int page = 0; page < 5; page++) {
                    var child = page(root, page);
                    require(child.list.controls.size() == expectedCounts[page] && child.layout.footer.buttons.size() == 1, "page " + page);
                    for (var widget : child.list.controls) {
                        if (widget instanceof CycleButton choice) {
                            if (choice.value instanceof Reconstruction) {
                                for (int step = 0; step < 6 && choice.value != Reconstruction.values()[i]; step++) choice.next();
                                require(choice.value == Reconstruction.values()[i], "missing reconstruction");
                            } else choice.next();
                        } else if (widget instanceof AbstractSliderButton slider) {
                            slider.move(0); slider.move(1); slider.move(i / 5.0);
                        } else throw new AssertionError("Unsupported control or third level");
                    }
                    child.layout.footer.buttons.getFirst().press();
                    require(child.minecraft.gui.current == root && saved == original, "Back applied settings");
                }
                root.layout.footer.buttons.get(2).press();
                require(root.closed && saved.reconstruction() == Reconstruction.values()[i], "apply mode " + i);
                require(saved.upscaler() != original.upscaler() && saved.frameGen() != original.frameGen()
                        && saved.frameGenMultiplier() != original.frameGenMultiplier()
                        && saved.reflex() != original.reflex(), "upscaler, frame gen and reflex");
                require(saved.handLighting() != original.handLighting() && saved.firstPersonPlayer() != original.firstPersonPlayer()
                        && saved.stainedGlassTexture() != original.stainedGlassTexture(), "toggles");
                require(saved.shadowWidth() == 20 * i && saved.celestialTilt() == 32 * i - 80, "orbit and shadows");
                require(saved.sunShadowSmoothing() == 20 * i, "PCF slider");
                require(saved.rainPuddles() != original.rainPuddles() && saved.puddleDistance() == 1 + Math.round(31 * i / 5.0),
                        "Puddle toggle and distance");
                require(saved.water().enabled() != original.water().enabled() && saved.water().strength() == 40 * i, "waves");
                require(saved.water().interactionStrength() == 60 * i, "interaction range");
                require(saved.clouds().enabled() != original.clouds().enabled() && saved.clouds().noiseDensity() == 25 + i * 75, "noise");
                require(saved.clouds().coverage() == 20 * i && saved.clouds().shadows() == 20 * i, "cloud controls");
                require(saved.water().causticStrength() == 20 * i && saved.water().causticDispersion() == 40 * i,
                        "caustic and dispersion ranges");
                var grading = saved.grading();
                require(grading.autoExposure().ordinal() == (original.grading().autoExposure().ordinal()+1)%6, "metering cycle");
                require(grading.toneMap().ordinal() == (original.grading().toneMap().ordinal() + 1) % 4, "tone mapper");
                require(grading.exposureTenths() == 16 * i - 40 && grading.contrast() == 50 + 20 * i && grading.saturation() == 40 * i, "grading sliders");
                require(grading.shadows() == 40 * i - 100 && grading.highlights() == 40 * i - 100, "tonal ranges");
                require(grading.temperature() == 40 * i - 100 && grading.tint() == 40 * i - 100 && grading.hue() == 72 * i - 180
                        && grading.vibrance() == 40 * i - 100, "color adjustments");
                require(grading.redGain() == 40 * i && grading.greenGain() == 40 * i && grading.blueGain() == 40 * i, "RGB sliders");
                require(saved.samples() != original.samples() && saved.denoise() != original.denoise(), "quality");
                var committed = saved;
                var second = (OptionsSubScreen) ctor.newInstance(new Screen(), options);
                second.addOptions(); second.addFooter();
                require(((CycleButton) page(second, 0).list.controls.get(0)).value == saved.upscaler(), "reopen upscaler");
                require(((CycleButton) page(second, 0).list.controls.get(1)).value == saved.reconstruction(), "reopen");
                require(((CycleButton) page(second, 0).list.controls.get(2)).value == saved.frameGen(), "reopen frameGen");
                require(((CycleButton) page(second, 0).list.controls.get(4)).value == saved.reflex(), "reopen reflex");
                var lighting = page(second, 1).list.controls;
                require(lighting.get(0) instanceof AbstractSliderButton && lighting.get(0).text.endsWith(saved.shadowWidth() + "%"), "reopen width");
                require(lighting.get(1) instanceof AbstractSliderButton && lighting.get(1).text.endsWith(saved.sunShadowSmoothing() + "%"), "reopen PCF");
                require(page(second, 1).list.controls.get(2).text.endsWith(saved.celestialTilt() + "°"), "reopen tilt");
                require(lighting.get(6) instanceof CycleButton puddles && puddles.value.equals(saved.rainPuddles()) &&
                        lighting.get(7) instanceof AbstractSliderButton range &&
                        range.text.endsWith("  " + saved.puddleDistance()), "reopen puddle settings");
                var waves = page(second, 2).list.controls;
                require(waves.get(2).text.endsWith(saved.water().strength() + "%") &&
                        waves.get(3).text.endsWith(saved.water().interactionStrength() + "%"), "reopen wave sliders");
                require(waves.get(6) instanceof AbstractSliderButton caustics &&
                        caustics.text.endsWith(saved.water().causticStrength() + "%") &&
                        waves.get(7) instanceof AbstractSliderButton dispersion &&
                        dispersion.text.endsWith(saved.water().causticDispersion() + "%"), "reopen caustic sliders");
                require(((CycleButton) page(second, 4).list.controls.get(0)).value == grading.toneMap(), "reopen tone mapper");
                require(((CycleButton) page(second, 4).list.controls.get(1)).value == grading.autoExposure(), "reopen auto exposure");
                require(page(second, 4).list.controls.get(2).text.endsWith(grading.exposureTenths() / 10.0 + " EV"), "exposure units");
                require(page(second, 4).list.controls.get(8).text.endsWith(grading.hue() + "°"), "hue units");
                require(page(second, 4).list.controls.get(13).text.endsWith(grading.blueGain() + "%"), "gain units");
                second.layout.footer.buttons.get(0).press();
                require(((CycleButton) page(second, 0).list.controls.get(0)).value == Upscaler.Backend.DLSS, "reset upscaler");
                require(((CycleButton) page(second, 0).list.controls.get(1)).value == Reconstruction.QUALITY, "reset");
                require(((CycleButton) page(second, 0).list.controls.get(2)).value == FrameGen.Backend.OFF, "reset frameGen");
                require(((CycleButton) page(second, 0).list.controls.get(4)).value == Reflex.Mode.ON, "reset reflex");
                require(((AbstractSliderButton) page(second, 1).list.controls.get(0)).value == .67, "reset width");
                require(((AbstractSliderButton) page(second, 1).list.controls.get(1)).value == 1, "reset PCF");
                require(((AbstractSliderButton) page(second, 1).list.controls.get(2)).value == .5, "reset tilt");
                require(((CycleButton) page(second, 1).list.controls.get(6)).value.equals(true)
                        && ((AbstractSliderButton) page(second, 1).list.controls.get(7)).value == 1, "reset puddles");
                require(page(second, 2).list.controls.get(3).text.endsWith("100%"), "reset interaction");
                var defaultsWater = page(second, 2).list.controls;
                require(((AbstractSliderButton) defaultsWater.get(6)).value == .85 &&
                        ((AbstractSliderButton) defaultsWater.get(7)).value == .5, "reset caustics and dispersion");
                require(((CycleButton) page(second, 3).list.controls.get(0)).value.equals(true), "reset clouds");
                require(((CycleButton) page(second, 4).list.controls.get(0)).value == Config.ToneMap.ACES, "reset tone mapper");
                require(((CycleButton) page(second, 4).list.controls.get(1)).value == Config.AutoExposure.OFF, "reset auto exposure");
                for (var slider : page(second, 4).list.controls.subList(2, 14))
                    require(((AbstractSliderButton) slider).value == .5, "reset grading " + slider.text);
                second.layout.footer.buttons.get(1).press();
                require(second.closed && committed == saved, "cancel");
            }
            var reset = (OptionsSubScreen) ctor.newInstance(new Screen(), options);
            reset.addOptions(); reset.addFooter();
            reset.layout.footer.buttons.getFirst().press();
            reset.layout.footer.buttons.getLast().press();
            require(saved.equals(Config.parse(props)), "restore without changing external budgets");
            System.out.println("  Settings PASS: 5 categories, 51 controls, AGENTS.md 2-level menu, Hyperion VoxMenus + popup, local import, all modes");
        } finally {
            if (prevLibDir == null) System.clearProperty("voxlumen.libDir");
            else System.setProperty("voxlumen.libDir", prevLibDir);
            for (Path dir : List.of(tempLibDir, dropDir)) {
                try (var stream = Files.list(dir)) {
                    for (Path f : stream.toList()) Files.deleteIfExists(f);
                }
                Files.deleteIfExists(dir);
            }
        }
    }
    private static void testExposureDraft(java.lang.reflect.Constructor<?> ctor, Options options, Properties props) throws Exception {
        var cancel=(OptionsSubScreen)ctor.newInstance(new Screen(),options);
        cancel.addOptions(); cancel.addFooter();
        var draft=page(cancel,4);
        ((CycleButton)draft.list.controls.get(1)).next();
        var bias=(AbstractSliderButton)draft.list.controls.get(2);
        for(int step=-40;step<=40;step++) {
            bias.move((step+40)/80.);
            require(bias.text.endsWith(step/10.0+" EV"),"exposure step "+step);
        }
        draft.onClose();
        var reopened=page(cancel,4);
        require(((CycleButton)reopened.list.controls.get(1)).value==Config.AutoExposure.HISTOGRAM
                && reopened.list.controls.get(2).text.endsWith("4.0 EV"),"Esc lost exposure draft");
        reopened.onClose();
        cancel.onClose();
        require(saved.equals(Config.parse(props)),"Esc applied exposure draft");
    }

    private static void testTransfers(Class<?> type, Screen parent) throws Exception {
        var factory = type.getDeclaredMethod("forApply", Screen.class, List.class, Runnable.class);
        factory.setAccessible(true);
        int[] applied = {0};
        var packs = List.of(RuntimeLibraries.Pack.DLSS_FG, RuntimeLibraries.Pack.FSR);
        var finished = new RuntimeLibraries.Status(RuntimeLibraries.State.READY,0,0,"","");
        var dialog = (Screen) factory.invoke(null,parent,packs,(Runnable) () -> applied[0]++);
        Minecraft.INSTANCE.gui.setScreen(dialog);
        try {
            dialog.init(320,240);
            checkDialog(dialog);
            require(downloads.isEmpty(), "Displaying missing libraries must not start any downloads");
            find(dialog,"lib.dialog.downloadApply").press();
            require(downloads.size() == 2 && applied[0] == 0,"Apply must wait for every download");
            var graphics = new GuiGraphicsExtractor();
            dialog.extractRenderState(graphics);
            require(graphics.sprites.contains("boss_bar/green_progress"),"Use vanilla progress sprites");
            checkDialog(dialog);
            find(dialog,"lib.dialog.cancelAll").press();
            require(downloads.values().stream().allMatch(v -> v.state() == RuntimeLibraries.State.CANCELLED),
                    "Cancel all downloads");
            find(dialog,"lib.dialog.retryApply").press();
            downloads.put(packs.getFirst(), finished);
            downloads.put(packs.getLast(),new RuntimeLibraries.Status(RuntimeLibraries.State.ERROR,0,0,"","Network error"));
            dialog.tick();
            checkDialog(dialog);
            require(applied[0] == 0,"Do not save a failed download");
            find(dialog,"lib.dialog.retryApply").press();
            require(downloads.get(packs.getFirst()).state()==RuntimeLibraries.State.READY,"Retry only missing libraries");
            downloads.put(packs.getLast(),finished);
            dialog.tick(); dialog.tick();
            require(applied[0]==1,"Download & Apply must run exactly once");

            downloads.clear();
            dialog = (Screen) factory.invoke(null,parent,packs,(Runnable) () -> applied[0]++);
            Minecraft.INSTANCE.gui.setScreen(dialog);
            dialog.init(427,240);
            find(dialog,"lib.dialog.downloadApply").press();
            find(dialog,"lib.dialog.background").press();
            require(Minecraft.INSTANCE.gui.current==parent, "Return to the draft during background transfer");
            for (var p : packs) downloads.put(p,finished);
            dialog.tick();
            require(applied[0]==1,"Background completion must never commit an abandoned draft");
        } finally { downloads.clear(); }

        for (int n=1;n<=5;n++) for (int guiScale : List.of(1,2,3,4,6,9)) {
            for (boolean skin : new boolean[]{false,true}) for (boolean toolbar : new boolean[]{false,true}) {
                for (int[] size : List.of(new int[]{320,240},new int[]{427,240},new int[]{800,450},new int[]{1920,1080})) {
                    LibraryLayout b=LibraryLayout.fit(size[0],size[1],n,guiScale,skin,toolbar);
                    require(b.px(b.x())>=0 && b.px(b.y())>=0 && b.px(b.x()+b.width())<=size[0] &&
                            b.px(b.y()+b.height())<=size[1], "Popup fits at all GUI scales");
                    require(b.row(n-1)+20<=b.toolsY() && b.toolsY()+(toolbar?20:0)<=b.noticeY() &&
                            b.noticeY()+9<=b.footerY() && b.footerY()+20<=b.y()+b.height(),"Popup rows never collide");
                }
            }
        }
    }

    private static Button find(Screen dialog, String key) {
        for (var w : dialog.widgets) {
            if (w instanceof Button b && b.visible && b.active && w.message.translationKey().equals("voxlumen." + key)) return b;
        }
        throw new AssertionError("Missing enabled button " + key + " in " +
                dialog.widgets.stream().map(w -> w.message.translationKey()).toList());
    }

    private static void awaitImport(Screen dialog, RuntimeLibraries.Pack pack, Path dir) throws Exception {
        var end = System.nanoTime() + 5_000_000_000L;
        while (!dialog.widgets.stream().anyMatch(w -> w.visible && w.active &&
                w.message.translationKey().equals("voxlumen.lib.dialog.done")) && System.nanoTime() < end) {
            dialog.tick();
            Thread.sleep(2);
        }
        require(RuntimeLibraries.isInstalled(pack,dir) && (!findImportButton(dialog).visible || findImportButton(dialog).active), "Async import " + pack);
        checkDialog(dialog);
    }

    private static AbstractWidget findImportButton(Screen dialog) {
        return dialog.widgets.stream().filter(w -> w.message.translationKey().equals("voxlumen.lib.dialog.browse"))
                .findFirst().orElseThrow();
    }

    private static void checkDialog(Screen dialog) {
        var g = new GuiGraphicsExtractor();
        dialog.extractBackground(g);
        dialog.extractRenderState(g);
        require(g.sprites.contains("popup/background"), "Use the game's popup background without Hyperion");
        for (var a : dialog.widgets) {
            if (!a.visible) continue;
            require(a.w > 0 && a.h > 0 && a.x >= 0 && a.y >= 0 && a.x + a.w <= dialog.width && a.y + a.h <= dialog.height,
                    "Offscreen action " + a.message);
            for (var b : dialog.widgets) {
                if (a == b || !b.visible) continue;
                require(a.x + a.w <= b.x || b.x + b.w <= a.x || a.y + a.h <= b.y || b.y + b.h <= a.y,
                        "Overlapping dialog actions " + a.message + "/" + b.message);
            }
        }
    }

    private static Class<?> defineRemapped(String resource, Remapper names, boolean mockConfig) throws Exception {
        var writer = new ClassWriter(0);
        ClassVisitor visitor = new ClassRemapper(writer, names);
        if (mockConfig || resource.endsWith("/LibraryDownloadScreen.class")) {
            visitor = new ClassVisitor(Opcodes.ASM9, visitor) {
                @Override public MethodVisitor visitMethod(int acc, String n, String descriptor, String sig, String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9, super.visitMethod(acc, n, descriptor, sig, exceptions)) {
                        @Override public void visitMethodInsn(int op, String owner, String m, String desc, boolean itf) {
                            if (owner.equals("dev/voxlumen/RuntimeLibraries") &&
                                    (m.equals("startDownload") || m.equals("cancelDownload") || m.equals("snapshot"))) {
                                owner = "dev/voxlumen/MenuChecks";
                            }
                            if (owner.equals("dev/voxlumen/Config") && (m.equals("current") || m.equals("apply")))
                                owner = "dev/voxlumen/MenuChecks";
                            super.visitMethodInsn(op, owner, m, desc, itf);
                        }
                    };
                }
            };
        }
        try (var stream = MenuChecks.class.getResourceAsStream(resource)) {
            require(stream != null, "missing class " + resource);
            new ClassReader(stream).accept(visitor, 0);
        }
        return MethodHandles.lookup().defineClass(writer.toByteArray());
    }
    private static OptionsSubScreen page(OptionsSubScreen root, int index) {
        ((Button) root.list.controls.get(index)).press();
        var child = (OptionsSubScreen) root.minecraft.gui.current;
        child.addOptions(); child.addFooter();
        return child;
    }
}
