package dev.mcmcp.mixin;

import dev.mcmcp.action.ActionSimulator;
import net.minecraft.client.KeyMapping;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(KeyMapping.class)
public abstract class KeyMappingMixin {
    @Shadow
    @Final
    private String name;

    @Inject(method = "isDown", at = @At("RETURN"), cancellable = true)
    private void mcmcp$overrideIsDown(CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValue() && ActionSimulator.isVirtualKeyDown(this.name)) {
            cir.setReturnValue(true);
        }
    }

    @Inject(method = "consumeClick", at = @At("HEAD"), cancellable = true)
    private void mcmcp$overrideConsumeClick(CallbackInfoReturnable<Boolean> cir) {
        if (ActionSimulator.consumeVirtualClick(this.name)) {
            cir.setReturnValue(true);
        }
    }
}