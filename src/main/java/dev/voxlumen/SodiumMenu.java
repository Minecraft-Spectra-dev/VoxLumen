package dev.voxlumen;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import java.util.function.Consumer;

/** Fabric adapts this method to Sodium's ConfigEntryPoint when Sodium requests it. */
public final class SodiumMenu {
    private static final String API = "net.caffeinemc.mods.sodium.api.config.structure.";

    private SodiumMenu() {}

    public static void register(Object builder) {
        if (!RendererPlugin.SODIUM_ACTIVE) return;
        try {
            var config = Class.forName(API + "ConfigBuilder");
            var create = config.getMethod("createExternalPage");
            var page = create.invoke(builder);
            var type = create.getReturnType();
            type.getMethod("setName", Component.class).invoke(page, SettingsScreen.titleText());
            Consumer<Screen> open = parent -> {
                var game = Minecraft.getInstance();
                game.gui.setScreen(new SettingsScreen(parent, game.options));
            };
            type.getMethod("setScreenConsumer", Consumer.class).invoke(page, open);

            // Resolve the API before registering. Sodium rejects mods with no pages.
            var register = config.getMethod("registerOwnModOptions");
            var options = register.getReturnType();
            var addPage = options.getMethod("addPage", Class.forName(API + "PageBuilder"));
            var setIcon = options.getMethod("setNonTintedIcon", Identifier.class);
            var mod = register.invoke(builder);
            addPage.invoke(mod, page);
            setIcon.invoke(mod, Identifier.fromNamespaceAndPath("voxlumen", "icon.png"));
        } catch (ReflectiveOperationException | LinkageError e) {
            Config.LOG.warn("Cannot register VoxLumen in Sodium video settings", e);
        }
    }
}
