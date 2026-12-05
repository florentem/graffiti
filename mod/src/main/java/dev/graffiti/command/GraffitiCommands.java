package dev.graffiti.command;

import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import dev.graffiti.camera.FrozenCameraSnapshot;
import dev.graffiti.canvas.CanvasDraft;
import dev.graffiti.config.GraffitiConfig;
import dev.graffiti.i18n.GraffitiText;
import dev.graffiti.net.GraffitiE2E;
import dev.graffiti.net.GraffitiProtocol;
import dev.graffiti.net.GraffitiWsClient;
import dev.graffiti.selection.ScreenSelection;
import dev.graffiti.selection.SelectionController;
import dev.graffiti.world.WorldContextManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Клиентские команды мода Graffiti (/graffiti ..., /whynograffiti).
 */
public final class GraffitiCommands {
    private GraffitiCommands() {
    }

    public static void register(
            GraffitiConfig config,
            WorldContextManager worldContextManager,
            SelectionController selectionController) {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, buildContext) -> {
            dispatcher.register(
                    ClientCommands.literal("whynograffiti")
                            .executes(ctx -> showWhyNoGraffiti(ctx.getSource(), config, worldContextManager, selectionController))
            );

            dispatcher.register(
                    ClientCommands.literal("graffiti")
                            .executes(ctx -> showStatus(ctx.getSource(), config, worldContextManager, selectionController))
                            .then(ClientCommands.literal("status")
                                    .executes(ctx -> showStatus(ctx.getSource(), config, worldContextManager, selectionController)))
                            .then(ClientCommands.literal("why")
                                    .executes(ctx -> showWhyNoGraffiti(ctx.getSource(), config, worldContextManager, selectionController)))
                            .then(ClientCommands.literal("context")
                                    .executes(ctx -> showContext(ctx.getSource(), config, worldContextManager)))
                            .then(ClientCommands.literal("select")
                                    .executes(ctx -> {
                                        selectionController.toggleSelectionMode(ctx.getSource().getClient());
                                        return 1;
                                    }))
                            .then(ClientCommands.literal("selection")
                                    .executes(ctx -> showSelection(ctx.getSource(), selectionController))
                                    .then(ClientCommands.literal("clear")
                                            .executes(ctx -> {
                                                selectionController.clearSelectionAndLocalDrawings();
                                                ctx.getSource().sendFeedback(Component.translatable("graffiti.chat.selection_cleared")
                                                        .withStyle(ChatFormatting.GRAY));
                                                return 1;
                                            })))
                            .then(ClientCommands.literal("reconnect")
                                    .executes(ctx -> {
                                        String msg = worldContextManager.requestReconnect(ctx.getSource().getClient());
                                        ctx.getSource().sendFeedback(Component.literal(msg)
                                                .withStyle(ChatFormatting.AQUA));
                                        return 1;
                                    }))
                            .then(ClientCommands.literal("code")
                                    .executes(ctx -> showRoomCode(ctx.getSource(), config, worldContextManager))
                                    .then(ClientCommands.literal("list")
                                            .executes(ctx -> listRoomCodes(ctx.getSource(), config)))
                                    .then(ClientCommands.literal("clear")
                                            .executes(ctx -> clearRoomCode(ctx.getSource(), worldContextManager)))
                                    .then(ClientCommands.literal("trust")
                                            .executes(ctx -> trustRoomHostKey(ctx.getSource(), worldContextManager)))
                                    .then(ClientCommands.argument("code", StringArgumentType.word())
                                            .executes(ctx -> setRoomCode(ctx.getSource(), worldContextManager,
                                                    StringArgumentType.getString(ctx, "code")))))
                            .then(ClientCommands.literal("reload")
                                    .executes(ctx -> {
                                        config.reloadFromDisk();
                                        try {
                                            config.validateConfiguredUris();
                                            worldContextManager.onConfigReloaded(ctx.getSource().getClient());
                                            ctx.getSource().sendFeedback(Component.translatable(
                                                    "graffiti.chat.config_reloaded", config.getRelayUrl())
                                                    .withStyle(ChatFormatting.GREEN));
                                        } catch (IllegalArgumentException e) {
                                            ctx.getSource().sendFeedback(Component.translatable(
                                                    "graffiti.chat.config_invalid", e.getMessage())
                                                    .withStyle(ChatFormatting.RED));
                                        }
                                        return 1;
                                    }))
                            .then(ClientCommands.literal("restore")
                                    .executes(ctx -> executeRestore(ctx.getSource(), worldContextManager,
                                            GraffitiProtocol.RESTORE_ACTION_LIST, 0L))
                                    .then(ClientCommands.literal("list")
                                            .executes(ctx -> executeRestore(ctx.getSource(), worldContextManager,
                                                    GraffitiProtocol.RESTORE_ACTION_LIST, 0L)))
                                    .then(ClientCommands.literal("last")
                                            .executes(ctx -> executeRestore(ctx.getSource(), worldContextManager,
                                                    GraffitiProtocol.RESTORE_ACTION_LAST, 0L)))
                                    .then(ClientCommands.argument("id", LongArgumentType.longArg(1L))
                                            .executes(ctx -> executeRestore(ctx.getSource(), worldContextManager,
                                                    GraffitiProtocol.RESTORE_ACTION_BY_ID,
                                                    LongArgumentType.getLong(ctx, "id")))))
                            .then(ClientCommands.literal("whitelist")
                                    .then(ClientCommands.literal("add")
                                            .then(ClientCommands.argument("player", StringArgumentType.word())
                                                    .suggests((ctx, builder) -> suggestWhitelistTargets(
                                                            ctx.getSource(), worldContextManager, false, builder))
                                                    .executes(ctx -> executeWhitelist(
                                                            ctx.getSource(),
                                                            worldContextManager,
                                                            GraffitiProtocol.ADMIN_ACTION_ADD,
                                                            StringArgumentType.getString(ctx, "player")))))
                                    .then(ClientCommands.literal("remove")
                                            .then(ClientCommands.argument("player", StringArgumentType.word())
                                                    .suggests((ctx, builder) -> suggestWhitelistTargets(
                                                            ctx.getSource(), worldContextManager, true, builder))
                                                    .executes(ctx -> executeWhitelist(
                                                            ctx.getSource(),
                                                            worldContextManager,
                                                            GraffitiProtocol.ADMIN_ACTION_REMOVE,
                                                            StringArgumentType.getString(ctx, "player")))))
                                    .then(ClientCommands.literal("list")
                                            .executes(ctx -> executeWhitelist(
                                                    ctx.getSource(),
                                                    worldContextManager,
                                                    GraffitiProtocol.ADMIN_ACTION_LIST,
                                                    ""))))
                            .then(ClientCommands.literal("mirror")
                                    .then(ClientCommands.literal("add")
                                            .then(ClientCommands.argument("server", StringArgumentType.word())
                                                    .suggests((ctx, builder) -> suggestMirrorServers(
                                                            worldContextManager, builder))
                                                    .executes(ctx -> executeMirrorAdd(
                                                            ctx.getSource(),
                                                            worldContextManager,
                                                            StringArgumentType.getString(ctx, "server"),
                                                            ""))
                                                    .then(ClientCommands.argument("targets", StringArgumentType.greedyString())
                                                            .suggests((ctx, builder) -> suggestMirrorTargets(
                                                                    worldContextManager,
                                                                    StringArgumentType.getString(ctx, "server"),
                                                                    false,
                                                                    builder))
                                                            .executes(ctx -> executeMirrorAdd(
                                                                    ctx.getSource(),
                                                                    worldContextManager,
                                                                    StringArgumentType.getString(ctx, "server"),
                                                                    StringArgumentType.getString(ctx, "targets"))))))
                                    .then(ClientCommands.literal("remove")
                                            .then(ClientCommands.argument("server", StringArgumentType.word())
                                                    .suggests((ctx, builder) -> suggestMirrorServers(
                                                            worldContextManager, builder))
                                                    .then(ClientCommands.argument("targets", StringArgumentType.greedyString())
                                                            .suggests((ctx, builder) -> suggestMirrorTargets(
                                                                    worldContextManager,
                                                                    StringArgumentType.getString(ctx, "server"),
                                                                    true,
                                                                    builder))
                                                            .executes(ctx -> executeMirrorRemove(
                                                                    ctx.getSource(),
                                                                    worldContextManager,
                                                                    StringArgumentType.getString(ctx, "server"),
                                                                    StringArgumentType.getString(ctx, "targets"))))))
                                    .then(ClientCommands.literal("list")
                                            .executes(ctx -> executeMirrorList(ctx.getSource(), worldContextManager))))
            );
        });
    }

    private static int showWhyNoGraffiti(
            FabricClientCommandSource source,
            GraffitiConfig config,
            WorldContextManager manager,
            SelectionController selectionController) {
        WorldContextManager.DiagnosticSnapshot snap = manager.snapshot();
        GraffitiDiagnostics.DiagnosisReport report = GraffitiDiagnostics.analyze(
                snap, config, selectionController.getSelectKeyDisplayName());
        for (Component line : report.allLines()) {
            source.sendFeedback(line);
        }
        String clipboardText = report.toClipboardText();
        source.sendFeedback(Component.translatable("graffiti.cmd.why.copy_btn")
                .withStyle(style -> style
                        .withColor(ChatFormatting.AQUA)
                        .withUnderlined(true)
                        .withClickEvent(new ClickEvent.CopyToClipboard(clipboardText))
                        .withHoverEvent(new HoverEvent.ShowText(
                                Component.translatable("graffiti.cmd.why.copy_hover")))));
        return 1;
    }

    private static int showStatus(
            FabricClientCommandSource source,
            GraffitiConfig config,
            WorldContextManager manager,
            SelectionController selectionController) {
        WorldContextManager.DiagnosticSnapshot snap = manager.snapshot();
        source.sendFeedback(Component.translatable("graffiti.cmd.status.header")
                .withStyle(ChatFormatting.AQUA));

        if (!snap.syncEnabled()) {
            source.sendFeedback(Component.translatable("graffiti.cmd.ctx.disabled", snap.disabledReason())
                    .withStyle(ChatFormatting.YELLOW));
            source.sendFeedback(Component.translatable("graffiti.cmd.status.hint",
                    selectionController.getSelectKeyDisplayName()).withStyle(ChatFormatting.GRAY));
            return 1;
        }

        source.sendFeedback(kvComponent("graffiti.cmd.ctx.ws_state",
                GraffitiDiagnostics.wsStateLabel(snap.wsState()).withStyle(GraffitiDiagnostics.wsStateColor(snap.wsState()))));

        GraffitiProtocol.ContextAck ack = snap.contextAck();
        if (ack != null) {
            source.sendFeedback(kv("graffiti.cmd.status.world", ack.serverName(), ChatFormatting.GREEN));
            source.sendFeedback(kvComponent("graffiti.cmd.ctx.role",
                    Component.translatable(snap.isAdmin() ? "graffiti.cmd.ctx.role_admin" : "graffiti.cmd.ctx.role_player")
                            .withStyle(snap.isAdmin() ? ChatFormatting.GREEN : ChatFormatting.GRAY)));
        } else if (manager.getLastServerErrorCode() != 0) {
            source.sendFeedback(kvComponent("graffiti.cmd.ctx.server_error",
                    WorldContextManager.formatPlayerError(
                            manager.getLastServerErrorCode(),
                            manager.getLastServerErrorRawMessage()).withStyle(ChatFormatting.RED)));
        } else {
            source.sendFeedback(kvComponent("graffiti.cmd.status.world",
                    Component.translatable(snap.worldContextPending()
                            ? "graffiti.cmd.ctx.world_ctx_pending"
                            : "graffiti.cmd.ctx.waiting_ctx_ack").withStyle(ChatFormatting.YELLOW)));
        }

        source.sendFeedback(kv("graffiti.cmd.ctx.server_url",
                snap.roomCode().isBlank() ? config.getServerUrl() : config.getRelayUrl(), ChatFormatting.GRAY));
        if (!snap.roomCode().isBlank()) {
            String nodeDisplay = snap.connectedNodeName().isBlank()
                    ? snap.roomCode()
                    : snap.connectedNodeName() + " [" + snap.roomCode() + "]";
            source.sendFeedback(kv("graffiti.cmd.ctx.room_node", nodeDisplay,
                    snap.connectedNodeName().isBlank() ? ChatFormatting.YELLOW : ChatFormatting.GREEN));
        }
        source.sendFeedback(Component.translatable("graffiti.cmd.status.hint",
                selectionController.getSelectKeyDisplayName()).withStyle(ChatFormatting.GRAY));
        return 1;
    }

    private static int showRoomCode(
            FabricClientCommandSource source,
            GraffitiConfig config,
            WorldContextManager manager) {
        WorldContextManager.DiagnosticSnapshot snap = manager.snapshot();
        if (snap.normalizedAddress().isBlank()) {
            return listRoomCodes(source, config);
        }
        String bound = config.getRoomCodeForServer(snap.normalizedAddress());
        if (bound == null || bound.isBlank()) {
            source.sendFeedback(Component.translatable("graffiti.cmd.code.none_for_server", snap.normalizedAddress())
                    .withStyle(ChatFormatting.YELLOW));
        } else {
            String label = snap.connectedNodeName().isBlank()
                    ? bound
                    : snap.connectedNodeName() + " [" + bound + "]";
            source.sendFeedback(Component.translatable("graffiti.cmd.code.current",
                    snap.normalizedAddress(), label).withStyle(ChatFormatting.GREEN));
        }
        return 1;
    }

    private static int listRoomCodes(FabricClientCommandSource source, GraffitiConfig config) {
        Map<String, String> all = config.getServerCodes();
        source.sendFeedback(Component.translatable("graffiti.cmd.code.list_header", all.size())
                .withStyle(ChatFormatting.AQUA));
        if (all.isEmpty()) {
            source.sendFeedback(Component.translatable("graffiti.cmd.code.list_empty")
                    .withStyle(ChatFormatting.GRAY));
            return 1;
        }
        for (Map.Entry<String, String> entry : all.entrySet()) {
            source.sendFeedback(Component.literal(" - " + entry.getKey() + " -> ")
                    .withStyle(ChatFormatting.GRAY)
                    .append(Component.literal(entry.getValue()).withStyle(ChatFormatting.WHITE)));
        }
        return 1;
    }

    private static int setRoomCode(
            FabricClientCommandSource source,
            WorldContextManager manager,
            String rawCode) {
        try {
            GraffitiE2E.parseInviteCode(rawCode);
            String applied = manager.setRoomCodeForCurrentServer(source.getClient(), rawCode);
            source.sendFeedback(Component.translatable("graffiti.cmd.code.bound",
                    applied, manager.getCurrentNormalizedAddress()).withStyle(ChatFormatting.GREEN));
        } catch (IllegalArgumentException e) {
            source.sendFeedback(Component.translatable("graffiti.cmd.code.invalid", e.getMessage())
                    .withStyle(ChatFormatting.RED));
        } catch (IllegalStateException e) {
            source.sendFeedback(Component.literal(e.getMessage()).withStyle(ChatFormatting.RED));
        }
        return 1;
    }

    private static int clearRoomCode(FabricClientCommandSource source, WorldContextManager manager) {
        String addr = manager.getCurrentNormalizedAddress();
        if (addr.isBlank()) {
            source.sendFeedback(Component.translatable("graffiti.cmd.code.multiplayer_required")
                    .withStyle(ChatFormatting.RED));
            return 1;
        }
        if (manager.clearRoomCodeForCurrentServer(source.getClient())) {
            source.sendFeedback(Component.translatable("graffiti.cmd.code.cleared", addr)
                    .withStyle(ChatFormatting.YELLOW));
        } else {
            source.sendFeedback(Component.translatable("graffiti.cmd.code.none_for_server", addr)
                    .withStyle(ChatFormatting.GRAY));
        }
        return 1;
    }

    private static int trustRoomHostKey(FabricClientCommandSource source, WorldContextManager manager) {
        if (manager.getCurrentNormalizedAddress().isBlank()) {
            source.sendFeedback(Component.translatable("graffiti.cmd.code.multiplayer_required")
                    .withStyle(ChatFormatting.RED));
            return 1;
        }
        if (manager.isRelayInviteTargetForCurrentServer(source.getClient())) {
            source.sendFeedback(Component.translatable("graffiti.cmd.code.trust_relay_disabled")
                    .withStyle(ChatFormatting.RED));
            return 1;
        }
        manager.trustHostKeyForCurrentServer(source.getClient());
        source.sendFeedback(Component.translatable("graffiti.cmd.code.trusted")
                .withStyle(ChatFormatting.YELLOW));
        return 1;
    }

    private static int showContext(
            FabricClientCommandSource source,
            GraffitiConfig config,
            WorldContextManager manager) {
        WorldContextManager.DiagnosticSnapshot snap = manager.snapshot();
        source.sendFeedback(Component.translatable("graffiti.cmd.ctx.header")
                .withStyle(ChatFormatting.AQUA));

        if (!snap.syncEnabled()) {
            source.sendFeedback(Component.translatable("graffiti.cmd.ctx.disabled", snap.disabledReason())
                    .withStyle(ChatFormatting.YELLOW));
            if (!snap.rawAddress().isEmpty()) {
                source.sendFeedback(Component.translatable("graffiti.cmd.ctx.address", snap.rawAddress())
                        .withStyle(ChatFormatting.GRAY));
            }
            return 1;
        }

        source.sendFeedback(kv("graffiti.cmd.ctx.server_url",
                snap.roomCode().isBlank() ? config.getServerUrl() : config.getRelayUrl(), ChatFormatting.WHITE));
        if (!snap.roomCode().isBlank()) {
            String nodeDisplay = snap.connectedNodeName().isBlank()
                    ? snap.roomCode()
                    : snap.connectedNodeName() + " [" + snap.roomCode() + "]";
            source.sendFeedback(kv("graffiti.cmd.ctx.room_node", nodeDisplay,
                    snap.connectedNodeName().isBlank() ? ChatFormatting.YELLOW : ChatFormatting.GREEN));
        }
        if (!snap.connectedNodeId().isBlank()) {
            source.sendFeedback(kv("graffiti.cmd.ctx.e2e_node", snap.connectedNodeId() + " (E2E AES-256-GCM)", ChatFormatting.AQUA));
        }
        source.sendFeedback(kvComponent("graffiti.cmd.ctx.ws_state",
                GraffitiDiagnostics.wsStateLabel(snap.wsState())
                        .append(" — ")
                        .append(Component.literal(snap.wsStatusMessage()))
                        .withStyle(GraffitiDiagnostics.wsStateColor(snap.wsState()))));
        if (snap.wsState() == GraffitiWsClient.ConnectionState.AUTHENTICATED) {
            source.sendFeedback(kvComponent("graffiti.cmd.ctx.role",
                    Component.translatable(snap.isAdmin() ? "graffiti.cmd.ctx.role_admin" : "graffiti.cmd.ctx.role_player")
                            .withStyle(snap.isAdmin() ? ChatFormatting.GREEN : ChatFormatting.GRAY)));
        }
        source.sendFeedback(kv("graffiti.cmd.ctx.mc_raw", snap.rawAddress(), ChatFormatting.WHITE));
        source.sendFeedback(kv("graffiti.cmd.ctx.mc_norm", snap.normalizedAddress(), ChatFormatting.GRAY));

        GraffitiProtocol.ContextAck ack = snap.contextAck();
        if (ack != null) {
            source.sendFeedback(kv("graffiti.cmd.ctx.logical_server",
                    ack.serverName() + " (#" + ack.serverId() + ")", ChatFormatting.GREEN));
            source.sendFeedback(kv("graffiti.cmd.ctx.backend",
                    ack.backendName() + " (#" + ack.backendId() + ")", ChatFormatting.GREEN));
            source.sendFeedback(kv("graffiti.cmd.ctx.resolution_method", ack.method(), ChatFormatting.AQUA));
        } else {
            source.sendFeedback(kvComponent("graffiti.cmd.ctx.backend",
                    Component.translatable(snap.worldContextPending()
                            ? "graffiti.cmd.ctx.world_ctx_pending"
                            : "graffiti.cmd.ctx.waiting_ctx_ack").withStyle(ChatFormatting.YELLOW)));
        }
        if (snap.lastServerError() != null && !snap.lastServerError().isEmpty()) {
            source.sendFeedback(kvComponent("graffiti.cmd.ctx.server_error",
                    WorldContextManager.formatPlayerError(
                            manager.getLastServerErrorCode(),
                            manager.getLastServerErrorRawMessage()).withStyle(ChatFormatting.RED)));
        }

        source.sendFeedback(kvComponent("graffiti.cmd.ctx.dimension",
                Component.translatable("graffiti.cmd.ctx.dimension_value", snap.dimId(), snap.dimTypeId())
                        .withStyle(ChatFormatting.WHITE)));
        source.sendFeedback(kv("graffiti.cmd.ctx.biome_seed", String.valueOf(snap.biomeZoomSeed()), ChatFormatting.GRAY));
        source.sendFeedback(kv("graffiti.cmd.ctx.external_world_id",
                snap.externalWorldId().isEmpty()
                        ? GraffitiText.tr("graffiti.cmd.ctx.none")
                        : snap.externalWorldId() + " (" + snap.externalWorldSource() + ")",
                snap.externalWorldId().isEmpty() ? ChatFormatting.GRAY : ChatFormatting.GREEN));
        source.sendFeedback(kvComponent("graffiti.cmd.ctx.origin",
                Component.translatable(snap.viaLogin() ? "graffiti.cmd.ctx.origin_login" : "graffiti.cmd.ctx.origin_respawn")
                        .withStyle(ChatFormatting.GRAY)));
        source.sendFeedback(kvComponent("graffiti.cmd.ctx.fingerprints",
                Component.translatable("graffiti.cmd.ctx.fingerprints_value",
                        snap.chunksScanned(),
                        snap.significantChunksFound(),
                        snap.fingerprintsSent(),
                        snap.fingerprintsPending()).withStyle(ChatFormatting.GRAY)));
        source.sendFeedback(kvComponent("graffiti.cmd.ctx.subscription",
                (snap.lastSubscribedCenter() == null
                        ? Component.translatable("graffiti.cmd.ctx.inactive")
                        : Component.translatable("graffiti.cmd.ctx.subscription_value",
                        snap.lastSubscribedCenter().x(),
                        snap.lastSubscribedCenter().z(),
                        config.getSubscribeRadiusChunks()))
                        .withStyle(ChatFormatting.GRAY)));
        return 1;
    }

    private static int showSelection(FabricClientCommandSource source, SelectionController controller) {
        ScreenSelection sel = controller.getConfirmedSelection();
        if (sel == null) {
            source.sendFeedback(Component.translatable("graffiti.chat.no_confirmed_selection",
                    controller.getSelectKeyDisplayName()).withStyle(ChatFormatting.GRAY));
            return 1;
        }
        FrozenCameraSnapshot cam = sel.cameraSnapshot();
        source.sendFeedback(Component.translatable("graffiti.cmd.sel.header").withStyle(ChatFormatting.AQUA));
        source.sendFeedback(kvComponent("graffiti.cmd.sel.window",
                Component.translatable("graffiti.cmd.sel.window_value",
                        sel.pixelWidth(sel.capturedGuiWidth()),
                        sel.pixelHeight(sel.capturedGuiHeight()),
                        sel.capturedGuiWidth(),
                        sel.capturedGuiHeight()).withStyle(ChatFormatting.WHITE)));
        source.sendFeedback(kvComponent("graffiti.cmd.sel.camera",
                Component.translatable("graffiti.cmd.sel.camera_value",
                        String.format("%.2f", cam.position().x),
                        String.format("%.2f", cam.position().y),
                        String.format("%.2f", cam.position().z),
                        String.format("%.1f", cam.yRot()),
                        String.format("%.1f", cam.xRot()),
                        String.format("%.1f", cam.fovDegrees()))
                        .withStyle(ChatFormatting.GRAY)));
        source.sendFeedback(kvComponent("graffiti.cmd.sel.coverage",
                Component.translatable("graffiti.cmd.sel.coverage_value",
                        sel.coverage().coveragePercent(),
                        sel.coverage().uniqueBlocks(),
                        sel.coverage().uniqueSurfaces())
                        .withStyle(sel.coverage().hitRays() > 0 ? ChatFormatting.GREEN : ChatFormatting.RED)));
        CanvasDraft draft = controller.getConfirmedDraft();
        if (draft != null) {
            source.sendFeedback(kvComponent("graffiti.cmd.sel.last_drawing",
                    Component.translatable("graffiti.cmd.sel.last_drawing_value",
                            draft.layers().size(),
                            draft.totalPaintedTexels()).withStyle(ChatFormatting.AQUA)));
        }
        return 1;
    }

    private static int executeRestore(
            FabricClientCommandSource source,
            WorldContextManager manager,
            int action,
            long drawingId) {
        if (!manager.requestRestore(action, drawingId)) {
            source.sendFeedback(Component.translatable("graffiti.cmd.restore.unavailable")
                    .withStyle(ChatFormatting.RED));
            return 0;
        }
        return 1;
    }

    private static int executeWhitelist(
            FabricClientCommandSource source,
            WorldContextManager manager,
            int action,
            String rawTarget) {
        if (!checkAdminAccess(source, manager)) {
            return 0;
        }
        String target = rawTarget == null ? "" : rawTarget.trim();
        if (action != GraffitiProtocol.ADMIN_ACTION_LIST && target.isEmpty()) {
            source.sendFeedback(Component.translatable("graffiti.cmd.whitelist.usage")
                    .withStyle(ChatFormatting.RED));
            return 0;
        }
        if (!manager.requestWhitelist(action, target)) {
            source.sendFeedback(Component.translatable("graffiti.cmd.admin.send_failed")
                    .withStyle(ChatFormatting.RED));
            return 0;
        }
        return 1;
    }

    private static int executeMirrorAdd(
            FabricClientCommandSource source,
            WorldContextManager manager,
            String rawServer,
            String rawTargets) {
        if (!checkAdminAccess(source, manager)) {
            return 0;
        }
        List<String> addresses = splitWhitespaceTokens(rawTargets);
        if (addresses.isEmpty()) {
            String current = manager.getCurrentRawAddress();
            if (current == null || current.isBlank()) {
                source.sendFeedback(Component.translatable("graffiti.cmd.mirror.no_address_available")
                        .withStyle(ChatFormatting.RED));
                return 0;
            }
            addresses = List.of(current);
        }
        if (!manager.requestMirror(GraffitiProtocol.ADMIN_ACTION_ADD, false, rawServer.trim(), addresses)) {
            source.sendFeedback(Component.translatable("graffiti.cmd.admin.send_failed")
                    .withStyle(ChatFormatting.RED));
            return 0;
        }
        return 1;
    }

    private static int executeMirrorRemove(
            FabricClientCommandSource source,
            WorldContextManager manager,
            String rawServer,
            String rawTargets) {
        if (!checkAdminAccess(source, manager)) {
            return 0;
        }
        List<String> tokens = splitWhitespaceTokens(rawTargets);
        if (tokens.isEmpty()) {
            source.sendFeedback(Component.translatable("graffiti.cmd.mirror.remove_usage")
                    .withStyle(ChatFormatting.RED));
            return 0;
        }
        boolean removeAll = tokens.size() == 1 && "all".equalsIgnoreCase(tokens.get(0));
        if (!removeAll && tokens.stream().anyMatch(tok -> "all".equalsIgnoreCase(tok))) {
            source.sendFeedback(Component.translatable("graffiti.cmd.mirror.all_must_be_alone")
                    .withStyle(ChatFormatting.RED));
            return 0;
        }
        List<String> addresses = removeAll ? List.of() : tokens;
        if (!manager.requestMirror(GraffitiProtocol.ADMIN_ACTION_REMOVE, removeAll, rawServer.trim(), addresses)) {
            source.sendFeedback(Component.translatable("graffiti.cmd.admin.send_failed")
                    .withStyle(ChatFormatting.RED));
            return 0;
        }
        return 1;
    }

    private static int executeMirrorList(
            FabricClientCommandSource source,
            WorldContextManager manager) {
        if (!checkAdminAccess(source, manager)) {
            return 0;
        }
        if (!manager.requestMirror(GraffitiProtocol.ADMIN_ACTION_LIST, false, "", List.of())) {
            source.sendFeedback(Component.translatable("graffiti.cmd.admin.send_failed")
                    .withStyle(ChatFormatting.RED));
            return 0;
        }
        return 1;
    }

    private static boolean checkAdminAccess(FabricClientCommandSource source, WorldContextManager manager) {
        Optional<Component> err = manager.checkAdminCommandAccess();
        if (err.isPresent()) {
            source.sendFeedback(err.get().copy().withStyle(ChatFormatting.RED));
            return false;
        }
        return true;
    }

    private static CompletableFuture<Suggestions> suggestWhitelistTargets(
            FabricClientCommandSource source,
            WorldContextManager manager,
            boolean includeKnownWhitelist,
            SuggestionsBuilder builder) {
        if (!manager.isAuthenticatedAdmin()) {
            return Suggestions.empty();
        }
        Set<String> candidates = new LinkedHashSet<>();
        for (String name : source.getOnlinePlayerNames()) {
            if (name != null && !name.isBlank()) {
                candidates.add(name);
            }
        }
        if (includeKnownWhitelist) {
            for (String name : manager.getKnownWhitelistNames()) {
                addIfCaseInsensitiveAbsent(candidates, name);
            }
        }
        return SharedSuggestionProvider.suggest(candidates, builder);
    }

    private static CompletableFuture<Suggestions> suggestMirrorServers(
            WorldContextManager manager,
            SuggestionsBuilder builder) {
        if (!manager.isAuthenticatedAdmin()) {
            return Suggestions.empty();
        }
        return SharedSuggestionProvider.suggest(manager.getKnownMirrorServerNames(), builder);
    }

    private static CompletableFuture<Suggestions> suggestMirrorTargets(
            WorldContextManager manager,
            String serverName,
            boolean isRemove,
            SuggestionsBuilder builder) {
        if (!manager.isAuthenticatedAdmin()) {
            return Suggestions.empty();
        }
        String remaining = builder.getRemaining();
        int lastSpace = remaining.lastIndexOf(' ');
        SuggestionsBuilder activeBuilder = lastSpace >= 0
                ? builder.createOffset(builder.getStart() + lastSpace + 1)
                : builder;

        String prefix = lastSpace >= 0 ? remaining.substring(0, lastSpace) : "";
        List<String> alreadyTyped = splitWhitespaceTokens(prefix);

        Set<String> candidates = new LinkedHashSet<>();
        if (isRemove && alreadyTyped.isEmpty()) {
            candidates.add("all");
        }
        if (isRemove) {
            for (String known : manager.getKnownMirrorAddresses(serverName)) {
                addIfCaseInsensitiveAbsent(candidates, known);
            }
        }
        String normAddr = manager.getCurrentNormalizedAddress();
        if (normAddr != null && !normAddr.isBlank()) {
            addIfCaseInsensitiveAbsent(candidates, normAddr);
        }
        String rawAddr = manager.getCurrentRawAddress();
        if (rawAddr != null && !rawAddr.isBlank()) {
            addIfCaseInsensitiveAbsent(candidates, rawAddr);
        }

        for (String typed : alreadyTyped) {
            candidates.removeIf(c -> c.equalsIgnoreCase(typed));
        }
        return SharedSuggestionProvider.suggest(candidates, activeBuilder);
    }

    private static void addIfCaseInsensitiveAbsent(Set<String> target, String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return;
        }
        for (String existing : target) {
            if (existing.equalsIgnoreCase(candidate)) {
                return;
            }
        }
        target.add(candidate);
    }

    private static List<String> splitWhitespaceTokens(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String[] parts = raw.trim().split("\\s+");
        List<String> out = new ArrayList<>(parts.length);
        for (String part : parts) {
            if (!part.isBlank()) {
                out.add(part);
            }
        }
        return out;
    }

    private static Component kv(String keyTranslationKey, String value, ChatFormatting valueColor) {
        return Component.empty().append(Component.translatable(keyTranslationKey)).append(": ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal(value).withStyle(valueColor));
    }

    private static Component kvComponent(String keyTranslationKey, Component valueComponent) {
        return Component.empty().append(Component.translatable(keyTranslationKey)).append(": ")
                .withStyle(ChatFormatting.GRAY)
                .append(valueComponent);
    }
}
