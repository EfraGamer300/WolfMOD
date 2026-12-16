package dev.EfraGroup.wolfmod.neoforge;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import dev.EfraGroup.wolfmod.client.WolfClient;
import dev.EfraGroup.wolfmod.client.radio.RadioConfigScreen;
import dev.EfraGroup.wolfmod.network.GhostUploadPayload;
import dev.EfraGroup.wolfmod.network.RadioPayload;
import dev.EfraGroup.wolfmod.network.WolfConfigPayload;
import dev.EfraGroup.wolfmod.platform.WolfModList;
import dev.EfraGroup.wolfmod.platform.WolfNetwork;
import dev.EfraGroup.wolfmod.platform.WolfNetworkBridge;
import dev.EfraGroup.wolfmod.platform.WolfResponder;
import java.util.UUID;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.client.gui.VanillaGuiLayers;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

/**
 * Wiring client do NeoForge. Equivalente ao WolfmodFabricClient: cada metodo aqui
 * corresponde a um evento do NeoForge e delega para o WolfClient do :common.
 */
public final class WolfmodNeoForgeClient {
    private static KeyMapping radioKeyMapping;
    private static KeyMapping configKeyMapping;
    private static KeyMapping toggleLineKeyMapping;
    private static KeyMapping toggleGhostKeyMapping;
    private static KeyMapping honkKeyMapping;
    private static KeyMapping configScreenKeyMapping;

    private WolfmodNeoForgeClient() {
    }

    public static void init(IEventBus modBus) {
        WolfClient.bootstrap();
        // /wolfmod config (common) opens the YACL screen through this hook.
        WolfClient.setConfigScreenOpener(() -> {
            Minecraft client = Minecraft.getInstance();
            client.execute(() -> client.setScreen(WolfConfigScreen.create(client.screen)));
        });
        installBridges();

        modBus.addListener(WolfmodNeoForgeClient::registerKeyMappings);
        modBus.addListener(WolfmodNeoForgeClient::registerGuiLayers);

        NeoForge.EVENT_BUS.addListener(WolfmodNeoForgeClient::onClientTick);
        NeoForge.EVENT_BUS.addListener(WolfmodNeoForgeClient::onClientLoggingIn);
        NeoForge.EVENT_BUS.addListener(WolfmodNeoForgeClient::onClientLoggingOut);
        NeoForge.EVENT_BUS.addListener(WolfmodNeoForgeClient::onRegisterCommands);
        NeoForge.EVENT_BUS.addListener(WolfmodNeoForgeClient::onScreenRenderPost);
        NeoForge.EVENT_BUS.addListener(WolfmodNeoForgeClient::onRenderLevelStage);
    }

    private static void installBridges() {
        WolfNetwork.install(new WolfNetworkBridge() {
            @Override
            public boolean canSendConfig() {
                return Minecraft.getInstance().getConnection() != null;
            }

            @Override
            public void sendConfig(WolfConfigPayload payload) {
                PacketDistributor.sendToServer(payload);
            }

            @Override
            public boolean canSendRadio() {
                return Minecraft.getInstance().getConnection() != null;
            }

            @Override
            public void sendRadio(RadioPayload payload) {
                PacketDistributor.sendToServer(payload);
            }

            @Override
            public boolean canSendGhostUpload() {
                return Minecraft.getInstance().getConnection() != null;
            }

            @Override
            public void sendGhostUpload(GhostUploadPayload payload) {
                PacketDistributor.sendToServer(payload);
            }
        });

        WolfModList.install(() -> ModList.get().getMods().stream()
                .map(info -> info.getModId() + ":" + info.getVersion().toString())
                .sorted()
                .collect(java.util.stream.Collectors.joining(",")));
    }

    private static void registerKeyMappings(RegisterKeyMappingsEvent event) {
        radioKeyMapping = new KeyMapping(
                "key.wolfnmod.radio",
                com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_KP_0,
                "category.wolfnmod.radio"
        );
        configKeyMapping = new KeyMapping(
                "key.wolfnmod.radio_config",
                com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_KP_DECIMAL,
                "category.wolfnmod.radio"
        );
        // Fabric parity: toggle line/ghost (unbound, rebindable), honk (H),
        // F9 opens the main config screen.
        toggleLineKeyMapping = new KeyMapping(
                "key.wolfnmod.toggle_line",
                com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_UNKNOWN,
                "category.wolfnmod.ghost"
        );
        toggleGhostKeyMapping = new KeyMapping(
                "key.wolfnmod.toggle_ghost",
                com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_UNKNOWN,
                "category.wolfnmod.ghost"
        );
        honkKeyMapping = new KeyMapping(
                "key.wolfnmod.honk",
                com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_H,
                "category.wolfnmod.honk"
        );
        configScreenKeyMapping = new KeyMapping(
                "key.wolfnmod.open_config",
                com.mojang.blaze3d.platform.InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_F9,
                "category.wolfnmod.radio"
        );
        event.register(radioKeyMapping);
        event.register(configKeyMapping);
        event.register(toggleLineKeyMapping);
        event.register(toggleGhostKeyMapping);
        event.register(honkKeyMapping);
        event.register(configScreenKeyMapping);
    }

    private static void registerGuiLayers(RegisterGuiLayersEvent event) {
        event.registerAbove(VanillaGuiLayers.HOTBAR,
                net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("wolfmod", "hud"),
                (guiGraphics, deltaTracker) ->
                        WolfClient.renderHud(guiGraphics, deltaTracker.getGameTimeDeltaPartialTick(false)));
        event.registerAbove(VanillaGuiLayers.HOTBAR,
                net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("wolfmod", "fastest_lap"),
                (guiGraphics, deltaTracker) -> WolfClient.renderFastestLap(guiGraphics));
    }

    private static void onClientTick(ClientTickEvent.Post event) {
        Minecraft client = Minecraft.getInstance();
        if (radioKeyMapping != null && radioKeyMapping.consumeClick()) {
            WolfClient.startRadioRecording();
        }
        if (configKeyMapping != null && configKeyMapping.consumeClick()) {
            client.setScreen(new RadioConfigScreen());
        }
        if (toggleLineKeyMapping != null && toggleLineKeyMapping.consumeClick()) {
            boolean visible = dev.EfraGroup.wolfmod.client.ghost.GhostManagerClient.toggleLine();
            if (client.player != null) {
                client.player.displayClientMessage(Component.literal(visible
                        ? "[WolfMod] Linha de personal best ativada."
                        : "[WolfMod] Linha de personal best desativada."), false);
            }
        }
        if (toggleGhostKeyMapping != null && toggleGhostKeyMapping.consumeClick()) {
            boolean enabled = dev.EfraGroup.wolfmod.client.ghost.GhostManagerClient.toggleEnabled();
            if (client.player != null) {
                client.player.displayClientMessage(Component.literal(enabled
                        ? "[WolfMod] Ghost ativado."
                        : "[WolfMod] Ghost desativado."), false);
            }
        }
        if (honkKeyMapping != null && honkKeyMapping.consumeClick()) {
            dev.EfraGroup.wolfmod.client.HonkManager.tryHonk();
        }
        if (configScreenKeyMapping != null && configScreenKeyMapping.consumeClick()) {
            client.setScreen(WolfConfigScreen.create(client.screen));
        }
        WolfClient.endTick();
    }

    private static void onClientLoggingIn(ClientPlayerNetworkEvent.LoggingIn event) {
        WolfClient.onJoin(WolfResponder.of(WolfNetwork.bridge()));
    }

    private static void onClientLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        WolfClient.onDisconnect();
    }

    private static void onRegisterCommands(RegisterClientCommandsEvent event) {
        WolfClient.registerCommands(
                event.getDispatcher(),
                new dev.EfraGroup.wolfmod.platform.WolfCommands.Builder<CommandSourceStack>() {
                    @Override
                    public com.mojang.brigadier.builder.LiteralArgumentBuilder<CommandSourceStack> literal(String name) {
                        return Commands.literal(name);
                    }

                    @Override
                    public com.mojang.brigadier.builder.RequiredArgumentBuilder<CommandSourceStack, String> word(String name) {
                        return Commands.argument(name, StringArgumentType.word());
                    }
                },
                WolfmodNeoForgeClient::source
        );
    }

    private static dev.EfraGroup.wolfmod.platform.WolfCommands.Source<CommandSourceStack> source(
            CommandContext<CommandSourceStack> context
    ) {
        CommandSourceStack src = context.getSource();
        return new dev.EfraGroup.wolfmod.platform.WolfCommands.Source<>() {
            @Override
            public UUID playerUuid() {
                // getPlayerOrException throws a checked CommandSyntaxException;
                // commands only run for a player source here, so it can't fire,
                // but the interface doesn't declare it.
                try {
                    return src.getPlayerOrException().getUUID();
                } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
                    return null;
                }
            }

            @Override
            public void feedback(Component text) {
                src.sendSuccess(() -> text, false);
            }
        };
    }

    private static void onScreenRenderPost(ScreenEvent.Render.Post event) {
        if (event.getScreen() instanceof PauseScreen) {
            WolfClient.renderPauseHud(event.getGuiGraphics(), event.getPartialTick());
        }
    }

    /**
     * PB ground line (was Fabric-only via WorldRenderEvents). AFTER_ENTITIES
     * matches the fabric hook: matrix stack is already camera-relative there,
     * which is what GhostLineRenderer expects.
     */
    private static void onRenderLevelStage(net.neoforged.neoforge.client.event.RenderLevelStageEvent event) {
        if (event.getStage() != net.neoforged.neoforge.client.event.RenderLevelStageEvent.Stage.AFTER_ENTITIES) {
            return;
        }
        Minecraft client = Minecraft.getInstance();
        if (client.level == null || client.player == null) {
            return;
        }
        WolfClient.renderGhostTrail(event.getPoseStack(), client.renderBuffers().bufferSource(), event.getCamera());
    }

    static void onWolfConfig(WolfConfigPayload payload) {
        Minecraft.getInstance().execute(() ->
                WolfClient.handleWolfConfig(payload, WolfResponder.of(WolfNetwork.bridge())));
    }

    static void onGhostData(dev.EfraGroup.wolfmod.network.GhostDataPayload payload) {
        Minecraft.getInstance().execute(() -> WolfClient.handleGhostData(payload));
    }
}
