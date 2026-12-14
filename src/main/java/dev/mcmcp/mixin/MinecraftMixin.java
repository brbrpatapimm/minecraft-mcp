package dev.mcmcp.mixin;

import net.minecraft.class_310;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(class_310.class)
public interface MinecraftMixin {
    @Invoker("startAttack")
    boolean mcmcp$startAttack();

    @Invoker("startUseItem")
    void mcmcp$startUseItem();

    @Invoker("pickBlock")
    void mcmcp$pickBlock();
}