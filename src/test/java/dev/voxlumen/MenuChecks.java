package dev.voxlumen;

import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;
import java.util.*;
import java.lang.invoke.MethodHandles;

/**
 * Exercise the released SettingsScreen bytecode and its button lambdas with in-memory widgets.
 * No Minecraft singleton, game directories or real option files are initialized.
 */
public final class MenuChecks {
    static Config saved;
    public static Config current() { return saved; }
    public static void apply(Config config) { saved=config; }
    public interface Component {
        static MutableComponent empty() { return new MutableComponent(""); }
        static MutableComponent literal(String text) { return new MutableComponent(text); }
        static MutableComponent translatableWithFallback(String key,String text) { return literal(text); }
        static MutableComponent translatableWithFallback(String key,String text,Object... args) {
            return literal(args.length==0?text:text.formatted(args));
        }
        default MutableComponent copy() { return literal(toString()); }
    }
    public static final class MutableComponent implements Component {
        private String value;
        public MutableComponent(String value) { this.value=value; }
        public MutableComponent withColor(int color) { return this; }
        public MutableComponent append(Component other) { value+=other; return this; }
        @Override public String toString() { return value; }
    }
    public static class Screen {}
    public static class Options {}
    public static class Font {}
    public static class Gui {
        Screen current;
        public void setScreen(Screen next){current=next;}
    }
    public static class Minecraft {
        public static Minecraft getInstance(){return new Minecraft();}
        public LanguageManager getLanguageManager(){return new LanguageManager();}
        public final Gui gui=new Gui();
        public Window getWindow(){return new Window();}
    }
    public static class LanguageManager { public String getSelected(){return "zh_cn";} }
    public static class Window { public int getWidth(){return 3840;} public int getHeight(){return 2160;} }
    public abstract static class OptionsSubScreen extends Screen {
        protected OptionsList list=new OptionsList();
        protected HeaderAndFooterLayout layout=new HeaderAndFooterLayout();
        protected Minecraft minecraft=new Minecraft();
        protected Font font=new Font();
        boolean closed;
        protected final Options options;
        final Screen parent;
        public OptionsSubScreen(Screen previous,Options options,Component title) { this.options=options;parent=previous; }
        protected abstract void addOptions();
        protected abstract void addFooter();
        protected void repositionElements() {}
        public void onClose() { closed=true; minecraft.gui.setScreen(parent); }
    }
    public interface LayoutElement {}
    public static class AbstractWidget implements LayoutElement {
        String text="";
        public void setMessage(Component message) { text=message.toString(); }
        public void setTooltip(Tooltip tooltip) {}
    }
    public static class Button extends AbstractWidget {
        public interface OnPress { void onPress(Button b); }
        private OnPress action;
        public static Builder builder(Component message,OnPress onPress) {
            var builder=new Builder();
            builder.button.setMessage(message); builder.button.action=onPress;
            return builder;
        }
        public static class Builder {
            private final Button button=new Button();
            public Builder width(int w) {return this;}
            public Builder tooltip(Component c) {return this;}
            public Button build(){return button;}
        }
        void press(){ action.onPress(this); }
    }
    public static class Tooltip { public static Tooltip create(Component c){return new Tooltip();} }
    public static class OptionInstance {
        public interface TooltipSupplier { Tooltip apply(Object value); }
    }
    public static class AbstractCycleButton extends AbstractWidget {
        public interface OnValueChange { void onValueChange(AbstractCycleButton widget,Object v); }
        public static class Builder {
            Object[] values;
            OptionInstance.TooltipSupplier hint;
            public Builder withValues(Object... values){this.values=values;return this;}
            public Builder withTooltip(OptionInstance.TooltipSupplier hint){this.hint=hint;return this;}
        }
    }
    public static class CycleButton extends AbstractCycleButton {
        Object value;
        Object[] values;
        OnValueChange action;
        OptionInstance.TooltipSupplier hint;
        public static class Builder extends AbstractCycleButton.Builder {
            Object initial;
            public CycleButton create(int x,int y,int w,int h,Component label,OnValueChange action) {
                var b=new CycleButton();
                b.setMessage(label);b.value=initial;b.action=action;b.values=values;b.hint=hint;
                require(Arrays.asList(values).contains(initial) && hint.apply(initial)!=null,"initial cycle value or tooltip");
                return b;
            }
        }
        public static Builder onOffBuilder(boolean initial) {
            var b=new Builder(); b.initial=initial;b.withValues(true,false);return b;
        }
        public static Builder builder(java.util.function.Function<?,?> fn,Object initial) {
            var b=new Builder();b.initial=initial;return b;
        }
        void next(){
            value=values[(Arrays.asList(values).indexOf(value)+1)%values.length];
            action.onValueChange(this,value);
            require(hint.apply(value)!=null,"missing choice tooltip");
        }
    }
    public abstract static class AbstractSliderButton extends AbstractWidget {
        protected double value;
        public AbstractSliderButton(int x,int y,int w,int h,Component c,double v) { value=v; }
        protected abstract void updateMessage();
        protected abstract void applyValue();
        void move(double v) { value=v; applyValue(); updateMessage(); }
    }
    public static class OptionsList {
        List<AbstractWidget> controls=new ArrayList<>();
        public void addBig(AbstractWidget w){ controls.add(w); }
    }
    public static class LinearLayout implements LayoutElement {
        List<Button> buttons=new ArrayList<>();
        public static LinearLayout horizontal(){return new LinearLayout();}
        public LinearLayout spacing(int gap){return this;}
        public LayoutElement addChild(LayoutElement b){buttons.add((Button)b);return b;}
    }
    public static class HeaderAndFooterLayout {
        LinearLayout footer;
        public LayoutElement addToFooter(LayoutElement row){footer=(LinearLayout)row;return row;}
    }
    private static void require(boolean ok,String detail){if(!ok)throw new AssertionError("Settings: "+detail);}
    static void run() throws Exception {
        var writer=new ClassWriter(0);
        var names=new Remapper() {
            public String map(String name) {
                if (name.equals("dev/voxlumen/SettingsScreen")) return "dev/voxlumen/WidgetTestScreen";
                if (name.equals("dev/voxlumen/SettingSlider")) return "dev/voxlumen/WidgetTestSlider";
                if (name.startsWith("net/minecraft/") || name.startsWith("com/mojang/blaze3d/platform/"))
                    return "dev/voxlumen/MenuChecks$"+name.substring(name.lastIndexOf('/')+1);
                return name;
            }
        };
        try(var stream=MenuChecks.class.getResourceAsStream("/dev/voxlumen/SettingSlider.class")) {
            var slider=new ClassWriter(0);
            new ClassReader(stream).accept(new ClassRemapper(slider,names),0);
            MethodHandles.lookup().defineClass(slider.toByteArray());
        }
        var mock=new ClassVisitor(Opcodes.ASM9,new ClassRemapper(writer,names)) {
            @Override public MethodVisitor visitMethod(int acc,String n,String descriptor,String sig,String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9,super.visitMethod(acc,n,descriptor,sig,exceptions)) {
                    @Override public void visitMethodInsn(int op,String owner,String m,String desc,boolean itf) {
                        if (owner.equals("dev/voxlumen/Config") && (m.equals("current") || m.equals("apply")))
                            owner="dev/voxlumen/MenuChecks";
                        super.visitMethodInsn(op,owner,m,desc,itf);
                    }
                };
            }
        };
        try(var stream=MenuChecks.class.getResourceAsStream("/dev/voxlumen/SettingsScreen.class")) {
            new ClassReader(stream).accept(mock,0);
        }
        var ctor=MethodHandles.lookup().defineClass(writer.toByteArray()).getConstructor(Screen.class,Options.class);
        var props=Config.defaults().properties();
        for(String language:List.of("zh_cn","en_us")) {
            try(var stream=MenuChecks.class.getResourceAsStream("/assets/voxlumen/lang/"+language+".json")) {
                var messages=com.google.gson.JsonParser.parseReader(new java.io.InputStreamReader(stream,
                        java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
                for(String key:props.stringPropertyNames()) {
                    if(Set.of("reconstruction","toneMap","autoExposure","terrainMiB","dynamicQuads").contains(key)) continue;
                    for(String prefix:List.of("voxlumen.","voxlumen.hint."))
                        require(messages.has(prefix+key) && !messages.get(prefix+key).getAsString().isBlank(),
                                language+" missing "+prefix+key);
                }
                for(var mode:Config.AutoExposure.values()) {
                    String key="autoExposure."+mode.name().toLowerCase(Locale.ROOT);
                    for(String prefix:List.of("voxlumen.","voxlumen.hint."))
                        require(messages.has(prefix+key) && !messages.get(prefix+key).getAsString().isBlank(),
                                language+" missing "+prefix+key);
                }
            }
        }
        props.setProperty("terrainMiB","512");
        saved=Config.parse(props);
        var options=new Options();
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
        for(int i=0;i<6;i++) {
            var root=(OptionsSubScreen)ctor.newInstance(new Screen(),options);
            root.addOptions(); root.addFooter();
            require(root.list.controls.size()==5 && root.layout.footer.buttons.size()==3,"two-level menu root");
            var original=saved;
            for(int page=0;page<5;page++) {
                var child=page(root,page);
                int count=new int[]{7,8,8,10,14}[page];
                require(child.list.controls.size()==count && child.layout.footer.buttons.size()==1,"page "+page);
                for(var widget:child.list.controls) {
                    if(widget instanceof CycleButton choice) {
                        if(choice.value instanceof Reconstruction) {
                            for(int step=0;step<6 && choice.value!=Reconstruction.values()[i];step++) choice.next();
                            require(choice.value==Reconstruction.values()[i],"missing reconstruction");
                        } else choice.next();
                    } else if(widget instanceof AbstractSliderButton slider) {
                        slider.move(0); slider.move(1); slider.move(i/5.0);
                    } else throw new AssertionError("Unsupported control or third level");
                }
                child.layout.footer.buttons.getFirst().press();
                require(child.minecraft.gui.current==root && saved==original,"Back applied settings");
            }
            root.layout.footer.buttons.get(2).press();
            require(root.closed && saved.reconstruction()==Reconstruction.values()[i],"apply mode "+i);
            require(saved.handLighting()!=original.handLighting() && saved.firstPersonPlayer()!=original.firstPersonPlayer()
                    && saved.stainedGlassTexture()!=original.stainedGlassTexture(),"toggles");
            require(saved.shadowWidth()==20*i && saved.celestialTilt()==32*i-80,"orbit and shadows");
            require(saved.sunShadowSmoothing()==20*i,"PCF slider");
            require(saved.rainPuddles()!=original.rainPuddles() && saved.puddleDistance()==1+Math.round(31*i/5.0),
                    "Puddle toggle and distance");
            require(saved.water().enabled()!=original.water().enabled() && saved.water().strength()==40*i,"waves");
            require(saved.water().interactionStrength()==60*i,"interaction range");
            require(saved.water().causticStrength()==20*i && saved.water().causticDispersion()==40*i,
                    "caustic and dispersion ranges");
            require(saved.clouds().enabled()!=original.clouds().enabled() && saved.clouds().noiseDensity()==25+i*75,"noise");
            require(saved.clouds().coverage()==20*i && saved.clouds().shadows()==20*i,"cloud controls");
            var grading=saved.grading();
            require(grading.toneMap().ordinal()==(original.grading().toneMap().ordinal()+1)%4,"tone mapper");
            require(grading.autoExposure().ordinal()==(original.grading().autoExposure().ordinal()+1)%6,"metering cycle");
            require(grading.exposureTenths()==16*i-40 && grading.contrast()==50+20*i && grading.saturation()==40*i,"grading sliders");
            require(grading.shadows()==40*i-100 && grading.highlights()==40*i-100,"tonal ranges");
            require(grading.temperature()==40*i-100 && grading.tint()==40*i-100 && grading.hue()==72*i-180
                    && grading.vibrance()==40*i-100,"color adjustments");
            require(grading.redGain()==40*i && grading.greenGain()==40*i && grading.blueGain()==40*i,"RGB sliders");
            require(saved.samples()!=original.samples() && saved.denoise()!=original.denoise(),"quality");
            var committed=saved;
            var second=(OptionsSubScreen)ctor.newInstance(new Screen(),options);
            second.addOptions(); second.addFooter();
            require(((CycleButton)page(second,0).list.controls.get(0)).value==saved.reconstruction(),"reopen");
            var lighting=page(second,1).list.controls;
            require(lighting.get(0) instanceof AbstractSliderButton && lighting.get(0).text.endsWith(saved.shadowWidth()+"%"),"reopen width");
            require(lighting.get(1) instanceof AbstractSliderButton && lighting.get(1).text.endsWith(saved.sunShadowSmoothing()+"%"),"reopen PCF");
            require(page(second,1).list.controls.get(2).text.endsWith(saved.celestialTilt()+"°"),"reopen tilt");
            require(lighting.get(6) instanceof CycleButton puddles && puddles.value.equals(saved.rainPuddles()) &&
                    lighting.get(7) instanceof AbstractSliderButton range &&
                    range.text.endsWith("  "+saved.puddleDistance()),"reopen puddle settings");
            var waves=page(second,2).list.controls;
            require(waves.get(2).text.endsWith(saved.water().strength()+"%") &&
                    waves.get(3).text.endsWith(saved.water().interactionStrength()+"%"),"reopen wave sliders");
            require(waves.get(6) instanceof AbstractSliderButton caustics &&
                    caustics.text.endsWith(saved.water().causticStrength()+"%") &&
                    waves.get(7) instanceof AbstractSliderButton dispersion &&
                    dispersion.text.endsWith(saved.water().causticDispersion()+"%"),"reopen caustic sliders");
            var color=page(second,4).list.controls;
            require(((CycleButton)color.get(0)).value==grading.toneMap(),"reopen tone mapper");
            require(((CycleButton)color.get(1)).value.equals(grading.autoExposure()),"reopen auto exposure");
            require(color.get(2).text.endsWith(grading.exposureTenths()/10.0+" EV"),"exposure units");
            require(color.get(8).text.endsWith(grading.hue()+"°"),"hue units");
            require(color.get(13).text.endsWith(grading.blueGain()+"%"),"gain units");
            second.layout.footer.buttons.get(0).press();
            require(((CycleButton)page(second,0).list.controls.get(0)).value==Reconstruction.QUALITY,"reset");
            require(((AbstractSliderButton)page(second,1).list.controls.get(0)).value==.67,"reset width");
            require(((AbstractSliderButton)page(second,1).list.controls.get(1)).value==1,"reset PCF");
            require(((AbstractSliderButton)page(second,1).list.controls.get(2)).value==.5,"reset tilt");
            require(((CycleButton)page(second,1).list.controls.get(6)).value.equals(true) &&
                    ((AbstractSliderButton)page(second,1).list.controls.get(7)).value==1,"reset puddles");
            require(page(second,2).list.controls.get(3).text.endsWith("100%"),"reset interaction");
            var defaultsWater=page(second,2).list.controls;
            require(((AbstractSliderButton)defaultsWater.get(6)).value==.85 &&
                    ((AbstractSliderButton)defaultsWater.get(7)).value==.5,"reset caustics and dispersion");
            require(((CycleButton)page(second,3).list.controls.get(0)).value.equals(true),"reset clouds");
            var defaults=page(second,4).list.controls;
            require(((CycleButton)defaults.get(0)).value==Config.ToneMap.ACES,"reset tone mapper");
            require(((CycleButton)defaults.get(1)).value==Config.AutoExposure.OFF,"reset auto exposure");
            for(var slider:defaults.subList(2,14))
                require(((AbstractSliderButton)slider).value==.5,"reset grading "+slider.text);
            second.layout.footer.buttons.get(1).press();
            require(second.closed && committed==saved,"cancel");
        }
        var reset=(OptionsSubScreen)ctor.newInstance(new Screen(),options);
        reset.addOptions();reset.addFooter();
        reset.layout.footer.buttons.getFirst().press();
        reset.layout.footer.buttons.getLast().press();
        require(saved.equals(Config.parse(props)),"restore without changing external budgets");
        System.out.println("  Settings PASS: 5 categories, 47 controls, six reconstruction and six exposure modes, four tone mappers, save, cancel and reset");
    }
    private static OptionsSubScreen page(OptionsSubScreen root,int index) {
        ((Button)root.list.controls.get(index)).press();
        var child=(OptionsSubScreen)root.minecraft.gui.current;
        child.addOptions();child.addFooter();
        return child;
    }
}
