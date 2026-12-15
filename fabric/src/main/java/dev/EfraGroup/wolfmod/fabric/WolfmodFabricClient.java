package dev.EfraGroup.wolfmod.fabric;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import dev.EfraGroup.wolfmod.client.WolfClient;
import dev.EfraGroup.wolfmod.network.GhostDataPayload;
import dev.EfraGroup.wolfmod.network.GhostUploadPayload;
import dev.EfraGroup.wolfmod.network.RadioPayload;
import dev.EfraGroup.wolfmod.network.WolfConfigPayload;
import dev.EfraGroup.wolfmod.platform.WolfCommands;
import dev.EfraGroup.wolfmod.platform.WolfModList;
import dev.EfraGroup.wolfmod.platform.WolfNetwork;
import dev.EfraGroup.wolfmod.platform.WolfNetworkBridge;
import dev.EfraGroup.wolfmod.platform.WolfResponder;
import java.util.UUID;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

/**
 * Entry point client do Fabric. Este arquivo substitui o antigo
 * dev.EfraGroup.wolfmod.client.WolfmodClient: a logica foi para o :common
 * (WolfClient) e aqui sobra apenas o wiring das APIs do Fabric.
 */
public class WolfmodFabricClient implements net.fabricmc.api.ClientModInitializer {
    private static KeyBinding radioKeyBinding;
    private static KeyBinding configKeyBinding;
    private static KeyBinding toggleLineKeyBinding;
    private static KeyBinding toggleGhostKeyBinding;
    private static KeyBinding honkKeyBinding;
    private static KeyBinding configScreenKeyBinding;

    @Override
    public void onInitializeClient() {
        WolfClient.bootstrap();
        // /wolfmod config (common) opens the YACL screen through this hook.
        WolfClient.setConfigScreenOpener(() -> {
            net.minecraft.client.MinecraftClient client = net.minecraft.client.MinecraftClient.getInstance();
            client.execute(() -> client.setScreen(WolfConfigScreen.create(client.currentScreen)));
        });
        installBridges();
        registerKeyBindings();
        registerPayloads();
        registerConnectionEvents();
        registerTick();
        registerCommands();
        registerRendering();
        DisplayPassengerFix.init();
    }

    private void installBridges() {
        WolfNetwork.install(new WolfNetworkBridge() {
            @Override
            public boolean canSendConfig() {
                return ClientPlayNetworking.canSend(WolfConfigPayload.ID);
            }

            @Override
            public void sendConfig(WolfConfigPayload payload) {
                ClientPlayNetworking.send(payload);
            }

            @Override
            public boolean canSendRadio() {
                return ClientPlayNetworking.canSend(RadioPayload.ID);
            }

            @Override
            public void sendRadio(RadioPayload payload) {
                ClientPlayNetworking.send(payload);
            }

            @Override
            public boolean canSendGhostUpload() {
                return ClientPlayNetworking.canSend(GhostUploadPayload.ID);
            }

            @Override
            public void sendGhostUpload(GhostUploadPayload payload) {
                ClientPlayNetworking.send(payload);
            }
        });

        WolfModList.install(() -> FabricLoader.getInstance().getAllMods().stream()
                .map(m -> m.getMetadata().getId() + ":" + m.getMetadata().getVersion().getFriendlyString())
                .sorted()
                .collect(java.util.stream.Collectors.joining(",")));
    }

    private void registerKeyBindings() {
        radioKeyBinding = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.wolfnmod.radio",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_KP_0,
                "category.wolfnmod.radio"
        ));

        configKeyBinding = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.wolfnmod.radio_config",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_KP_DECIMAL,
                "category.wolfnmod.radio"
        ));

        toggleLineKeyBinding = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.wolfnmod.toggle_line",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_UNKNOWN,
                "category.wolfnmod.ghost"
        ));

        toggleGhostKeyBinding = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.wolfnmod.toggle_ghost",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_UNKNOWN,
                "category.wolfnmod.ghost"
        ));

        honkKeyBinding = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.wolfnmod.honk",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_H,
                "category.wolfnmod.honk"
        ));

        // F9 opens the main WolfMOD config screen (YACL) without going through
        // Mod Menu. Rebindable in Options > Controls like every other keybind.
        configScreenKeyBinding = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.wolfnmod.open_config",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_F9,
                "category.wolfnmod.radio"
        ));
    }

    private void registerPayloads() {
        PayloadTypeRegistry.playS2C().register(WolfConfigPayload.ID, WolfConfigPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(GhostDataPayload.ID, GhostDataPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(WolfConfigPayload.ID, WolfConfigPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(RadioPayload.ID, RadioPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(GhostUploadPayload.ID, GhostUploadPayload.CODEC);

        ClientPlayNetworking.registerGlobalReceiver(WolfConfigPayload.ID, (payload, context) ->
                context.client().execute(() ->
                        WolfClient.handleWolfConfig(payload, responder(context.responseSender()::sendPacket))));

        ClientPlayNetworking.registerGlobalReceiver(GhostDataPayload.ID, (payload, context) ->
                context.client().execute(() -> WolfClient.handleGhostData(payload)));
    }

    private static WolfResponder responder(java.util.function.Consumer<WolfConfigPayload> sender) {
        return sender::accept;
    }

    private void registerConnectionEvents() {
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) ->
                WolfClient.onJoin(WolfResponder.of(WolfNetwork.bridge())));

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> WolfClient.onDisconnect());
    }

    private void registerTick() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (radioKeyBinding.wasPressed()) {
                WolfClient.startRadioRecording();
            }
            if (configKeyBinding.wasPressed()) {
                client.setScreen(new dev.EfraGroup.wolfmod.client.radio.RadioConfigScreen());
            }
            if (toggleLineKeyBinding.wasPressed()) {
                dev.EfraGroup.wolfmod.client.GhostConfig cfg = dev.EfraGroup.wolfmod.client.GhostConfig.get();
                cfg.renderLine = !cfg.renderLine;
                cfg.save();
                if (client.player != null) {
                    client.player.sendMessage(net.minecraft.text.Text.literal(cfg.renderLine
                            ? "[WolfMod] Linha de personal best ativada."
                            : "[WolfMod] Linha de personal best desativada."), false);
                }
            }
            if (toggleGhostKeyBinding.wasPressed()) {
                boolean enabled = dev.EfraGroup.wolfmod.client.ghost.GhostManagerClient.toggleEnabled();
                if (client.player != null) {
                    client.player.sendMessage(net.minecraft.text.Text.literal(enabled
                            ? "[WolfMod] Ghost ativado."
                            : "[WolfMod] Ghost desativado."), false);
                }
            }
            if (honkKeyBinding.wasPressed()) {
                dev.EfraGroup.wolfmod.client.HonkManager.tryHonk();
            }
            if (configScreenKeyBinding.wasPressed()) {
                client.setScreen(WolfConfigScreen.create(client.currentScreen));
            }
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> WolfClient.endTick());
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                WolfClient.registerCommands(
                        dispatcher,
                        new WolfCommands.Builder<FabricClientCommandSource>() {
                            @Override
                            public com.mojang.brigadier.builder.LiteralArgumentBuilder<FabricClientCommandSource> literal(String name) {
                                return ClientCommandManager.literal(name);
                            }

                            @Override
                            public com.mojang.brigadier.builder.RequiredArgumentBuilder<FabricClientCommandSource, String> word(String name) {
                                return ClientCommandManager.argument(name, StringArgumentType.word());
                            }
                        },
                        context -> source(context)
                ));
    }

    private static WolfCommands.Source<FabricClientCommandSource> source(CommandContext<FabricClientCommandSource> context) {
        FabricClientCommandSource src = context.getSource();
        return new WolfCommands.Source<>() {
            @Override
            public UUID playerUuid() {
                return src.getPlayer().getUuid();
            }

            @Override
            public void feedback(Text text) {
                src.sendFeedback(text);
            }
        };
    }

    private void registerRendering() {
        HudRenderCallback.EVENT.register((drawContext, tickCounter) ->
                WolfClient.renderHud(drawContext, tickCounter.getTickDelta(true)));

        HudRenderCallback.EVENT.register((drawContext, tickCounter) ->
                WolfClient.renderFastestLap(drawContext));

        WorldRenderEvents.AFTER_ENTITIES.register(context ->
                WolfClient.renderGhostTrail(context.matrixStack(), context.consumers(), context.camera()));

        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
            if (screen instanceof net.minecraft.client.gui.screen.GameMenuScreen) {
                ScreenEvents.afterRender(screen).register((screenInstance, context, mouseX, mouseY, tickDelta) ->
                        WolfClient.renderPauseHud(context, tickDelta));
            }
        });
    }
}
