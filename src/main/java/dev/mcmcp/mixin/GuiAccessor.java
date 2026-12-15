package dev.mcmcp.mixin;

import net.minecraft.client.gui.Gui;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Compile-time verified, Loom-remapped accessor for active HUD title/subtitle/actionbar fields on Gui.
 */
@Mixin(Gui.class)
public interface GuiAccessor {
    @Accessor("titleTime")
    int mcmcp$getTitleTime();

    @Accessor("title")
    Component mcmcp$getTitle();

    @Accessor("subtitle")
    Component mcmcp$getSubtitle();

    @Accessor("overlayMessageString")
    Component mcmcp$getOverlayMessageString();

    @Accessor("overlayMessageTime")
    int mcmcp$getOverlayMessageTime();
}