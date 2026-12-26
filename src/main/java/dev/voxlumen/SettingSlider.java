package dev.voxlumen;

import java.util.function.IntConsumer;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;

final class SettingSlider extends AbstractSliderButton {
    private final int min,max,step;
    private final String key,unit;
    private final IntConsumer change;

    SettingSlider(String key,String unit,int min,int max,int step,int initial,IntConsumer change) {
        super(0,0,310,20,Component.empty(),(initial-min)/(double)(max-min));
        this.key=key;
        this.unit=unit;
        this.min=min;
        this.max=max;
        this.step=step;
        this.change=change;
        setTooltip(Tooltip.create(SettingsScreen.hint(key)));
        updateMessage();
    }
    private int number() {
        return Math.clamp(min+Math.round(value*(max-min)/step)*step,min,max);
    }
    @Override protected void updateMessage() {
        String label=key.equals("exposureTenths") ? Double.toString(number()/10.0) : Integer.toString(number());
        setMessage(SettingsScreen.text(key).copy().append(Component.literal("  "+label+unit)));
    }
    @Override protected void applyValue() { change.accept(number()); }
}
