package dev.graffiti.command;

import dev.graffiti.config.GraffitiConfig;
import dev.graffiti.net.GraffitiProtocol;
import dev.graffiti.net.GraffitiWsClient;
import dev.graffiti.world.WorldContextManager;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure diagnostic analyzer for /whynograffiti (and /graffiti why).
 */
public final class GraffitiDiagnostics {
    public enum DiagnosisCode {
        ACCESS_OK,
        CONFIG_INVALID,
        NO_ROOM_CODE,
        SYNC_DISABLED_SINGLEPLAYER,
        SYNC_DISABLED_REALMS,
        SYNC_DISABLED_LAN,
        SYNC_DISABLED_NO_SERVER,
        UNKNOWN_ROOM_CODE,
        HOST_OFFLINE,
        NODE_BUSY,
        HOST_KEY_MISMATCH,
        NOT_WHITELISTED,
        UNAUTHORIZED,
        BAD_PROTOCOL,
        NO_MINECRAFT_TOKEN,
        MOJANG_AUTH_FAILED,
        AUTOCONNECT_DISABLED,
        WS_CONNECT_FAILED,
        WS_CONNECTING,
        WS_DISCONNECTED,
        SERVER_NOT_REGISTERED,
        CONTEXT_SERVER_ERROR,
        WORLD_CONTEXT_PENDING,
        WAITING_CONTEXT_ACK
    }

    public record DiagnosisReport(
            DiagnosisCode code,
            boolean accessGranted,
            Component summaryLine,
            Component hintLine,
            List<Component> detailLines) {
        public List<Component> allLines() {
            List<Component> out = new ArrayList<>(detailLines.size() + 3);
            out.add(Component.translatable("graffiti.cmd.why.header").withStyle(ChatFormatting.AQUA));
            out.add(summaryLine);
            out.add(hintLine);
            out.addAll(detailLines);
            return out;
        }

        public String toClipboardText() {
            StringBuilder sb = new StringBuilder();
            List<Component> lines = allLines();
            for (int i = 0; i < lines.size(); i++) {
                if (i > 0) {
                    sb.append('\n');
                }
                sb.append(lines.get(i).getString());
            }
            return sb.toString();
        }
    }

    private GraffitiDiagnostics() {
    }

    public static DiagnosisReport analyze(
            WorldContextManager.DiagnosticSnapshot snap,
            GraffitiConfig config,
            String selectKeyDisplay) {
        String keyLabel = (selectKeyDisplay == null || selectKeyDisplay.isBlank()) ? "G" : selectKeyDisplay;

        String configError = null;
        try {
            config.validateConfiguredUris();
            if (!snap.normalizedAddress().isBlank()) {
                config.resolveTarget(snap.normalizedAddress());
            }
        } catch (IllegalArgumentException e) {
            configError = e.getMessage();
        }

        DiagnosisCode code;
        MutableComponent reason;
        MutableComponent hint;
        ChatFormatting statusColor = ChatFormatting.RED;

        if (configError != null) {
            code = DiagnosisCode.CONFIG_INVALID;
            reason = Component.translatable("graffiti.cmd.why.reason.config_invalid", configError);
            hint = Component.translatable("graffiti.cmd.why.hint.config_invalid");
        } else if (!snap.syncEnabled()) {
            switch (snap.syncDisabledKind()) {
                case NO_ROOM_CODE -> {
                    code = DiagnosisCode.NO_ROOM_CODE;
                    if (config.hasClearedLegacyCodeForServer(snap.normalizedAddress())) {
                        reason = Component.translatable("graffiti.cmd.why.reason.legacy_code_removed");
                        hint = Component.translatable("graffiti.cmd.why.hint.legacy_code_removed");
                    } else {
                        reason = Component.translatable("graffiti.cmd.why.reason.no_room_code");
                        hint = Component.translatable("graffiti.cmd.why.hint.no_room_code", keyLabel);
                    }
                    statusColor = ChatFormatting.YELLOW;
                }
                case SINGLEPLAYER -> {
                    code = DiagnosisCode.SYNC_DISABLED_SINGLEPLAYER;
                    reason = Component.translatable("graffiti.cmd.why.reason.singleplayer");
                    hint = Component.translatable("graffiti.cmd.why.hint.singleplayer", keyLabel);
                    statusColor = ChatFormatting.YELLOW;
                }
                case REALMS -> {
                    code = DiagnosisCode.SYNC_DISABLED_REALMS;
                    reason = Component.translatable("graffiti.cmd.why.reason.realms");
                    hint = Component.translatable("graffiti.cmd.why.hint.multiplayer_only");
                    statusColor = ChatFormatting.YELLOW;
                }
                case LAN -> {
                    code = DiagnosisCode.SYNC_DISABLED_LAN;
                    reason = Component.translatable("graffiti.cmd.why.reason.lan");
                    hint = Component.translatable("graffiti.cmd.why.hint.multiplayer_only");
                    statusColor = ChatFormatting.YELLOW;
                }
                default -> {
                    code = DiagnosisCode.SYNC_DISABLED_NO_SERVER;
                    reason = Component.translatable("graffiti.cmd.why.reason.no_server", safe(snap.disabledReason(), "-"));
                    hint = Component.translatable("graffiti.cmd.why.hint.no_server");
                }
            }
        } else if (snap.wsState() != GraffitiWsClient.ConnectionState.AUTHENTICATED) {
            int errCode = snap.lastServerErrorCode();
            if (snap.wsFailureKind() == GraffitiWsClient.FailureKind.HOST_KEY_MISMATCH) {
                code = DiagnosisCode.HOST_KEY_MISMATCH;
                reason = Component.translatable("graffiti.cmd.why.reason.host_key_mismatch", safe(snap.connectedNodeId(), "-"));
                hint = Component.translatable("graffiti.cmd.why.hint.host_key_mismatch");
            } else if (errCode == 12 || snap.wsFailureKind() == GraffitiWsClient.FailureKind.UNKNOWN_ROOM_CODE) {
                code = DiagnosisCode.UNKNOWN_ROOM_CODE;
                reason = Component.translatable("graffiti.cmd.why.reason.unknown_room_code", safe(snap.roomCode(), "-"));
                hint = Component.translatable("graffiti.cmd.why.hint.unknown_room_code");
            } else if (errCode == 13 || snap.wsFailureKind() == GraffitiWsClient.FailureKind.HOST_OFFLINE) {
                code = DiagnosisCode.HOST_OFFLINE;
                reason = Component.translatable("graffiti.cmd.why.reason.host_offline", safe(snap.roomCode(), "-"));
                hint = Component.translatable("graffiti.cmd.why.hint.host_offline");
                statusColor = ChatFormatting.YELLOW;
            } else if (errCode == 14 || snap.wsFailureKind() == GraffitiWsClient.FailureKind.NODE_BUSY) {
                code = DiagnosisCode.NODE_BUSY;
                reason = Component.translatable("graffiti.cmd.why.reason.node_busy", safe(snap.roomCode(), "-"));
                hint = Component.translatable("graffiti.cmd.why.hint.node_busy");
                statusColor = ChatFormatting.YELLOW;
            } else if (errCode == 3) {
                code = DiagnosisCode.NOT_WHITELISTED;
                reason = Component.translatable("graffiti.cmd.why.reason.not_whitelisted");
                hint = Component.translatable("graffiti.cmd.why.hint.not_whitelisted",
                        safe(snap.playerName(), "<name>"));
            } else if (errCode == 2) {
                code = DiagnosisCode.UNAUTHORIZED;
                reason = Component.translatable("graffiti.cmd.why.reason.unauthorized");
                hint = Component.translatable("graffiti.cmd.why.hint.unauthorized");
            } else if (errCode == 1) {
                code = DiagnosisCode.BAD_PROTOCOL;
                reason = Component.translatable("graffiti.cmd.why.reason.bad_protocol");
                hint = Component.translatable("graffiti.cmd.why.hint.bad_protocol");
            } else if (snap.wsFailureKind() == GraffitiWsClient.FailureKind.MISSING_MINECRAFT_TOKEN
                    || !snap.hasMinecraftSessionToken()) {
                code = DiagnosisCode.NO_MINECRAFT_TOKEN;
                reason = Component.translatable("graffiti.cmd.why.reason.no_mc_token");
                hint = Component.translatable("graffiti.cmd.why.hint.no_mc_token");
            } else if (snap.wsFailureKind() == GraffitiWsClient.FailureKind.MOJANG_AUTH_FAILED) {
                code = DiagnosisCode.MOJANG_AUTH_FAILED;
                reason = Component.translatable("graffiti.cmd.why.reason.mojang_failed", safe(snap.wsStatusMessage(), "-"));
                hint = Component.translatable("graffiti.cmd.why.hint.mojang_failed");
            } else if (snap.wsFailureKind() == GraffitiWsClient.FailureKind.AUTO_CONNECT_DISABLED
                    || (!snap.autoConnectEnabled() && snap.wsState() == GraffitiWsClient.ConnectionState.DISCONNECTED)) {
                code = DiagnosisCode.AUTOCONNECT_DISABLED;
                reason = Component.translatable("graffiti.cmd.why.reason.autoconnect_disabled");
                hint = Component.translatable("graffiti.cmd.why.hint.autoconnect_disabled");
                statusColor = ChatFormatting.YELLOW;
            } else if (snap.wsState() == GraffitiWsClient.ConnectionState.CONNECTING
                    || snap.wsState() == GraffitiWsClient.ConnectionState.AUTHENTICATING) {
                code = DiagnosisCode.WS_CONNECTING;
                reason = Component.translatable("graffiti.cmd.why.reason.ws_connecting");
                hint = Component.translatable("graffiti.cmd.why.hint.wait_briefly");
                statusColor = ChatFormatting.YELLOW;
            } else if (snap.wsState() == GraffitiWsClient.ConnectionState.ERROR
                    || snap.wsFailureKind() == GraffitiWsClient.FailureKind.CONNECT_FAILED
                    || snap.wsFailureKind() == GraffitiWsClient.FailureKind.WEBSOCKET_ERROR
                    || snap.wsFailureKind() == GraffitiWsClient.FailureKind.FRAME_ERROR
                    || snap.wsFailureKind() == GraffitiWsClient.FailureKind.PROFILE_UNAVAILABLE) {
                code = DiagnosisCode.WS_CONNECT_FAILED;
                reason = Component.translatable("graffiti.cmd.why.reason.ws_connect_failed",
                        safe(snap.wsStatusMessage(), "-"));
                hint = Component.translatable("graffiti.cmd.why.hint.ws_connect_failed",
                        snap.roomCode().isBlank() ? config.getServerUrl() : config.getRelayUrl());
            } else {
                code = DiagnosisCode.WS_DISCONNECTED;
                reason = Component.translatable("graffiti.cmd.why.reason.ws_disconnected",
                        safe(snap.wsStatusMessage(), "-"));
                hint = Component.translatable("graffiti.cmd.why.hint.ws_disconnected");
                statusColor = ChatFormatting.YELLOW;
            }
        } else if (snap.contextAck() == null) {
            int errCode = snap.lastServerErrorCode();
            if (errCode == 4) {
                code = DiagnosisCode.SERVER_NOT_REGISTERED;
                String addr = !snap.normalizedAddress().isBlank() ? snap.normalizedAddress() : snap.rawAddress();
                reason = Component.translatable("graffiti.cmd.why.reason.unknown_server", safe(addr, "-"));
                hint = Component.translatable("graffiti.cmd.why.hint.unknown_server", safe(addr, "<address>"));
            } else if (errCode == 3) {
                code = DiagnosisCode.NOT_WHITELISTED;
                reason = Component.translatable("graffiti.cmd.why.reason.not_whitelisted");
                hint = Component.translatable("graffiti.cmd.why.hint.not_whitelisted",
                        safe(snap.playerName(), "<name>"));
            } else if (errCode != 0) {
                code = DiagnosisCode.CONTEXT_SERVER_ERROR;
                reason = Component.translatable("graffiti.cmd.why.reason.server_error",
                        errCode, safe(snap.lastServerErrorRawMessage(), "-"));
                hint = Component.translatable("graffiti.cmd.why.hint.server_error");
            } else if (snap.worldContextPending() || !snap.worldContextSentForLevel()) {
                code = DiagnosisCode.WORLD_CONTEXT_PENDING;
                reason = Component.translatable("graffiti.cmd.why.reason.world_ctx_pending");
                hint = Component.translatable("graffiti.cmd.why.hint.wait_briefly");
                statusColor = ChatFormatting.YELLOW;
            } else {
                code = DiagnosisCode.WAITING_CONTEXT_ACK;
                reason = Component.translatable("graffiti.cmd.why.reason.waiting_ctx_ack");
                hint = Component.translatable("graffiti.cmd.why.hint.waiting_ctx_ack");
                statusColor = ChatFormatting.YELLOW;
            }
        } else {
            code = DiagnosisCode.ACCESS_OK;
            statusColor = ChatFormatting.GREEN;
            reason = Component.translatable("graffiti.cmd.why.reason.ok");
            Component roleCap = Component.translatable(snap.isAdmin()
                    ? "graffiti.cmd.why.role_cap_admin"
                    : "graffiti.cmd.why.role_cap_player");
            hint = Component.translatable("graffiti.cmd.why.hint.ok", keyLabel, roleCap);
        }

        boolean ok = code == DiagnosisCode.ACCESS_OK;
        MutableComponent summaryLine = Component.translatable(
                ok ? "graffiti.cmd.why.status_ok" : "graffiti.cmd.why.status_fail")
                .withStyle(statusColor)
                .append(Component.literal(" — ").withStyle(ChatFormatting.GRAY))
                .append(reason.withStyle(ok ? ChatFormatting.GREEN : ChatFormatting.WHITE));

        MutableComponent hintLine = Component.translatable("graffiti.cmd.why.fix_label")
                .withStyle(ChatFormatting.AQUA)
                .append(Component.literal(": ").withStyle(ChatFormatting.GRAY))
                .append(hint.withStyle(ChatFormatting.GRAY));

        List<Component> details = new ArrayList<>();

        // Connection line
        MutableComponent wsStateText = wsStateLabel(snap.wsState()).withStyle(wsStateColor(snap.wsState()));
        String targetSummary = snap.roomCode().isBlank()
                ? config.getServerUrl()
                : (snap.connectedNodeName().isBlank()
                ? "[" + snap.roomCode() + "] " + config.getRelayUrl()
                : snap.connectedNodeName() + " [" + snap.roomCode() + "]");
        MutableComponent connLine = Component.translatable("graffiti.cmd.why.diag.conn",
                        Component.literal(targetSummary).withStyle(ChatFormatting.WHITE),
                        wsStateText,
                        Component.literal(safe(snap.wsStatusMessage(), "-")).withStyle(ChatFormatting.GRAY))
                .withStyle(ChatFormatting.GRAY);
        if (!ok && snap.nextReconnectDelayMs() > 0L) {
            long sec = Math.max(1L, (snap.nextReconnectDelayMs() + 999L) / 1000L);
            connLine.append(Component.literal(" | ").withStyle(ChatFormatting.DARK_GRAY))
                    .append(Component.translatable("graffiti.cmd.why.diag.retry",
                            snap.reconnectAttemptCount() + 1, sec).withStyle(ChatFormatting.YELLOW));
        }
        details.add(connLine);

        // Account line
        Component mcSession = Component.translatable(snap.hasMinecraftSessionToken()
                        ? "graffiti.cmd.why.diag.mc_session_ok"
                        : "graffiti.cmd.why.diag.mc_session_missing")
                .withStyle(snap.hasMinecraftSessionToken() ? ChatFormatting.GREEN : ChatFormatting.RED);
        Component roleComp;
        if (snap.wsState() == GraffitiWsClient.ConnectionState.AUTHENTICATED) {
            roleComp = Component.translatable(snap.isAdmin() ? "graffiti.cmd.ctx.role_admin" : "graffiti.cmd.ctx.role_player")
                    .withStyle(snap.isAdmin() ? ChatFormatting.GREEN : ChatFormatting.WHITE);
        } else {
            roleComp = Component.translatable("graffiti.cmd.why.diag.role_unknown").withStyle(ChatFormatting.GRAY);
        }
        String uuidStr = snap.playerUuid() != null ? snap.playerUuid().toString() : "-";
        details.add(Component.translatable("graffiti.cmd.why.diag.account",
                        Component.literal(safe(snap.playerName(), "-")).withStyle(ChatFormatting.WHITE),
                        Component.literal(uuidStr).withStyle(ChatFormatting.DARK_GRAY),
                        mcSession,
                        roleComp)
                .withStyle(ChatFormatting.GRAY));

        // MC Server + Context line
        Component contextComp;
        GraffitiProtocol.ContextAck ack = snap.contextAck();
        if (ack != null) {
            contextComp = Component.literal(ack.serverName() + " (#" + ack.serverId() + ") / "
                            + ack.backendName() + " (#" + ack.backendId() + ") [" + ack.method() + "]")
                    .withStyle(ChatFormatting.GREEN);
        } else if (snap.lastServerErrorCode() != 0) {
            contextComp = Component.literal("[" + snap.lastServerErrorCode() + "] "
                            + safe(snap.lastServerErrorRawMessage(), "-"))
                    .withStyle(ChatFormatting.RED);
        } else {
            contextComp = Component.translatable("graffiti.cmd.why.diag.context_none").withStyle(ChatFormatting.YELLOW);
        }
        details.add(Component.translatable("graffiti.cmd.why.diag.mc_server",
                        Component.literal(safe(snap.rawAddress(), "-")).withStyle(ChatFormatting.WHITE),
                        Component.literal(safe(snap.normalizedAddress(), "-")).withStyle(ChatFormatting.GRAY),
                        contextComp)
                .withStyle(ChatFormatting.GRAY));

        // World + Mod line
        String ext = snap.externalWorldId().isEmpty()
                ? "-"
                : snap.externalWorldId() + " (" + snap.externalWorldSource() + ")";
        String sub = snap.lastSubscribedCenter() == null
                ? "-"
                : "(" + snap.lastSubscribedCenter().x() + ", " + snap.lastSubscribedCenter().z()
                  + ", r=" + config.getSubscribeRadiusChunks() + ")";
        details.add(Component.translatable("graffiti.cmd.why.diag.world_mod",
                        Component.literal(safe(snap.dimId(), "-")).withStyle(ChatFormatting.WHITE),
                        Component.literal(ext).withStyle(ChatFormatting.GRAY),
                        Component.literal(sub).withStyle(ChatFormatting.GRAY),
                        Component.literal(safe(snap.modVersion(), "?")).withStyle(ChatFormatting.WHITE),
                        Component.literal(String.valueOf(GraffitiProtocol.PROTOCOL_VERSION)).withStyle(ChatFormatting.WHITE))
                .withStyle(ChatFormatting.GRAY));

        return new DiagnosisReport(code, ok, summaryLine, hintLine, List.copyOf(details));
    }

    public static MutableComponent wsStateLabel(GraffitiWsClient.ConnectionState state) {
        String key = switch (state) {
            case DISCONNECTED -> "graffiti.ws.state.disconnected";
            case CONNECTING -> "graffiti.ws.state.connecting";
            case AUTHENTICATING -> "graffiti.ws.state.authenticating";
            case AUTHENTICATED -> "graffiti.ws.state.authenticated";
            case ERROR -> "graffiti.ws.state.error";
        };
        return Component.translatable(key);
    }

    public static ChatFormatting wsStateColor(GraffitiWsClient.ConnectionState state) {
        return switch (state) {
            case AUTHENTICATED -> ChatFormatting.GREEN;
            case ERROR -> ChatFormatting.RED;
            default -> ChatFormatting.YELLOW;
        };
    }

    private static String safe(String s, String fallback) {
        return (s == null || s.isBlank()) ? fallback : s;
    }
}
