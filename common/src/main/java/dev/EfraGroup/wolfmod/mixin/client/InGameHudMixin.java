package dev.EfraGroup.wolfmod.mixin.client;

import dev.EfraGroup.wolfmod.client.GhostConfig;
import dev.EfraGroup.wolfmod.client.TimeTrial.Timer;
import net.minecraft.client.gui.hud.InGameHud;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hides server overlay spam (the race plugin's "checkpoint 2/5" style
 * messages) while a lap is being timed, so it does not fight the mod's timer
 * HUD.
 *
 * <p>Must NOT swallow the mod's own local actionbar messages: CarPhysics
 * speedo and WolfClient radio feedback use player.sendMessage(t, true),
 * which lands here too. Those carry the mod's own prefixes and pass through.
 */
@Mixin(InGameHud.class)
public class InGameHudMixin {
    @Inject(method = "setOverlayMessage", at = @At("HEAD"), cancellable = true)
    private void wolfmod$hideOverlayDuringTiming(Text message, boolean tinted, CallbackInfo ci) {
        if (!Timer.isRunning() || !GhostConfig.get().useTimeTrialTimer) {
            return;
        }
        String plain = message.getString();
        if (plain.contains("[Carro]") || plain.contains("[Rádio]")
                || plain.contains("[WolfMod]") || plain.contains("[Wolf]")) {
            return; // our own local HUD/feedback — never suppress
        }
        ci.cancel();
    }
}
