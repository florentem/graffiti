package dev.graffiti.net;

import com.mojang.authlib.exceptions.AuthenticationException;
import com.mojang.authlib.minecraft.SessionService;
import dev.graffiti.i18n.GraffitiText;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * Мост к клиентской Mojang SessionService (Minecraft 26.3 / Authlib).
 * Выполняет joinServer строго вне главного игрового потока.
 */
public final class MojangAuthBridge implements GraffitiWsClient.MojangAuthenticator {
    private static final Logger LOGGER = LoggerFactory.getLogger("GraffitiAuth");

    @Override
    public SessionCredentials currentPlayer(Minecraft minecraft) {
        User user = Objects.requireNonNull(minecraft.getUser(), "Minecraft User unavailable");
        return new SessionCredentials(user.getProfileId(), user.getName(), user.getAccessToken());
    }

    @Override
    public void joinServer(Minecraft minecraft, SessionCredentials credentials, String serverId) throws Exception {
        if (credentials.accessToken() == null || credentials.accessToken().isBlank()) {
            throw new IllegalStateException(GraffitiText.tr("graffiti.auth.missing_token"));
        }
        SessionService sessionService = minecraft.services().sessionService();
        try {
            sessionService.joinServer(credentials.uuid(), credentials.accessToken(), serverId);
            LOGGER.debug("Completed Mojang joinServer for {}", credentials.username());
        } catch (AuthenticationException e) {
            throw new IllegalStateException(GraffitiText.tr("graffiti.auth.join_server_failed", e.getMessage()), e);
        }
    }
}
