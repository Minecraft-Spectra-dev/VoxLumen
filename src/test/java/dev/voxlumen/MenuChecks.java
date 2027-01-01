package dev.voxlumen;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.lang.invoke.MethodHandles;

/**
 * Exercise the released SettingsScreen, LibraryPrompts and LibraryDownloadScreen bytecode
 * with in-memory widgets, verifying both AGENTS.md strict two-level rules and Hyperion's
 * VoxMenus reflection contract. No Minecraft singleton or real option files are initialized.
 */
public final class MenuChecks {
    private static final List<String> PAGES = List.of(
            "upscaling", "performance", "shadows", "volumes", "materials",
            "waves", "sky", "fogBanks", "cloudLayers", "upperClouds", "exposure", "color");
    static Config saved;
    private static final Map<RuntimeLibraries.Pack, RuntimeLibraries.Status> downloads =
            new EnumMap<>(RuntimeLibraries.Pack.class);

    public static RuntimeLibraries.Status snapshot(RuntimeLibraries.Pack pack) {
        RuntimeLibraries.Status simulated = downloads.get(pack);
        return simulated == null ? RuntimeLibraries.snapshot(pack) : simulated;
    }

    private static final Map<RuntimeLibraries.Pack, Integer> sources = new EnumMap<>(RuntimeLibraries.Pack.class);
    private static CompletableFuture<Optional<Path>> picker;
    private static Path activePreset;

    public static Path path() { return activePreset; }
    public static CompletableFuture<Optional<Path>> choose(long window, boolean export) {
        require(window == 42, "Parent the system picker to the Minecraft window");
        return picker = new CompletableFuture<>();
    }

    public static CompletableFuture<Optional<Path>> pickLocalDllFileAsync(String title, String filter, String initial) {
        return picker = new CompletableFuture<>();
    }

    public static boolean openDirectory() { return false; }

    public static void startDownload(RuntimeLibraries.Pack pack, int preferred) {
        sources.put(pack,preferred);
        downloads.put(pack, new RuntimeLibraries.Status(RuntimeLibraries.State.DOWNLOADING, 2048, 8192,
                pack.resources.getFirst().fileName(), ""));
    }

    public static void cancelDownload(RuntimeLibraries.Pack pack) {
        downloads.put(pack, new RuntimeLibraries.Status(RuntimeLibraries.State.CANCELLED, 0, 0, "", ""));
    }
    public static Config current() { return saved; }
    public static boolean isApplied(Config value) { return value.equals(saved); }
    public static void apply(Config config) { saved = config; }
    // No native provider queries against the fake DLLs in this fixture.
    private static FsrVersion[] availableVersions = FsrVersion.values();
    public static FsrVersion[] choices() { return availableVersions.clone(); }
    public static String providerName(FsrVersion version) {
        return switch (version) {
            case FSR_2_3 -> "2.3.4";
            case FSR_3_1 -> "3.1.6";
            case FSR_4_1 -> "4.1.2*";
            default -> null;
        };
    }
    public static class CommonComponents {
        public static MutableComponent optionNameValue(Component name, Component value) {
            return name.copy().append(Component.literal(": ")).append(value);
        }
    }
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
        default MutableComponent copy() { return new MutableComponent(toString(), translationKey()); }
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
        final Queue<Runnable> queued = new ArrayDeque<>();
        public void schedule(Runnable r) { queued.add(r); }
        void runScheduled() { while (!queued.isEmpty()) queued.remove().run(); }
    }
    public static class LanguageManager { public String getSelected() { return "zh_cn"; } }
    public static class Window {
        public long handle() { return 42; }
        public int getGuiScale() { return 2; }
        public int getWidth() { return 3840; }
        public int getHeight() { return 2160; }
    }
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
        protected void addTitle() {}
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
        Tooltip tooltip;
        public void setTooltip(Tooltip tooltip) { this.tooltip = tooltip; }
        protected void extractTooltipForNextRenderPass(GuiGraphicsExtractor g) {}
        public boolean isFocused() { return focused; }
        public void setFocused(boolean f) { focused = f; }
    }
    public static class StringWidget extends AbstractWidget {
        public StringWidget(int width,int height,Component c,Font f) { setRectangle(width,height,0,0); setMessage(c); }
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
            public Builder width(int w) { button.w = w; button.h = 20; return this; }
            public Builder bounds(int x, int y, int w, int h) { return this; }
            public Builder tooltip(Component c) { return tooltip(Tooltip.create(c)); }
            public Builder tooltip(Tooltip t) { button.setTooltip(t); return this; }
            public Button build() { return button; }
        }
        void press() { action.onPress(this); }
    }
    public record Tooltip(Component message) {
        public static Tooltip create(Component c) {
            require(!c.getString().isBlank() && !c.getString().startsWith("hint."), "Empty or untranslated tooltip");
            return new Tooltip(c);
        }
    }
    public static class OptionInstance {
        public interface TooltipSupplier { Tooltip apply(Object value); }
    }
    public static class AbstractCycleButton extends AbstractWidget {
        public interface OnValueChange { void onValueChange(AbstractCycleButton widget, Object v); }
        public interface ValueListSupplier {
            List<?> getSelectedList();
            List<?> getDefaultList();
        }
        public static class Builder {
            Object[] values;
            ValueListSupplier choices;
            OptionInstance.TooltipSupplier hint = value -> null;
            public Builder withValues(Object... values) { this.values = values; return this; }
            public Builder withValues(ValueListSupplier choices) {
                this.choices = choices;
                values = choices.getDefaultList().toArray();
                return this;
            }
            public Builder withTooltip(OptionInstance.TooltipSupplier hint) { this.hint = hint; return this; }
        }
    }
    public static class CycleButton extends AbstractCycleButton {
        Object value;
        Object[] values;
        OnValueChange action;
        ValueListSupplier choices;
        java.util.function.Function<Object, Component> format;
        OptionInstance.TooltipSupplier hint;
        Component name;
        public static class Builder extends AbstractCycleButton.Builder {
            Object initial;
            boolean onlyValue;
            java.util.function.Function<Object, Component> format;
            public Builder displayOnlyValue() { onlyValue = true; return this; }
            public CycleButton create(int x, int y, int w, int h, Component label, OnValueChange action) {
                var b = new CycleButton();
                b.name = label; b.setMessage(label); b.value = initial; b.action = action; b.values = values; b.hint = hint;
                b.choices = choices;
                if (onlyValue) b.format = format;
                require(Arrays.asList(values).contains(initial), "Initial cycle value");
                b.setTooltip(hint.apply(initial));
                return b;
            }
        }
        public static Builder onOffBuilder(boolean initial) {
            var b = new Builder(); b.initial = initial; b.withValues(true, false); return b;
        }
        public static Builder builder(java.util.function.Function<Object, Component> fn, Object initial) {
            var b = new Builder(); b.initial = initial; b.format = fn; return b;
        }
        public void setValue(Object v) {
            if (choices != null) values = choices.getSelectedList().toArray();
            require(Arrays.asList(values).contains(v), "Unknown cycle value");
            value = v;
            setMessage(format == null ? name : format.apply(value));
            setTooltip(hint.apply(v));
        }
        void next() {
            if (!active) return;
            setValue(values[(Arrays.asList(values).indexOf(value) + 1) % values.length]);
            action.onValueChange(this, value);
        }
    }
    public abstract static class AbstractSliderButton extends AbstractWidget {
        protected double value;
        public AbstractSliderButton(int x, int y, int w, int h, Component c, double v) { value = v; }
        protected abstract void updateMessage();
        protected abstract void applyValue();
        void move(double v) { if (active) { value = v; applyValue(); updateMessage(); } }
    }
    public static class OptionsList {
        List<AbstractWidget> controls = new ArrayList<>();
        List<Component> headers = new ArrayList<>();
        int pairs;
        public void addHeader(Component c) { headers.add(c); }
        public void addBig(AbstractWidget w) { controls.add(w); }
        public void addSmall(AbstractWidget a, AbstractWidget b) {
            require(a.w==150 && b.w==150, "Two native columns");
            pairs++;
            controls.add(a); controls.add(b);
        }
    }
    public static class LinearLayout implements LayoutElement {
        List<Button> buttons = new ArrayList<>();
        List<LayoutElement> elements = new ArrayList<>();
        int spacing;
        public static LinearLayout vertical() { return new LinearLayout(); }
        public static LinearLayout horizontal() { return new LinearLayout(); }
        public LinearLayout spacing(int gap) { spacing = gap; return this; }
        public LayoutElement addChild(LayoutElement b) {
            elements.add(b);
            if (b instanceof Button button) buttons.add(button);
            return b;
        }
    }
    public static class HeaderAndFooterLayout {
        LinearLayout header, footer;
        int headerHeight;
        public void setHeaderHeight(int h) { headerHeight = h; }
        public LayoutElement addToHeader(LayoutElement row) { header=(LinearLayout)row; return row; }
        public LayoutElement addToFooter(LayoutElement row) { footer = (LinearLayout) row; return row; }
    }
    private static void require(boolean ok, String detail) { if (!ok) throw new AssertionError("Settings: " + detail); }
    static void run() throws Exception {
        var names = new Remapper() {
            public String map(String name) {
                if (name.equals("dev/voxlumen/SettingsScreen")) return "dev/voxlumen/WidgetTestScreen";
                if (name.equals("dev/voxlumen/SettingsScreen$ModelChoices"))
                    return "dev/voxlumen/WidgetTestScreen$ModelChoices";
                if (name.equals("dev/voxlumen/SettingsScreen$ReflexChoices"))
                    return "dev/voxlumen/WidgetTestScreen$ReflexChoices";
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
        defineRemapped("/dev/voxlumen/SettingsScreen$ModelChoices.class", names, true);
        defineRemapped("/dev/voxlumen/SettingsScreen$ReflexChoices.class", names, true);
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
                    if (Set.of("reconstruction", "toneMap").contains(key)) continue;
                    require(messages.has("voxlumen." + key) && !messages.get("voxlumen." + key).getAsString().isBlank(),
                            language + " missing label for " + key);
                }
                for(var mode:Config.AutoExposure.values()) {
                    String key="autoExposure."+mode.name().toLowerCase(Locale.ROOT);
                    require(messages.has("voxlumen."+key) && !messages.get("voxlumen."+key).getAsString().isBlank(),
                            language+" missing "+key);
                }
                require(messages.has("voxlumen.model"), language + " missing model label");
                for (var preset : DlssPreset.values()) require(messages.has(preset.key()), language + " missing " + preset.key());
                for (var version : FsrVersion.values()) require(messages.has(version.key()), language + " missing " + version.key());
            }
        }

        // Hyperion uses the descriptor verbatim when native pages have no section headers.
        var defaultProps = Config.defaults().properties();
        var options = new Options();
        var menuRoot = (OptionsSubScreen) hyperionPageCtor.newInstance(null, options, "", defaultProps.clone());
        menuRoot.addOptions(); menuRoot.addFooter();
        require(menuRoot.list.controls.size() == PAGES.size() && menuRoot.list.headers.isEmpty()
                && menuRoot.list.pairs == 6, "Six rows of two categories");
        var widgets = new LinkedHashMap<String, AbstractWidget>();
        var pageProperties = new ArrayList<List<String>>();
        for (int i = 0; i < PAGES.size(); i++) {
            String id = PAGES.get(i);
            var button = menuRoot.list.controls.get(i);
            require(button instanceof Button && button.tooltip == null
                    && button.getMessage().translationKey().equals("voxlumen.page." + id),
                    "Native category " + id);
            var sub = (OptionsSubScreen) hyperionPageCtor.newInstance(null, options, id, defaultProps.clone());
            sub.addOptions(); sub.addFooter();
            require(sub.layout.footer.buttons.size() == 1, "Single Back footer on " + id);
            require(sub.list.headers.isEmpty() && !sub.list.controls.isEmpty(), "Only settings on " + id);
            int start = widgets.size();
            for (var w : sub.list.controls) {
                String prop = property(w);
                if (prop.equals("model")) {
                    require(id.equals("upscaling") && !w.active && w instanceof CycleButton, "Native model control");
                    for (String name : List.of("dlssPreset", "rrPreset", "fsrVersion")) {
                        require(widgets.putIfAbsent(name, w) == null, "Duplicate model control " + name);
                    }
                    continue;
                }
                require(defaultProps.containsKey(prop) && widgets.putIfAbsent(prop, w) == null,
                        "Unknown or duplicate setting " + prop + " on " + id);
            }
            pageProperties.add(widgets.keySet().stream().skip(start).toList());
        }
        require(widgets.size() == 119 && new HashSet<>(widgets.values()).size() == 117
                && widgets.keySet().equals(defaultProps.stringPropertyNames()), "Every setting has a native control");
        widgets.forEach((key, widget) -> require(widget.tooltip == null, "Unexpected setting tooltip on " + key));
        var material = (CycleButton)widgets.get("materialMode");
        var glow = widgets.get("oreGlow");
        var style = widgets.get("parallaxMode");
        var depth = widgets.get("parallaxDepth");
        require(material.value == Config.MaterialMode.INTEGRATED && glow.active && !style.active && !depth.active,
                "Integrated PBR controls");
        material.next();
        require(material.value == Config.MaterialMode.LAB_PBR && !glow.active && style.active && depth.active,
                "LabPBR controls update in the open menu");
        material.next();
        require(material.value == Config.MaterialMode.INTEGRATED && glow.active && !style.active && !depth.active,
                "Cycle back to integrated PBR");
        JsonArray menus;
        try (var stream = MenuChecks.class.getResourceAsStream("/assets/voxlumen/hyperion/settings.json")) {
            require(stream != null,"Missing Hyperion menu");
            var schema = JsonParser.parseString(new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
                    .getAsJsonObject();
            menus = schema.getAsJsonArray("menus");
            require(schema.get("version").getAsInt()==1 && menus.size()==PAGES.size(), "Two-level Hyperion schema");
        }
        var bound = new HashSet<String>();
        for (int i = 0; i < menus.size(); i++) {
            String id = PAGES.get(i);
            var menu = menus.get(i).getAsJsonObject();
            require(id.equals(menu.get("id").getAsString())
                    && ("voxlumen.page." + id).equals(menu.get("label").getAsString()), "Hyperion category " + id);
            var groups = menu.getAsJsonArray("groups");
            require(groups.size() == 1 && groups.get(0).getAsJsonObject().get("label").getAsString().isEmpty(),
                    "Only direct controls on " + id);
            var actual = new ArrayList<String>();
            for (var option : groups.get(0).getAsJsonObject().getAsJsonArray("options"))
                actual.add(option.getAsJsonObject().get("property").getAsString());
            require(pageProperties.get(i).equals(actual), "Hyperion order on " + id + ": " + actual);
            checkSchemaPage(menu, widgets, bound);
        }
        require(bound.size() == 119 && widgets.isEmpty() && !bound.contains("radius"), "Every setting bound once");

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
            pRr.setProperty("frameGen", "OFF");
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
            require(((Component)field(rrPopup,"feedback")).translationKey().equals("voxlumen.lib.dialog.importedOne"),
                    "A single file uses its singular title");
            find(rrPopup, "lib.dialog.done").press();
            require(Minecraft.INSTANCE.gui.current == mockHyperionPanel, "Closing popup returned to Hyperion panel");

            // 2. Hyperion post-apply hook (works on title screen when PathRenderer is inactive)
            var pFg = rrCfg.properties();
            pFg.setProperty("frameGen", "FSR_FG");
            Config fgCfg = Config.parse(pFg);
            Screen titleAfterClose = new Screen(Component.literal("VideoSettings"));
            saved = fgCfg;
            onExternalApply.invoke(null, rrCfg, fgCfg);
            require(Minecraft.INSTANCE.gui.current == mockHyperionPanel, "Do not open a popup while the panel is closing");
            Minecraft.INSTANCE.gui.setScreen(titleAfterClose);
            Minecraft.INSTANCE.runScheduled();
            Screen postPopup = Minecraft.INSTANCE.gui.current;
            require(downloadScreenClass.isInstance(postPopup), "Hyperion external Apply opened post-apply download popup");
            postPopup.init();
            Files.write(dropDir.resolve("amd_fidelityfx_loader_vk.dll"), fakePe);
            Path fgDll = dropDir.resolve("amd_fidelityfx_framegeneration_vk.dll");
            Files.write(fgDll, fakePe);
            checkDialog(postPopup);
            postPopup.onFilesDrop(List.of(dropDir));
            awaitImport(postPopup, RuntimeLibraries.Pack.FSR_FG, tempLibDir);
            require(((Component)field(postPopup,"feedback")).translationKey().equals("voxlumen.lib.dialog.imported"),
                    "A directory import reports the number of files");
            find(postPopup, "lib.dialog.done").press();
            require(Minecraft.INSTANCE.gui.current == titleAfterClose, "Post-apply popup returned cleanly");

            // 3. Native SettingsScreen Apply popup + Skip & Apply (strict two-level menu)
            clearPrompts.invoke(null);
            var needsFsr = (Properties) props.clone();
            needsFsr.setProperty("upscaler", "FSR");
            needsFsr.setProperty("reconstruction", "QUALITY");
            needsFsr.setProperty("frameGen", "OFF");
            saved = Config.parse(needsFsr);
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
            Screen restored = root1.minecraft.gui.current;
            onPreviewChange.invoke(null, Minecraft.INSTANCE, rrCfg, saved);
            Minecraft.INSTANCE.runScheduled();
            require(Minecraft.INSTANCE.gui.current == restored, "A committed fallback is not a new live preview");
            onExternalApply.invoke(null, rrCfg, Config.parse(needsFsr));
            require(!Minecraft.INSTANCE.queued.isEmpty(), "Changed backend queued a fresh prompt");
            saved = rrCfg;
            Minecraft.INSTANCE.runScheduled();
            require(Minecraft.INSTANCE.gui.current == restored, "Do not open a stale queued prompt");
            saved = Config.parse(needsFsr);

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

            testSourceSelection(downloadScreenClass,root1);
            testTransfers(downloadScreenClass,root1);
            var insights = page(root1, "upscaling");
            var headerButton = insights.layout.header.buttons.getFirst();
            require(headerButton.message.translationKey().equals("voxlumen.lib.selection.missing"), "Missing selected runtime shown");
            headerButton.press();
            var picker=insights.minecraft.gui.current;
            require(downloadScreenClass.isInstance(picker), "Runtime utility opens without saving");
            picker.init(); checkDialog(picker);
            find(picker,"lib.dialog.btn.startDownload");
            testLocalActions(picker);
            require(Minecraft.INSTANCE.gui.current==insights && !insights.closed, "Utility returns to same draft");
            // 4. Populate all 6 vendor DLLs for the full 6-mode sweep.
            for (var pack : RuntimeLibraries.Pack.values()) {
                for (var res : pack.resources) {
                    Files.write(tempLibDir.resolve(res.fileName()), fakePe);
                }
            }
            RuntimeLibraries.refreshInstalled(List.of(RuntimeLibraries.Pack.values()), tempLibDir);
            clearPrompts.invoke(null);
            saved = Config.parse(props);

            testPresets(ctor, options, dropDir);
            testQuality(ctor,options);
            testExposureDraft(ctor,options,props);
            testHeatDraft(ctor,options);
            for (int i = 0; i < 6; i++) {
                var root = (OptionsSubScreen) ctor.newInstance(new Screen(), options);
                root.addOptions(); root.addFooter();
                require(root.list.controls.size() == PAGES.size() && root.layout.footer.buttons.size() == 3, "two-level menu root");
                var original = saved;
                int[] expectedCounts = {6, 14, 10, 10, 9, 10, 10, 7, 13, 6, 14, 8};
                for (int page = 0; page < PAGES.size(); page++) {
                    var child = page(root, page);
                    require(child.list.controls.size() == expectedCounts[page] && child.layout.footer.buttons.size() == 1,
                            "Page " + PAGES.get(page));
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
                require((saved.upscaler() == Upscaler.Backend.NATIVE) == (saved.reconstruction() == Reconstruction.NATIVE),
                        "Method and preset must agree");
                require(saved.frameGen() != original.frameGen(), "Change frame generation");
                require((saved.reflex() == original.reflex()) == (saved.frameGen() == FrameGen.Backend.FSR_FG),
                        "Only FSR frame generation locks the Reflex preference");
                require(saved.stageDebug() != original.stageDebug(), "Render stage debug toggle");
                require(saved.effects().progressive() != original.effects().progressive(), "Offline rendering toggle");
                require(saved.effects().offlineSamples() == 64 * (1 + Math.round(63*i/5.)), "Offline sample budget");
                if (saved.frameGen() == FrameGen.Backend.FSR_FG)
                    require(saved.frameGenMultiplier()==2, "FSR multiplier fixed to 2");
                if (saved.frameGen() == FrameGen.Backend.DLSS_FG)
                    require(saved.frameGenMultiplier()!=original.frameGenMultiplier(), "DLSS multiplier changed");
                require(saved.handLighting() != original.handLighting() && saved.firstPersonPlayer() != original.firstPersonPlayer()
                        && saved.stainedGlassTexture() != original.stainedGlassTexture(), "toggles");
                require(saved.shadowBlurStrength() == 40 * i && saved.celestialTilt() == 32 * i - 80, "orbit and shadow blur");
                require(saved.effects().rtao()!=original.effects().rtao() && saved.effects().aoStrength()==20*i
                        && saved.effects().aoRadius()==25+45*i, "Ambient occlusion controls");
                require(saved.effects().subsurfaceScattering()==40*i, "Subsurface scattering strength");
                var fog=saved.effects();
                require(fog.fogMode()==(original.effects().fogMode()+1)%3 &&
                        fog.fogDensity()==40*i && fog.fogCoverage()==20*i && fog.fogSpeed()==80*i &&
                        fog.fogHeight()==-64+Math.round(384*i/5.) && fog.fogThickness()==4+Math.round(156*i/5.)
                        && fog.fogSize()==16+48*i, "Fog bank controls");
                require(saved.materialMode()!=original.materialMode(), "Material mode cycle");
                require(saved.effects().oreGlow()==(saved.labPbr() ? original.effects().oreGlow() : 60*i),
                        "Ore glow only changes in integrated PBR");
                require(saved.parallaxMode()==(saved.labPbr() ? 1-original.parallaxMode() : original.parallaxMode())
                        && saved.parallaxDepth()==(saved.labPbr() ? 10*i : original.parallaxDepth()),
                        "Relief only changes in LabPBR");
                require(saved.volumetricFire()!=original.volumetricFire() && saved.enhancedLava()!=original.enhancedLava(),
                        "Toggle both heat settings");
                require(saved.rainPuddles() != original.rainPuddles() && saved.puddleDistance() == 1 + Math.round(31 * i / 5.0),
                        "Puddle toggle and distance");
                require(saved.water().enabled() != original.water().enabled() && saved.water().strength() == 40 * i, "waves");
                require(saved.water().interactionStrength() == 60 * i, "interaction range");
                require(saved.water().vanilla()!=original.water().vanilla(), "Vanilla water toggle");
                require(saved.clouds().enabled() != original.clouds().enabled() && saved.clouds().noiseDensity() == 20 * i, "noise");
                require(saved.clouds().coverage() == 20 * i && saved.clouds().shadows() == 20 * i, "cloud controls");
                var clouds=saved.clouds();
                require(clouds.cartoon()!=original.clouds().cartoon(), "Cartoon cloud toggle");
                require(clouds.high()!=original.clouds().high() && clouds.type()==(original.clouds().type()+1)%3
                        && clouds.highType()!=original.clouds().highType(),"Cloud types and upper switch");
                require(clouds.highCoverage()==20*i && clouds.highDensity()==40*i && clouds.highSpeed()==80*i
                        && clouds.highGap()==240+20*Math.round(168*i/5f),"Upper cloud sliders");
                require(saved.water().causticStrength() == 20 * i && saved.water().causticDispersion() == 40 * i,
                        "caustic and dispersion ranges");
                require(saved.volumes().equals(new Config.Volumes(!original.volumes().enabled(),
                        (original.volumes().quality() + 1) % 3, 8 + (int) Math.round(184 * i / 5.), 60 * i, 18 * i,
                        60 * i, 60 * i, 60 * i, 60 * i, 20 * i, 60 * i)), "Scattering controls");
                var lens = original.lens();
                require(saved.lens().equals(new Config.Lens(!lens.depthOfField(), !lens.autoFocus(),
                        1 + (int)Math.round(127 * i / 5.), 40 * i, !lens.catEye(), 20 * i)), "Focus and bokeh controls");
                var grading = saved.grading();
                require(grading.autoExposure().ordinal() == (original.grading().autoExposure().ordinal()+1)%6, "metering cycle");
                require(grading.toneMap().ordinal() == (original.grading().toneMap().ordinal() + 1) % Config.ToneMap.values().length, "tone mapper");
                require(grading.exposureTenths() == 16 * i - 40 && grading.contrast() == 50 + 20 * i && grading.saturation() == 40 * i, "grading sliders");
                require(grading.shadows() == 40 * i - 100 && grading.highlights() == 40 * i - 100, "tonal ranges");
                require(grading.temperature() == 40 * i - 100 && grading.tint() == 40 * i - 100 && grading.hue() == 72 * i - 180
                        && grading.vibrance() == 40 * i - 100, "color adjustments");
                require(grading.redGain() == 40 * i && grading.greenGain() == 40 * i && grading.blueGain() == 40 * i, "RGB sliders");
                require(saved.samples() != original.samples() && saved.denoise() != original.denoise(), "quality");
                require(saved.bounces()==1+Math.round(4*i/5.) && saved.specularBounces()==1+Math.round(7*i/5.),
                        "Diffuse and specular depth sliders");
                require(saved.memoryMiB()==128+128*Math.round(31*i/5.) && saved.dynamicQuads()==1024+1024*Math.round(127*i/5.),
                        "GPU budget sliders");
                require(saved.effects().cloudResolution()==50+20*i, "Cloud resolution slider");
                require(saved.effects().adaptiveRendering()!=original.effects().adaptiveRendering()
                        && saved.effects().restirGI()!=original.effects().restirGI()
                        && saved.effects().lightning()!=original.effects().lightning()
                        && saved.effects().precipitation()!=original.effects().precipitation(), "Rendering and weather controls");
                require(saved.leafCulling()!=original.leafCulling(), "Toggle adjacent leaf faces");
                var committed = saved;
                var second = (OptionsSubScreen) ctor.newInstance(new Screen(), options);
                second.addOptions(); second.addFooter();
                require(((CycleButton) page(second, "upscaling").list.controls.get(0)).value == saved.upscaler(), "reopen upscaler");
                require(((CycleButton) page(second, "upscaling").list.controls.get(1)).value == saved.reconstruction(), "reopen");
                var upscaling = page(second, "upscaling").list.controls;
                var model = (CycleButton)upscaling.get(2);
                require(switch (saved.upscaler()) {
                    case NATIVE -> !model.active;
                    case DLSS -> model.value == saved.dlssPreset();
                    case DLSS_RR -> model.value == saved.rrPreset();
                    case FSR -> model.value == saved.fsrVersion();
                }, "reopen backend model");
                require(((CycleButton) upscaling.get(3)).value == saved.frameGen(), "reopen frameGen");
                require(((CycleButton) upscaling.get(5)).value == saved.reflex().forGenerator(saved.frameGen()), "reopen reflex");
                var lighting = page(second, "shadows").list.controls;
                var materials = page(second, "materials").list.controls;
                var sky = page(second, "sky").list.controls;
                var volumes = page(second, "volumes").list.controls;
                require(materials.get(8) instanceof AbstractSliderButton && materials.get(8).text.endsWith(saved.effects().subsurfaceScattering()+"%"),
                        "Reopen subsurface scattering");
                require(((CycleButton)materials.get(0)).value == saved.materialMode()
                        && materials.get(1).active != saved.labPbr() && materials.get(1).text.endsWith(saved.effects().oreGlow()+"%")
                        && materials.get(2) instanceof CycleButton relief && relief.value.equals(saved.parallaxMode())
                        && relief.active == saved.labPbr() && materials.get(3).active == saved.labPbr()
                        && materials.get(3).text.endsWith(saved.parallaxDepth()+"%"), "Reopen material settings");
                require(lighting.get(0) instanceof AbstractSliderButton && lighting.get(0).text.endsWith(saved.shadowBlurStrength() + "%"), "reopen shadow blur");
                require(((CycleButton)lighting.get(2)).value.equals(saved.effects().rtao())
                        && lighting.get(3).text.endsWith(saved.effects().aoStrength()+"%")
                        && lighting.get(4).text.endsWith(saved.effects().aoRadius()+" cm"), "Reopen RTAO");
                var fogControls = page(second, "fogBanks").list.controls;
                require(fogControls.get(0) instanceof CycleButton mode && mode.value.equals(fog.fogMode())
                        && fogControls.get(3).text.endsWith("  "+fog.fogHeight()), "Reopen fog layer");
                require(sky.get(2).text.endsWith(saved.celestialTilt() + "°"), "reopen tilt");
                require(sky.get(6) instanceof CycleButton puddles && puddles.value.equals(saved.rainPuddles()) &&
                        sky.get(7) instanceof AbstractSliderButton range &&
                        range.text.endsWith("  " + saved.puddleDistance()), "reopen puddle settings");
                require(volumes.get(0) instanceof CycleButton shafts && shafts.value.equals(saved.volumes().enabled()) &&
                        volumes.get(1) instanceof CycleButton quality && quality.value.equals(saved.volumes().quality()) &&
                        volumes.get(2).text.endsWith("  " + saved.volumes().distance()), "reopen volumetric controls");
                for (int v = 3; v < 10; v++) require(volumes.get(v) instanceof AbstractSliderButton
                        && volumes.get(v).text.endsWith("%"), "Volume slider " + v);
                var waves = page(second, "waves").list.controls;
                require(((CycleButton) page(second, "cloudLayers").list.controls.get(2)).value.equals(clouds.cartoon()),
                        "Reopen cartoon clouds");
                require(((CycleButton)waves.get(2)).value.equals(saved.water().vanilla()), "reopen water style");
                require(waves.get(9) instanceof AbstractSliderButton && waves.get(9).text.endsWith(saved.volumes().water() + "%"),
                        "Water scattering slider");
                require(waves.get(3).text.endsWith(saved.water().strength() + "%") &&
                        waves.get(6).text.endsWith(saved.water().interactionStrength() + "%"), "reopen wave sliders");
                require(waves.get(7) instanceof AbstractSliderButton caustics &&
                        caustics.text.endsWith(saved.water().causticStrength() + "%") &&
                        waves.get(8) instanceof AbstractSliderButton dispersion &&
                        dispersion.text.endsWith(saved.water().causticDispersion() + "%"), "reopen caustic sliders");
                var exposure = page(second, "exposure").list.controls;
                var color = page(second, "color").list.controls;
                require(((CycleButton) exposure.get(0)).value == grading.toneMap(), "reopen tone mapper");
                require(((CycleButton) exposure.get(1)).value == grading.autoExposure(), "reopen auto exposure");
                require(exposure.get(2).text.endsWith(grading.exposureTenths() / 10.0 + " EV"), "exposure units");
                require(color.get(2).text.endsWith(grading.hue() + "°"), "hue units");
                require(color.get(7).text.endsWith(grading.blueGain() + "%"), "gain units");
                second.layout.footer.buttons.get(0).press();
                require(((CycleButton) page(second, "upscaling").list.controls.get(0)).value == Upscaler.Backend.NATIVE, "reset upscaler");
                require(((CycleButton) page(second, "upscaling").list.controls.get(1)).value == Reconstruction.NATIVE, "reset");
                require(((CycleButton) page(second, "upscaling").list.controls.get(3)).value == FrameGen.Backend.OFF, "reset frameGen");
                require(((CycleButton) page(second, "upscaling").list.controls.get(5)).value == Reflex.Mode.OFF, "reset reflex");
                require(page(second, "performance").list.controls.stream().anyMatch(w->w instanceof CycleButton c &&
                        c.name.translationKey().equals("voxlumen.leafCulling") && Boolean.FALSE.equals(c.value)), "Reset leaf culling");
                var defaultLight = page(second, "shadows").list.controls;
                var defaultSky = page(second, "sky").list.controls;
                require(((AbstractSliderButton) defaultLight.get(0)).value == .5, "reset shadow blur");
                require(((CycleButton)page(second, "fogBanks").list.controls.get(0)).value.equals(1), "Reset fog mode");
                require(((AbstractSliderButton) defaultSky.get(2)).value == 89.0/160.0, "reset tilt");
                require(((CycleButton) defaultSky.get(6)).value.equals(true)
                        && ((AbstractSliderButton) defaultSky.get(7)).value == 1, "reset puddles");
                var heat = page(second, "materials").list.controls;
                require(((CycleButton)heat.get(0)).value == Config.MaterialMode.INTEGRATED && heat.get(1).active
                        && !heat.get(2).active && !heat.get(3).active, "Reset materials");
                require(((AbstractSliderButton)heat.get(8)).value==.5, "Reset subsurface scattering");
                require(((CycleButton)heat.get(6)).value.equals(false) && ((CycleButton)heat.get(7)).value.equals(false),
                        "Reset fire and lava");
                var defaultsWater = page(second, "waves").list.controls;
                require(((CycleButton)defaultsWater.get(2)).value.equals(false), "reset vanilla water");
                require(defaultsWater.get(6).text.endsWith("209%"), "reset interaction");
                require(((AbstractSliderButton) defaultsWater.get(7)).value == .85 &&
                        ((AbstractSliderButton) defaultsWater.get(8)).value == .5, "reset caustics and dispersion");
                require(((CycleButton) page(second, "volumes").list.controls.get(0)).value.equals(true)
                        && defaultsWater.get(9).text.endsWith("100%"), "reset volumetric lighting");
                require(((CycleButton) page(second, "cloudLayers").list.controls.get(0)).value.equals(true), "reset clouds");
                require(((CycleButton) page(second, "cloudLayers").list.controls.get(2)).value.equals(false), "reset cartoon clouds");
                require(((CycleButton) page(second, "exposure").list.controls.get(0)).value == Config.ToneMap.REINHARD, "reset tone mapper");
                require(((CycleButton) page(second, "exposure").list.controls.get(1)).value == Config.AutoExposure.CENTER_WEIGHTED, "reset auto exposure");
                var resetLens = page(second, "exposure").list.controls;
                require(((CycleButton)resetLens.get(8)).value.equals(false) && resetLens.get(9).text.endsWith("100%")
                        && ((CycleButton)resetLens.get(10)).value.equals(true) && resetLens.get(11).text.endsWith("  6")
                        && ((CycleButton)resetLens.get(12)).value.equals(false) && resetLens.get(13).text.endsWith("70%"),
                        "reset lens controls");
                double[] resetGrading={.5,.53,.5,.5,.5,.5,.5,.47,.5,.5,.5,.5};
                var resetSliders = new ArrayList<>(page(second, "exposure").list.controls.subList(2, 6));
                resetSliders.addAll(page(second, "color").list.controls);
                for(int n=0;n<resetSliders.size();n++)
                    require(((AbstractSliderButton)resetSliders.get(n)).value==resetGrading[n],
                            "reset grading "+resetSliders.get(n).text);
                second.layout.footer.buttons.get(1).press();
                require(second.closed && committed == saved, "cancel");
            }
            var reset = (OptionsSubScreen) ctor.newInstance(new Screen(), options);
            reset.addOptions(); reset.addFooter();
            reset.layout.footer.buttons.getFirst().press();
            reset.layout.footer.buttons.getLast().press();
            require(saved.equals(Config.defaults()), "Restore all default controls, including memory budgets");
            System.out.println("  Settings PASS: 12 native categories, 118 controls, linked choices, runtime dialog, import and transfer states");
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
    private static Object field(Object instance, String name) throws ReflectiveOperationException {
        var f=instance.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(instance);
    }

    private static Object setting(Config cfg, String id) throws ReflectiveOperationException {
        Object value=cfg;
        for (String key : id.split("\\.")) value=value.getClass().getMethod(key).invoke(value);
        return value;
    }

    private static String property(AbstractWidget w) throws ReflectiveOperationException {
        if (w instanceof CycleButton cycle) {
            String name = cycle.name.translationKey();
            require(name.startsWith("voxlumen."), "Unexpected setting label " + name);
            return name.equals("voxlumen.mode") ? "reconstruction" : name.substring("voxlumen.".length());
        }
        require(w instanceof AbstractSliderButton, "Only toggles, choices and sliders allowed, got " + w.getClass());
        return (String)field(w, "key");
    }

    private static void checkSchemaPage(JsonObject menu, Map<String, AbstractWidget> widgets, Set<String> bound)
            throws ReflectiveOperationException {
        for (var group : menu.getAsJsonArray("groups")) {
            for (var entry : group.getAsJsonObject().getAsJsonArray("options")) {
                var option=entry.getAsJsonObject();
                String path=option.get("id").getAsString(), prop=option.get("property").getAsString();
                String kind=option.get("type").getAsString();
                require(bound.add(path) && option.get("preview").getAsBoolean(),"Missing preview or duplicate " + path);
                var w = widgets.remove(prop);
                require(w != null, "Unknown or duplicate property " + prop);
                require(!option.has("hint"), "Unexpected Hyperion setting hint for " + prop);
                var trials=new ArrayList<String>();
                if (w instanceof CycleButton cycle) {
                    String key=cycle.name.translationKey().substring("voxlumen.".length());
                    String binding = switch (prop) {
                        case "dlssPreset", "rrPreset", "fsrVersion" -> "model";
                        case "reconstruction" -> "mode";
                        default -> prop;
                    };
                    require(key.equals(binding), "Hyperion cycle binding " + prop);
                    Object[] values = switch (prop) {
                        case "dlssPreset" -> DlssPreset.choices(Upscaler.Backend.DLSS);
                        case "rrPreset" -> DlssPreset.choices(Upscaler.Backend.DLSS_RR);
                        case "fsrVersion" -> FsrVersion.values();
                        default -> cycle.values;
                    };
                    if (cycle.value instanceof Boolean) {
                        require(kind.equals("toggle"),"Toggle " + prop);
                        trials.addAll(List.of("true","false"));
                    } else {
                        var choices=option.getAsJsonArray("values");
                        require(kind.equals("choice") && choices.size()==values.length,"Choices " + prop);
                        for (int i=0; i<choices.size(); i++) {
                            var item=choices.get(i);
                            require(!item.isJsonObject() || !item.getAsJsonObject().has("hint"), "Unexpected choice hint " + prop);
                            String value=(item.isJsonObject() ? item.getAsJsonObject().get("value") : item).getAsString();
                            require(value.equals(values[i].toString()),"Choice mismatch " + prop + " " + value);
                            trials.add(value);
                        }
                        if (prop.equals("denoise"))
                            require(trials.equals(List.of("0","1","2","3","4")), "Denoiser preset IDs");
                    }
                } else {
                    require(w instanceof AbstractSliderButton && kind.equals("slider") && prop.equals(field(w,"key")),
                            "Hyperion slider binding " + prop);
                    for (var k : List.of("min","max","step","unit")) {
                        require(option.get(k).getAsString().equals(String.valueOf(field(w,k))), "Range " + prop + " " + k);
                    }
                    trials.add(option.get("min").getAsString());
                    trials.add(option.get("max").getAsString());
                }
                var p=Config.defaults().properties();
                for (var value : trials) {
                    p.setProperty(prop,value);
                    require(setting(Config.parse(p),path).toString().equals(value), "Config field " + path + " for " + prop);
                }
            }
        }
    }

    private static void testHeatDraft(java.lang.reflect.Constructor<?> ctor, Options options) throws Exception {
        for(int mask:new int[]{1,3,2,0}) {
            var root=(OptionsSubScreen)ctor.newInstance(new Screen(),options);
            root.addOptions();root.addFooter();
            var before=saved;
            var page=page(root, "materials");
            var fire=(CycleButton)page.list.controls.get(6);
            var lava=(CycleButton)page.list.controls.get(7);
            require(fire.value.equals(before.volumetricFire()) && lava.value.equals(before.enhancedLava()),
                    "Reopen fire and lava toggles");
            boolean wantFire=(mask&1)==0,wantLava=(mask&2)==0;
            if(wantFire!=before.volumetricFire())fire.next();
            if(wantLava!=before.enhancedLava())lava.next();
            page.onClose();
            require(saved==before,"Back applied heat settings");
            var pending=page(root, "materials");
            require(((CycleButton)pending.list.controls.get(6)).value.equals(wantFire) &&
                    ((CycleButton)pending.list.controls.get(7)).value.equals(wantLava),"Lost heat draft");
            pending.onClose();
            root.layout.footer.buttons.getLast().press();
            require(saved.volumetricFire()==wantFire && saved.enhancedLava()==wantLava,"Apply heat combination "+mask);
        }
    }

    private static void testExposureDraft(java.lang.reflect.Constructor<?> ctor, Options options, Properties props) throws Exception {
        var cancel=(OptionsSubScreen)ctor.newInstance(new Screen(),options);
        cancel.addOptions(); cancel.addFooter();
        var draft=page(cancel, "exposure");
        ((CycleButton)draft.list.controls.get(1)).next();
        var bias=(AbstractSliderButton)draft.list.controls.get(2);
        for(int step=-40;step<=40;step++) {
            bias.move((step+40)/80.);
            require(bias.text.endsWith(step/10.0+" EV"),"exposure step "+step);
        }
        draft.onClose();
        var reopened=page(cancel, "exposure");
        require(((CycleButton)reopened.list.controls.get(1)).value==Config.AutoExposure.SPOT
                && reopened.list.controls.get(2).text.endsWith("4.0 EV"),"Esc lost exposure draft");
        reopened.onClose();
        cancel.onClose();
        require(saved.equals(Config.parse(props)),"Esc applied exposure draft");
    }

    private static void testQuality(java.lang.reflect.Constructor<?> ctor, Options options) throws Exception {
        var original=saved;
        var root=(OptionsSubScreen)ctor.newInstance(new Screen(),options);
        root.addOptions();root.addFooter();
        var panel=page(root, "upscaling");
        var controls=panel.list.controls;
        CycleButton algorithm=(CycleButton)controls.get(0), preset=(CycleButton)controls.get(1),
                model=(CycleButton)controls.get(2), fg=(CycleButton)controls.get(3), mult=(CycleButton)controls.get(4);
        require(algorithm.value==Upscaler.Backend.NATIVE && preset.value==Reconstruction.NATIVE, "Native defaults");
        require(!model.active && model.text.endsWith("—"), "No model for native rendering");
        require(controls.stream().allMatch(w -> w.tooltip == null), "No descriptions for native settings");
        algorithm.next();
        require(algorithm.value==Upscaler.Backend.DLSS && preset.value==Reconstruction.QUALITY, "First DLSS choice");
        require(model.active && Arrays.equals(model.values, DlssPreset.choices(Upscaler.Backend.DLSS))
                && model.value==DlssPreset.AUTO, "DLSS model choices");
        model.next(); model.next();
        require(model.value==DlssPreset.K, "DLSS model K");
        require(algorithm.tooltip == null && preset.tooltip == null
                && !((StringWidget)field(panel, "estimate")).text.isBlank(), "Keep the render size without descriptions");
        require(!mult.active && fg.value==FrameGen.Backend.OFF, "No multiplier when generation is disabled");
        var reflex=(CycleButton)controls.get(5);
        require(reflex.active && reflex.value==Reflex.Mode.OFF && Arrays.equals(reflex.values, Reflex.Mode.values()),
                "Independent Reflex choices without frame generation");
        fg.next();
        require(reflex.active && reflex.value==Reflex.Mode.ON
                && Arrays.asList(reflex.values).equals(List.of(Reflex.Mode.ON, Reflex.Mode.ON_BOOST)),
                "DLSS requires Reflex without forcing Boost");
        fg.next(); reflex.next();
        require(!reflex.active && reflex.value==Reflex.Mode.OFF, "FSR frame generation disables Reflex");
        fg.next();
        require(reflex.active && reflex.value==Reflex.Mode.OFF, "Automatic activation preserves the original preference");
        fg.next(); reflex.next();
        require(reflex.value==Reflex.Mode.ON_BOOST, "Allow optional Boost during DLSS frame generation");
        reflex.next();
        require(reflex.value==Reflex.Mode.ON, "DLSS cycles back to On without passing Off");
        reflex.next(); fg.next(); fg.next();
        require(reflex.value==Reflex.Mode.ON_BOOST && reflex.active, "Restore explicit Boost after FSR");
        reflex.next();
        fg.next(); mult.next(); mult.next();
        require(mult.active && mult.value.equals(4), "DLSS can select 4x");
        fg.next();
        require(!mult.active && mult.value.equals(2), "FSR cannot select 3x or 4x");
        fg.next(); fg.next();
        require(mult.active && mult.value.equals(4), "Restore DLSS multiplier");
        preset.next(); preset.next();
        require(preset.value==Reconstruction.PERFORMANCE, "Select performance");
        algorithm.next();
        require(model.active && Arrays.equals(model.values, DlssPreset.choices(Upscaler.Backend.DLSS_RR))
                && model.value==DlssPreset.AUTO, "RR has separate models");
        model.next();
        availableVersions = new FsrVersion[]{FsrVersion.AUTO, FsrVersion.FSR_2_3, FsrVersion.FSR_4_1};
        algorithm.next();
        require(model.active && Arrays.equals(model.values, availableVersions)
                && model.value==FsrVersion.AUTO, "Only installed FSR providers are selectable");
        model.next();
        require(model.text.endsWith("2.3.4"), "Provider patch number");
        model.next();
        require(model.text.endsWith("4.1.2*"), "Preserve driver override marker");
        algorithm.next();
        require(algorithm.value==Upscaler.Backend.NATIVE && preset.value==Reconstruction.NATIVE,"Native method turns off reconstruction");
        algorithm.next();
        require(algorithm.value==Upscaler.Backend.DLSS && preset.value==Reconstruction.PERFORMANCE
                && model.value==DlssPreset.K,"Restore preset and model");
        preset.next(); preset.next();
        require(algorithm.value==Upscaler.Backend.NATIVE && preset.value==Reconstruction.NATIVE,"Native preset updates method");
        preset.next();
        require(algorithm.value==Upscaler.Backend.DLSS && preset.value==Reconstruction.DLAA
                && model.value==DlssPreset.K, "DLAA shares the DLSS model");
        panel.onClose();
        var again=page(root, "upscaling");
        require(((CycleButton)again.list.controls.get(4)).value.equals(4),"Reopen shared draft");
        ((CycleButton)again.list.controls.get(3)).next(); // FSR FG hides the DLSS multiplier
        ((CycleButton)again.list.controls.get(0)).next(); // RR
        require(((CycleButton)again.list.controls.get(2)).value==DlssPreset.D, "Restore RR model across pages");
        var mode=(CycleButton)again.list.controls.get(1);
        for (int i=0; i<5; i++) mode.next(); // Native hides the active algorithm
        require(mode.value==Reconstruction.NATIVE,"Switch to Native before leaving");
        again.onClose();
        page(root, "performance").onClose();
        var returned=page(root, "upscaling");
        var gen=(CycleButton)returned.list.controls.get(3);
        gen.next(); gen.next();
        require(((CycleButton)returned.list.controls.get(4)).value.equals(4),"Keep hidden DLSS multiplier across pages");
        ((CycleButton)returned.list.controls.get(1)).next();
        require(((CycleButton)returned.list.controls.get(0)).value==Upscaler.Backend.DLSS_RR,"Keep hidden algorithm across pages");
        availableVersions = new FsrVersion[]{FsrVersion.AUTO};
        ((CycleButton)returned.list.controls.getFirst()).next();
        var version=(CycleButton)returned.list.controls.get(2);
        require(!version.active && version.value==FsrVersion.AUTO, "No installed FSR providers");
        availableVersions = FsrVersion.values();
        ((CycleButton)returned.list.controls.getFirst()).next();
        for (int i=0; i<3; i++) ((CycleButton)returned.list.controls.getFirst()).next();
        require(version.value==FsrVersion.FSR_4_1, "Keep the saved version while a provider is absent");
        gen.next();
        returned.onClose();
        root.layout.footer.buttons.getFirst().press();
        var reset=page(root, "upscaling");
        require(((CycleButton)reset.list.controls.get(3)).value==FrameGen.Backend.OFF
                && ((CycleButton)reset.list.controls.get(4)).value.equals(2),"Reset restores the default generation profile");
        require(((CycleButton)reset.list.controls.get(0)).value==Upscaler.Backend.NATIVE, "Reset returns to Native");
        ((CycleButton)reset.list.controls.get(1)).next();
        require(((CycleButton)reset.list.controls.get(0)).value==Upscaler.Backend.DLSS,"Reset clears hidden algorithm");
        require(((CycleButton)reset.list.controls.get(2)).value==DlssPreset.AUTO, "Reset clears custom DLSS model");
        reset.onClose();
        root.onClose();
        require(saved==original,"Closing root discards all linked edits");
        var choices=new QualityDraft(Upscaler.Backend.FSR, Reconstruction.BALANCED,FrameGen.Backend.OFF,2);
        require(choices.estimate(3840,2160).equals(new RenderSize(2259,1271)), "FSR Balanced estimate");
    }

    private static void testPresetFormat() throws Exception {
        String sample;
        try (var in = MenuChecks.class.getResourceAsStream("/presets/voxlumen-v1.properties")) {
            require(in != null, "Missing frozen v1 preset");
            sample = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
        var expected = new Properties();
        expected.load(new java.io.StringReader(sample));
        require("1".equals(expected.remove("voxlumen.presetVersion")) && expected.size() == 95, "Frozen v1 settings");
        var loaded = PresetFormat.decode(sample, Config.defaults());
        expected.remove("shadowWidth");
        expected.remove("sunShadowSmoothing");
        expected.setProperty("shadowBlurStrength", "60");
        require(loaded.shadowBlurStrength() == 60 &&
                PresetFormat.decode("voxlumen.presetVersion=1\nshadowWidth=76\nsunShadowSmoothing=100\n", loaded)
                        .shadowBlurStrength() == 175,
                "Legacy shadow settings migrate before preset merge");
        var gi = PresetFormat.decode("voxlumen.presetVersion=1\nrestirGI=true\n", loaded);
        require(!loaded.effects().restirGI() && gi.effects().restirGI()
                && PresetFormat.decode(sample, gi).effects().restirGI()
                && PresetFormat.decode(PresetFormat.encode(gi), loaded).equals(gi), "Spatial GI preset compatibility");
        var ao=PresetFormat.decode("voxlumen.presetVersion=1\nrtao=false\naoStrength=32\naoRadius=155\n", loaded);
        require(!ao.effects().rtao() && ao.effects().aoStrength()==32 && ao.effects().aoRadius()==155
                && PresetFormat.decode(sample,ao).equals(ao)
                && PresetFormat.decode(PresetFormat.encode(ao),loaded).equals(ao), "RTAO preset compatibility");
        var mirrors = PresetFormat.decode("specularBounces=6", loaded);
        var offline = PresetFormat.decode("progressive=true", loaded);
        require(offline.effects().progressive() && offline.effects().offlineSamples()==1024,
                "Older presets inherit the offline sample budget");
        require(loaded.specularBounces()==3 && mirrors.specularBounces()==6 && mirrors.bounces()==loaded.bounces()
                && PresetFormat.decode(sample, mirrors).equals(mirrors)
                && PresetFormat.decode(PresetFormat.encode(mirrors), loaded).equals(mirrors), "Reflection preset compatibility");
        var customLens = PresetFormat.decode("voxlumen.presetVersion=1\ndepthOfField=true\ncatEye=true\n"
                + "dofStrength=132\ncatEyeStrength=75\nautoFocus=false\nfocusDistance=23\n", loaded);
        require(customLens.lens().equals(new Config.Lens(true,false,23,132,true,75))
                && PresetFormat.decode(sample, customLens).lens().equals(customLens.lens())
                && PresetFormat.decode(PresetFormat.encode(customLens), loaded).equals(customLens), "Lens preset compatibility");
        var actual = loaded.properties();
        require("false".equals(expected.remove("labPbr")) && !loaded.labPbr() && !actual.containsKey("labPbr"),
                "Frozen v1 switch migrates to integrated PBR");
        var lab = PresetFormat.decode("voxlumen.presetVersion=1\nlabPbr=true", loaded);
        require(lab.labPbr() && PresetFormat.decode("labPbr=false", lab).equals(loaded), "Legacy partial material presets");
        require(PresetFormat.decode("labPbr=false\nmaterialMode=LAB_PBR", loaded).equals(lab),
                "Explicit material mode takes priority");
        try {
            PresetFormat.decode("labPbr=typo", loaded);
            throw new AssertionError("Invalid legacy material switch accepted");
        } catch (IllegalArgumentException rejected) { /* Import remains strict. */ }
        for (String key : expected.stringPropertyNames())
            require(expected.getProperty(key).equals(actual.getProperty(key)), "Lost v1 value " + key);
        var locale = Locale.getDefault(Locale.Category.FORMAT);
        String encoded;
        try {
            Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("ar-EG"));
            encoded = PresetFormat.encode(loaded);
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, locale);
        }
        require(encoded.equals(PresetFormat.encode(loaded)) && encoded.startsWith("# VoxLumen preset\nvoxlumen.presetVersion=1\n"),
                "Stable, locale-independent export");
        require(PresetFormat.decode(encoded, Config.defaults()).equals(loaded), "Full preset round trip");
        String partial = "\uFEFFvoxlumen.presetVersion=1\r\nexposureTenths=7\r\nunknownOption=ignored\r\n";
        var merged = PresetFormat.decode(partial, loaded);
        actual.setProperty("exposureTenths", "7");
        require(merged.properties().equals(actual), "Missing options preserve the draft");
        var linked = PresetFormat.decode("voxlumen.presetVersion=1\nupscaler=FSR\n", Config.defaults());
        require(linked.upscaler() == Upscaler.Backend.FSR && linked.reconstruction() == Reconstruction.QUALITY,
                "Partial preset keeps resolution and algorithm linked");
    }

    private static void testPresets(java.lang.reflect.Constructor<?> ctor, Options options, Path dir) throws Exception {
        testPresetFormat();
        var original = saved;
        activePreset = dir.resolve("voxlumen.properties");
        original.write(activePreset);
        String activeText = Files.readString(activePreset);
        var root = (OptionsSubScreen)ctor.newInstance(new Screen(),options);
        Minecraft.INSTANCE.gui.setScreen(root);
        root.init(320,240);
        root.addTitle(); root.addOptions(); root.addFooter();
        var header = root.layout.header;
        var row = (LinearLayout)header.elements.get(1);
        require(row.buttons.size() == 4 && row.buttons.stream().mapToInt(b -> b.w).sum() + row.spacing * 3 <= 310
                && ((StringWidget)header.elements.getFirst()).h + 2 * header.spacing + row.buttons.getFirst().h
                + ((StringWidget)header.elements.getLast()).h <= root.layout.headerHeight, "File header fits 320px menu");
        var load = row.buttons.get(2);
        var save = row.buttons.getLast();
        require(((StringWidget)field(root, "fileStatus")).text.isEmpty() && row.buttons.stream().allMatch(b -> b.tooltip == null),
                "No preset descriptions in the idle header");
        require(load.message.translationKey().equals("voxlumen.preset.import") &&
                save.message.translationKey().equals("voxlumen.preset.export"), "Import/export header");
        var draft = (Properties)field(root, "draft");
        var files = (PresetTransfer)field(root, "files");
        var folder = dir.resolve("voxlumen/presets");
        var custom = folder.resolve("Custom.properties");
        var high = folder.resolve("VoxLumen-preset-Higt.properties");
        var low = folder.resolve("VoxLumen-preset-Low.properties");
        var local = List.of(high, low, custom);
        require(BuiltinPreset.listing(List.of(), false).equals(List.of(BuiltinPreset.HIGH.entry, BuiltinPreset.LOW.entry))
                && BuiltinPreset.listing(local, false).equals(List.of(BuiltinPreset.HIGH.entry, BuiltinPreset.LOW.entry, custom))
                && BuiltinPreset.listing(local, true).equals(List.of(custom)), "Built-ins only appear once, for import");
        Files.createDirectories(folder);
        try {
            Files.writeString(high, "samples=4");
            Files.writeString(low, "samples=4");
            for (Path target : List.of(high, low, folder.resolve("voxlumen-PRESET-high"),
                    folder.resolve("VOXLUMEN-PRESET-LOW.PROPERTIES"), folder.resolve("sub/../VoxLumen-preset-High.properties"))) {
                save.press();
                picker.complete(Optional.of(target));
                awaitPreset(root, files, "readOnly");
                files.confirm(true);
                require(!files.busy() && !files.confirming(), "Never offer to replace a built-in");
            }
            require(Files.readString(high).equals("samples=4") && Files.readString(low).equals("samples=4"),
                    "Original copies survive exports");
            for (var preset : BuiltinPreset.values()) {
                var button = row.buttons.get(preset.ordinal());
                require(button.message.translationKey().equals("voxlumen." + preset.key), "Built-in header");
                button.press();
                awaitPreset(root, files, "imported");
                var loaded = Config.parse(draft);
                if (preset == BuiltinPreset.LOW)
                    require(loaded.upscaler() == Upscaler.Backend.FSR && loaded.reconstruction() == Reconstruction.PERFORMANCE
                            && loaded.frameGen() == FrameGen.Backend.OFF && loaded.denoise() == 2 && loaded.bounces() == 2,
                            "Low uses FSR Performance and strong denoising without frame generation");
                require(loaded.equals(preset.load()) && loaded.samples() == (preset == BuiltinPreset.HIGH ? 2 : 1)
                        && !loaded.effects().restirGI()
                        && loaded.specularBounces() == 3 && loaded.materialMode() == Config.MaterialMode.INTEGRATED
                        && loaded.effects().cloudResolution() == (preset == BuiltinPreset.HIGH ? 150 : 90)
                        && saved == original, "Read-only presets load from the JAR into the draft");
            }
            draft.putAll(original.properties());
        } finally {
            Files.deleteIfExists(high);
            Files.deleteIfExists(low);
            Files.delete(folder);
            Files.delete(folder.getParent());
        }
        load.press();
        require(!save.active && !row.buttons.getFirst().active && !root.layout.footer.buttons.getLast().active,
                "No concurrent file operations or apply");
        picker.complete(Optional.empty());
        root.tick();
        require(files.message().equals("drop") && save.active && saved == original, "Cancel file picker");
        Path input = dir.resolve("天空预设.PROPERTIES");
        Files.writeString(input, "\uFEFFexposureTenths=-7\nupscaler=FSR\nreconstruction=BALANCED\ncloudNoiseDensity=220\nfutureKey=ignored");
        // Reopening Quality must discard hidden choices from before a drag on a child page.
        var quality = page(root, "upscaling");
        quality.onFilesDrop(List.of(input));
        require(Minecraft.INSTANCE.gui.current == root, "Drop on a child returns to the shared draft");
        awaitPreset(root, files, "imported");
        var edited = Config.parse(draft);
        require(edited.clouds().noiseDensity()==100, "Clamp legacy cloud noise when importing a preset");
        require(edited.grading().exposureTenths() == -7 && edited.memoryMiB() == original.memoryMiB()
                && !draft.containsKey("futureKey") && saved == original, "Partial preset preserves unmentioned settings");
        quality = page(root, "upscaling");
        require(((CycleButton)quality.list.controls.get(0)).value == Upscaler.Backend.FSR &&
                ((CycleButton)quality.list.controls.get(1)).value == Reconstruction.BALANCED, "Refresh linked draft");
        quality.onClose();
        Path output = dir.resolve("导出.properties");
        save.press();
        picker.complete(Optional.of(dir.resolve("导出")));
        awaitPreset(root, files, "exported");
        var exported = new Properties();
        try (var reader = Files.newBufferedReader(output)) { exported.load(reader); }
        require("1".equals(exported.remove("voxlumen.presetVersion")) && !activeText.contains("voxlumen.presetVersion"),
                "Only exports have format metadata");
        require(exported.equals(edited.properties()) && saved == original, "Export includes pending changes only");
        String firstExport = Files.readString(output);
        Files.writeString(output, "existing file");
        for (boolean replace : List.of(false, true)) {
            save.press();
            picker.complete(Optional.of(output));
            awaitPreset(root, files, "confirm");
            require(Files.readString(output).equals("existing file") && save.message.translationKey().equals("voxlumen.preset.replace"),
                    "No overwrite before explicit confirmation");
            (replace ? save : load).press();
            awaitPreset(root, files, replace ? "exported" : "drop");
            require(Files.readString(output).equals("existing file") != replace, "Honor overwrite choice");
        }
        save.press();
        picker.complete(Optional.of(activePreset));
        require(Files.readString(output).equals(firstExport), "Repeat exports must be byte-identical");
        awaitPreset(root, files, "protected");
        require(Files.readString(activePreset).equals(activeText), "Never bypass Apply by exporting to live config");
        root.onFilesDrop(List.of(input, output));
        awaitPreset(root, files, "invalid");
        String headerV1 = "voxlumen.presetVersion=1\n";
        Files.writeString(input, "voxlumen.presetVersion=999\nexposureTenths=20\n");
        root.onFilesDrop(List.of(input));
        awaitPreset(root, files, "unsupported");
        require(Config.parse(draft).equals(edited) && saved == original, "A newer format must leave the draft intact");
        for (String contents : List.of(headerV1, headerV1 + "unknownOption=1", headerV1 + "specularBounces=9",
                headerV1 + "exposureTenths=20\nsamples=3", headerV1 + "cloudNoiseDensity=101",
                headerV1 + "samples=2\nsamples=4", headerV1 + headerV1 + "samples=2",
                "voxlumen.presetVersion=bad\nsamples=4", "", "unrelated=true", "radius=8\ncloudQuality=no", "handLighting=yes",
                "radius=10000", "cloudNoiseDensity=401", "samples=3", "exposureTenths=\\uZZZZ", "#".repeat(131073))) {
            Files.writeString(input, contents);
            root.onFilesDrop(List.of(input));
            awaitPreset(root, files, contents.length() > 131072 ? "tooLarge" : "invalid");
            require(Config.parse(draft).equals(edited), "Invalid import cannot partially change draft");
        }
        load.press();
        root.onClose();
        picker.complete(Optional.of(activePreset));
        root.tick();
        require(!files.busy() && Config.parse(draft).equals(edited) && saved == original, "Esc discards a pending picker");
        var other = (OptionsSubScreen)ctor.newInstance(new Screen(), options);
        Minecraft.INSTANCE.gui.setScreen(other);
        other.addTitle(); other.addOptions(); other.addFooter();
        ((Button)field(other, "loadPreset")).press();
        picker.complete(Optional.of(output));
        awaitPreset(other, (PresetTransfer)field(other, "files"), "imported");
        require(saved == original, "No implicit Apply on import");
        other.layout.footer.buttons.getLast().press();
        require(saved.equals(edited), "Apply imported settings");
        saved = original;
        activePreset = null;
        picker = null;
    }

    private static void awaitPreset(OptionsSubScreen root, PresetTransfer files, String expected) throws Exception {
        long end = System.nanoTime() + 5_000_000_000L;
        while (files.busy() && System.nanoTime() < end) {
            root.tick();
            if (files.busy()) Thread.sleep(2);
        }
        var status = (StringWidget)field(root, "fileStatus");
        require(!files.busy() && files.message().equals(expected) && (expected.equals("drop")
                ? status.text.isEmpty() : status.message.translationKey().equals("voxlumen.preset." + expected)),
                "Expected preset feedback " + expected + " but got " + files.message());
    }

    private static void testLocalActions(Screen dialog) throws Exception {
        find(dialog,"lib.dialog.openFolder").press();
        require(((Component)field(dialog,"feedback")).translationKey().equals("voxlumen.lib.dialog.folderFailed"),
                "Opening a missing directory shows feedback");
        find(dialog,"lib.dialog.browse").press();
        require(!findImportButton(dialog).active, "Block duplicate file pickers");
        picker.completeExceptionally(new java.io.IOException("Missing native picker"));
        dialog.tick();
        require(((Component)field(dialog,"feedback")).translationKey().equals("voxlumen.lib.dialog.pickerFailed"),
                "A failed native picker should suggest drag and drop");
        find(dialog,"lib.dialog.browse").press();
        picker.complete(Optional.empty());
        dialog.tick();
        require(field(dialog,"feedback")==null && findImportButton(dialog).active,"Cancelling the file picker is not an error");
        find(dialog,"lib.dialog.browse").press();
        dialog.onClose();
        picker.complete(Optional.of(Path.of("test.dll")));
        dialog.tick();
        require(field(dialog,"importing")==null && field(dialog,"feedback")==null,"Discard file picker results after leaving");
        picker = null;
    }

    private static void testSourceSelection(Class<?> type, Screen parent) throws Exception {
        var factory=type.getDeclaredMethod("forSelection",Screen.class,List.class);
        factory.setAccessible(true);
        var nvidia=RuntimeLibraries.Vendor.NVIDIA;
        var selected=List.of(RuntimeLibraries.Pack.DLSS,RuntimeLibraries.Pack.DLSS_FG);
        int previous=RuntimeLibraries.sourceIndex(nvidia);
        try {
            RuntimeLibraries.setSourceIndex(nvidia,3); // CNB works only with SR
            for (var pack : selected) downloads.put(pack, new RuntimeLibraries.Status(RuntimeLibraries.State.MISSING,0,0,"",""));
            Screen dialog=(Screen)factory.invoke(null,parent,selected);
            Minecraft.INSTANCE.gui.setScreen(dialog);
            dialog.init(320,240);
            find(dialog,"lib.dialog.downloadAll").press();
            require(sources.size()==2 && sources.values().stream().allMatch(index -> index==0),
                    "SR and FG must both use the displayed common source");
            find(dialog,"lib.dialog.cancelAll").press();
            require(RuntimeLibraries.sourceIndex(nvidia)==3,"Opening a different dialog preserves SR preference");
            find(dialog,"lib.dialog.source").press();
            find(dialog,"lib.dialog.downloadAll").press();
            require(sources.values().stream().allMatch(index -> index==1),"Source cycle matches the displayed list");
            dialog.onClose();
        } finally {
            RuntimeLibraries.setSourceIndex(nvidia,previous);
            downloads.clear();
            sources.clear();
        }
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
        } finally { downloads.clear(); sources.clear(); }

        for (int n=1;n<=5;n++) {
            for (boolean toolbar : new boolean[]{false,true}) {
                for (int[] size : List.of(new int[]{260,170},new int[]{320,240},new int[]{427,240},new int[]{800,450},new int[]{1920,1080})) {
                    LibraryLayout b=LibraryLayout.fit(size[0],size[1],n,toolbar,false);
                    require(b.px(b.x())>=0 && b.px(b.y())>=0 && b.px(b.x()+b.width())<=size[0] &&
                            b.px(b.y()+b.height())<=size[1], "Popup fits the scaled viewport");
                    require(b.row(n-1)+20<=b.toolsY() && b.toolsY()+(toolbar?20:0)<=b.noticeY() &&
                            b.noticeY()+9<=b.footerY() && b.footerY()+20<=b.y()+b.height(),"Popup rows never collide");
                    if (!toolbar) {
                        var done=LibraryLayout.fit(size[0],size[1],n,false,true);
                        require(done.height()<b.height() && done.row(n-1)+20<=done.footerY() &&
                                done.footerY()+20<=done.y()+done.height(),"Compact completion footer");
                    }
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
        if (mockConfig || resource.endsWith("/LibraryDownloadScreen.class") || resource.endsWith("/LibraryPrompts.class")) {
            visitor = new ClassVisitor(Opcodes.ASM9, visitor) {
                @Override public MethodVisitor visitMethod(int acc, String n, String descriptor, String sig, String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9, super.visitMethod(acc, n, descriptor, sig, exceptions)) {
                        @Override public void visitMethodInsn(int op, String owner, String m, String desc, boolean itf) {
                            if (owner.equals("dev/voxlumen/FsrVersion") && m.equals("choices"))
                                owner = "dev/voxlumen/MenuChecks";
                            if (owner.equals("dev/voxlumen/FsrVersion") && m.equals("providerName")) {
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, "dev/voxlumen/MenuChecks", m,
                                        "(Ldev/voxlumen/FsrVersion;)Ljava/lang/String;", false);
                                return;
                            }
                            if (owner.equals("dev/voxlumen/RuntimeLibraries") &&
                                    (m.equals("startDownload") || m.equals("cancelDownload") || m.equals("snapshot")
                                            || m.equals("pickLocalDllFileAsync") || m.equals("openDirectory"))) {
                                owner = "dev/voxlumen/MenuChecks";
                            }
                            if (owner.equals("dev/voxlumen/PresetPicker") && m.equals("choose"))
                                owner = "dev/voxlumen/MenuChecks";
                            if (owner.equals("dev/voxlumen/Config") &&
                                    (m.equals("current") || m.equals("apply") || m.equals("isApplied") || m.equals("path")))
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
    private static OptionsSubScreen page(OptionsSubScreen root, String id) {
        return page(root, PAGES.indexOf(id));
    }

    private static OptionsSubScreen page(OptionsSubScreen root, int index) {
        ((Button) root.list.controls.get(index)).press();
        var child = (OptionsSubScreen) root.minecraft.gui.current;
        child.addTitle(); child.addOptions(); child.addFooter(); child.repositionElements();
        return child;
    }
}
