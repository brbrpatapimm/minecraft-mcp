package dev.mcmcp.mixin;

import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Minecraft.class)
public interface MinecraftMixin {
    @Invoker("startAttack")
    boolean mcmcp$startAttack();

    @Invoker("startUseItem")
    void mcmcp$startUseItem();

    @Invoker("pickBlock")
    void mcmcp$pickBlock();
}