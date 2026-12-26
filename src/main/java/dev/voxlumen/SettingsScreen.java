package dev.voxlumen;

import net.minecraft.client.Options;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.network.chat.Component;
import java.io.IOException;
import java.util.EnumMap;

/** Uses vanilla scrolling, focus navigation, tooltips, narration and scale. Changes are staged until Apply. */
public final class SettingsScreen extends OptionsSubScreen {
    private final Config original;
    private final EnumMap<Reconstruction,Button> modes=new EnumMap<>(Reconstruction.class);
    private Reconstruction selected;
    private int denoise,spp,bounces,radius;
    private Button filter,samples,depth,range;
    private StringWidget preview;
    private Button save;

    public static Component titleText() { return text("title","VoxLumen 光线追踪"); }
    private static Component text(String id,String fallback,Object... args) {
        return Component.translatableWithFallback("voxlumen."+id,fallback,args);
    }
    public SettingsScreen(Screen parent,Options options) {
        super(parent,options,titleText());
        original=Config.current();
        select(original);
    }
    private void select(Config cfg) {
        selected=cfg.reconstruction(); denoise=cfg.denoise(); spp=cfg.samples();
        bounces=cfg.bounces(); radius=cfg.radius();
    }
    private Button mode(Reconstruction option) {
        var button=Button.builder(Component.empty(),b->{selected=option;refresh();})
                .width(150).tooltip(text("hint."+option.name().toLowerCase(java.util.Locale.ROOT),option.label)).build();
        modes.put(option,button);
        return button;
    }
    private static Button setting(Runnable next,Component tooltip) {
        return Button.builder(Component.empty(),b->next.run()).width(150).tooltip(tooltip).build();
    }
    @Override protected void addOptions() {
        list.addHeader(text("mode","画面重建"));
        list.addSmall(mode(Reconstruction.NATIVE),mode(Reconstruction.DLAA));
        list.addSmall(mode(Reconstruction.QUALITY),mode(Reconstruction.BALANCED));
        list.addSmall(mode(Reconstruction.PERFORMANCE),mode(Reconstruction.ULTRA_PERFORMANCE));
        preview=new StringWidget(310,20,Component.empty(),font);
        list.addBig(preview);
        list.addHeader(text("lighting","路径追踪"));
        filter=setting(()->{denoise=(denoise+1)%3;refresh();},
                text("hint.denoise","仅过滤光照，保留纹理边缘。"));
        samples=setting(()->{spp=spp>=4?1:spp*2;refresh();},
                text("hint.samples","增加每像素的光路采样能降低噪点，也会增加显卡负担。"));
        depth=setting(()->{bounces=bounces%5+1;refresh();},
                text("hint.bounces","1 只计算直接光照。"));
        range=setting(()->{radius=radius>=32?3:radius+1;refresh();},
                text("hint.radius","实际范围还受游戏视距限制。"));
        list.addSmall(filter,samples);
        list.addSmall(depth,range);
        refresh();
    }
    private void refresh() {
        for (var entry:modes.entrySet()) {
            var mode=entry.getKey();
            var name=Component.translatableWithFallback(mode.key(),mode.label);
            entry.getValue().setMessage(mode==selected ? Component.literal("✓ ").append(name).withColor(0x8BF69B) : name);
        }
        int w=Math.max(1,minecraft.getWindow().getWidth()),h=Math.max(1,minecraft.getWindow().getHeight());
        var size=selected.estimate(w,h);
        preview.setMessage(text("estimate","预计 %s×%s → %s×%s",size.width(),size.height(),w,h).copy().withColor(0xCECECE));
        filter.setMessage(text("denoise","降噪 %s",text("strength."+denoise,new String[]{"关","标准","强"}[denoise])));
        samples.setMessage(text("samples","每像素采样 %s",spp));
        depth.setMessage(text("bounces","光路深度 %s",bounces));
        range.setMessage(text("radius","光追距离 %s 区块",radius));
        if(save!=null) save.setMessage(text("apply","应用并返回"));
    }
    @Override protected void repositionElements() {
        super.repositionElements();
        if(preview!=null) refresh();
    }
    @Override protected void addFooter() {
        var row=layout.addToFooter(LinearLayout.horizontal().spacing(5));
        row.addChild(Button.builder(text("reset","恢复默认"),b->{select(Config.defaults());refresh();}).width(95).build());
        row.addChild(Button.builder(text("cancel","取消"),b->onClose()).width(85).build());
        save=row.addChild(Button.builder(text("apply","应用并返回"),b->commit()).width(120).build());
    }
    private void commit() {
        Config cfg=new Config(selected,denoise,spp,bounces,original.sectionsPerFrame(),radius,
                              original.memoryMiB(),original.dynamicQuads(),original.diagnostics(),
                              original.stainedGlassTexture(),original.handLighting(),
                              original.shadowWidth(),original.sunShadowSmoothing(),original.celestialTilt(),
                              original.water(),original.clouds(),original.grading());
        try {
            Config.apply(cfg);
            onClose();
        } catch (IOException | SecurityException error) {
            Config.LOG.error("Cannot save VoxLumen settings",error);
            save.setMessage(text("error","保存失败，重试").copy().withColor(0xFF7777));
            save.setTooltip(Tooltip.create(Component.literal(String.valueOf(error.getMessage()))));
        }
    }
    @Override public void removed() { /* This screen never changes vanilla options. */ }
}
