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
        static MutableComponent translatableWithFallback(String key,String text,Object... args) { return literal(text.formatted(args)); }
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
    public static class Minecraft { public Window getWindow(){return new Window();} }
    public static class Window { public int getWidth(){return 3840;} public int getHeight(){return 2160;} }
    public abstract static class OptionsSubScreen extends Screen {
        protected OptionsList list=new OptionsList();
        protected HeaderAndFooterLayout layout=new HeaderAndFooterLayout();
        protected Minecraft minecraft=new Minecraft();
        protected Font font=new Font();
        boolean closed;
        public OptionsSubScreen(Screen previous,Options options,Component title) {}
        protected abstract void addOptions();
        protected abstract void addFooter();
        protected void repositionElements() {}
        public void onClose() { closed=true; }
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
    public static class StringWidget extends AbstractWidget {
        public StringWidget(int w,int h,Component c,Font f) {}
    }
    public static class OptionsList {
        List<Button> buttons=new ArrayList<>();
        StringWidget estimate;
        public void addHeader(Component c) {}
        public void addSmall(AbstractWidget a,AbstractWidget b){buttons.add((Button)a);buttons.add((Button)b);}
        public void addBig(AbstractWidget w){estimate=(StringWidget)w;}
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
                if (name.startsWith("net/minecraft/") || name.startsWith("com/mojang/blaze3d/platform/"))
                    return "dev/voxlumen/MenuChecks$"+name.substring(name.lastIndexOf('/')+1);
                return name;
            }
        };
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
        saved=Config.defaults();
        var options=new Options();
        for (int i=0;i<6;i++) {
            var screen=(OptionsSubScreen)ctor.newInstance(new Screen(),options);
            screen.addOptions(); screen.addFooter(); screen.repositionElements();
            var initial=saved;
            var buttons=screen.list.buttons;
            require(buttons.size()==10 && screen.layout.footer.buttons.size()==3,"controls missing");
            buttons.get(i).press();
            require(screen.list.estimate.text.contains("3840×2160"),"output dimensions");
            require(buttons.get(i).text.contains("✓") && buttons.stream().filter(b->b.text.contains("✓")).count()==1,"radio group");
            if(i==5) require(screen.list.estimate.text.contains("1280×720"),"ultra input dimensions");
            for (int j=6;j<10;j++) buttons.get(j).press();
            require(saved==initial && !screen.closed,"changed before Apply");
            screen.layout.footer.buttons.get(2).press();
            require(screen.closed && saved.reconstruction()==Reconstruction.values()[i],"apply mode "+i);
            require(saved.samples()!=initial.samples() && saved.bounces()!=initial.bounces() &&
                    saved.denoise()!=initial.denoise() && saved.radius()!=initial.radius(),"quality settings");
            var committed=saved;
            var second=(OptionsSubScreen)ctor.newInstance(new Screen(),options);
            second.addOptions();second.addFooter();
            require(second.list.buttons.get(i).text.contains("✓"),"reopen");
            second.layout.footer.buttons.get(0).press();
            require(second.list.buttons.get(2).text.contains("✓"),"defaults");
            second.layout.footer.buttons.get(1).press();
            require(second.closed && committed==saved,"cancel");
        }
        System.out.println("  Settings widget model PASS: 6 choices, preview, apply, reopen, defaults, cancel");
    }
}
