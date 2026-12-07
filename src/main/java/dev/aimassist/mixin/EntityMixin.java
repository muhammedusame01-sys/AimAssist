package dev.aimassist.mixin;

import dev.aimassist.AimAssistMod;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Runs right after the player's own mouse look (once per frame, with the raw cursor delta). */
@Mixin(Entity.class)
public abstract class EntityMixin {
	@Inject(method = "changeLookDirection", at = @At("TAIL"))
	private void aimassist$afterLook(double cursorDeltaX, double cursorDeltaY, CallbackInfo ci) {
		if ((Object) this instanceof ClientPlayerEntity player) {
			AimAssistMod.onMouseLook(player, cursorDeltaX, cursorDeltaY);
		}
	}
}
