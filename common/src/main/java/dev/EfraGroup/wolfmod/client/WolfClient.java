package dev.EfraGroup.wolfmod.client;

import com.mojang.brigadier.CommandDispatcher;
import dev.EfraGroup.wolfmod.client.TimeTrial.Timer;
import dev.EfraGroup.wolfmod.client.TimeTrial.WolfTimingClient;
import dev.EfraGroup.wolfmod.client.ghost.GhostLineRenderer;
import dev.EfraGroup.wolfmod.client.ghost.GhostManagerClient;
import dev.EfraGroup.wolfmod.client.hud.FastestLap;
import dev.EfraGroup.wolfmod.client.pack.PackSync;
import dev.EfraGroup.wolfmod.client.hud.Hud;
import dev.EfraGroup.wolfmod.client.hud.PauseHud;
import dev.EfraGroup.wolfmod.client.radio.RadioManager;
import dev.EfraGroup.wolfmod.client.radio.RadioSettings;
import dev.EfraGroup.wolfmod.client.vehicle.CarPhysics;
import dev.EfraGroup.wolfmod.content.ContentGate;
import dev.EfraGroup.wolfmod.content.ContentStatusResponder;
import dev.EfraGroup.wolfmod.network.GhostDataPayload;
import dev.EfraGroup.wolfmod.network.WolfConfigPayload;
import dev.EfraGroup.wolfmod.platform.WolfCommands;
import dev.EfraGroup.wolfmod.platform.WolfModList;
import dev.EfraGroup.wolfmod.platform.WolfResponder;
import com.mojang.brigadier.context.CommandContext;
import java.util.function.Function;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.text.Text;

/**
 * Logica client-side compartilhada. Este e o unico lugar onde o jogo e orquestrado;
 * cada modulo de loader so chama estes metodos a partir dos eventos que ele possui
 * (tick, HUD, render do mundo, tela de pausa, comandos, pacotes e conexao).
 */
public final class WolfClient {
    public static final double MOD_VERSION = 0.1;

    private static WolfTimingClient timingClient = new WolfTimingClient();

    /**
     * Loader-provided "open the mod config screen" action (the YACL screen
     * lives in the fabric module). Registered by the loader at startup; the
     * {@code /wolfmod config} command calls it. Null on loaders that don't
     * provide a screen — the command then tells the player to use F9/ModMenu.
     */
    private static volatile Runnable configScreenOpener;

    public static void setConfigScreenOpener(Runnable opener) {
        configScreenOpener = opener;
    }

    /** Opens the mod config screen if the loader provided one. Returns false otherwise. */
    public static boolean openConfigScreen() {
        Runnable opener = configScreenOpener;
        if (opener == null) {
            return false;
        }
        opener.run();
        return true;
    }

    private WolfClient() {
    }

    /** Chamado uma vez no boot do client. */
    public static void bootstrap() {
        RadioSettings.load();
        PackSync.checkForUpdatesAsync();
    }

    public static WolfTimingClient timing() {
        return timingClient;
    }

    /** One-line timing state, used by {@code /wolfmod timing} to diagnose the handshake. */
    public static String timingStatusLine() {
        WolfTimingClient timing = timingClient;
        if (timing == null) {
            return "timing=null";
        }
        return "net=" + ServerInfoManager.isOnWolfNetwork()
                + " conn=" + timing.isConnected()
                + " v1=" + timing.hasSeenV1()
                + " geo=" + timing.hasTimingGeometry()
                + " armed=" + timing.isArmed()
                + " ready=" + timing.isReady()
                + " track=" + timing.currentTrackId()
                + " timer=" + Timer.getState()
                + " ping=" + timing.pongDelayMillis() + "ms"
                + " ghost=" + (GhostManagerClient.isEnabled() ? "on" : "off")
                + "/" + GhostManagerClient.ghostFrameCount()
                + "/" + (GhostManagerClient.isPlaybackActive() ? "play" : "idle");
    }

    public static <S> void registerCommands(
            CommandDispatcher<S> dispatcher,
            WolfCommands.Builder<S> builder,
            Function<CommandContext<S>, WolfCommands.Source<S>> source
    ) {
        WolfCommands.registerAll(dispatcher, builder, source);
    }

    public static void onJoin(WolfResponder responder) {
        ServerInfoManager.checkCurrentServer();
        if (timingClient != null) {
            timingClient.onJoin(MinecraftClient.getInstance(), responder);
        }
    }

    public static void onDisconnect() {
        ServerInfoManager.reset();
        ContentGate.reset();
        GhostManagerClient.clearGhost();
        if (timingClient != null) {
            timingClient.onDisconnect();
        }
        Timer.reset();
        CarPhysics.clear();
    }

    /** Fim de tick do client. */
    public static void endTick() {
        MinecraftClient client = MinecraftClient.getInstance();
        PackSync.tickLaunchApply(client);
        CarPhysics.tick(client);
        if (timingClient != null) {
            timingClient.tick(client);
        }
        if (client.world != null && !client.isPaused()) {
            Timer.update();
            FastestLap.tick();
            GhostManagerClient.tickGhost(client);
        }
    }

    /** Camada de HUD principal. */
    public static void renderHud(DrawContext context, float tickDelta) {
        Hud.render(context, tickDelta);
    }

    /** Animacao de fastest lap. */
    public static void renderFastestLap(DrawContext context) {
        FastestLap.render(context);
    }

    /** HUD extra da tela de pausa (ESC). */
    public static void renderPauseHud(DrawContext context, float tickDelta) {
        PauseHud.render(context, tickDelta);
    }

    /** Ghost, desenhado no mundo depois das entidades. */
    public static void renderGhostTrail(MatrixStack matrices, VertexConsumerProvider consumers, Camera camera) {
        // Trail first: it sits on the ground and should be occluded by the ghost riding it.
        GhostLineRenderer.render(matrices, consumers, camera);
    }

    private static final java.util.Set<String> DEBUG_ONCE = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /** Logs a message once per key (diagnostics that must not spam the log). */
    public static void logDebugOnce(String key, String message) {
        if (DEBUG_ONCE.add(key)) {
            System.out.println(message);
        }
    }

    public static void startRadioRecording() {
        RadioManager.startRecording();
    }

    public static void handleWolfConfig(WolfConfigPayload payload, WolfResponder responder) {
        if (!ServerInfoManager.isOnWolfNetwork()) {
            // A payload on the Wolf channel is the server telling us it runs the plugin, so
            // the address check (which fails on direct connect and proxies) is not needed.
            ServerInfoManager.markProtocolSeen();
        }
        String key = payload.key();
        if (ContentStatusResponder.isContentKey(key)) {
            ContentStatusResponder.handle(payload, responder);
            return;
        }
        if (WolfTimingClient.isTimingKey(key)) {
            if (timingClient != null) {
                timingClient.handle(payload, responder);
            }
            return;
        }
        switch (key) {
            case "1" -> {
                String mcVersion = MinecraftClient.getInstance().getGameVersion();
                String data = "ModV:" + MOD_VERSION + "|MC:" + mcVersion;
                if (responder != null) {
                    responder.sendConfig(new WolfConfigPayload("version_reply", data));
                }
            }
            case "2" -> {
                if (timingClient == null || !timingClient.ownsTimer()) {
                    Timer.start();
                }
                GhostManagerClient.startPlayback();
            }
            case "3" -> {
                if (timingClient == null || !timingClient.ownsTimer()) {
                    Timer.stop();
                }
                GhostManagerClient.stopPlayback();
            }
            case "4" -> FastestLap.show(payload.value(), "1:36.530");
            case "ghost_start" -> GhostManagerClient.startPlayback();
            case "ghost_stop" -> GhostManagerClient.stopPlayback();
            case "ghost_clear" -> GhostManagerClient.clearGhost();
            case "tire_ack" -> actionbar(payload, "§e[Rádio] §aPneu selecionado para o próximo pit: §e");
            case "ers" -> actionbar(payload, "Â§6[Wolf] Â§fERS: Â§e");
            case "server_info" -> ServerInfoManager.updateFromServer(payload.value());
            case "pack_manifest" ->
                PackSync.onPackManifest(MinecraftClient.getInstance(), responder, payload.value());
            case "wolfac_checkmods" -> {
                String requestId = payload.value();
                if (responder != null) {
                    responder.sendConfig(new WolfConfigPayload(
                            "wolfac_mods", requestId + "|" + WolfModList.describeTruncated(30000)));
                }
            }
            default -> {
            }
        }
    }

    public static void handleGhostData(GhostDataPayload payload) {
        ServerInfoManager.markProtocolSeen();
        GhostManagerClient.loadGhost(payload);
    }

    private static void actionbar(WolfConfigPayload payload, String prefix) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player != null) {
            client.player.sendMessage(Text.literal(prefix + payload.value()), true);
        }
    }
}
