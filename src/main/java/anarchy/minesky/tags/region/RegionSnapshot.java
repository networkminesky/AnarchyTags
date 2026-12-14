package anarchy.minesky.tags.region;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.config.NametagConfig;
import anarchy.minesky.tags.hook.TagsPlayerConfig;
import anarchy.minesky.tags.nick.NickHideManager;
import anarchy.minesky.tags.util.BedrockUtil;
import anarchy.minesky.tags.util.VanishUtil;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.UUID;

/**
 * Fotografia imutável do estado de um jogador, capturada <b>somente na região dona</b>.
 *
 * <p>Qualquer região pode ler o snapshot com segurança. Isso elimina leituras de estado
 * de {@link Player} alheio (mundo, localização, morte, gamemode, invisibilidade, vanish,
 * permissões e preferências do {@code /config}) no tick das nametags.</p>
 */
public record RegionSnapshot(
        UUID playerId,
        String name,
        UUID worldId,
        double x,
        double y,
        double z,
        boolean online,
        boolean dead,
        boolean sneaking,
        boolean invisible,
        boolean vanished,
        GameMode gameMode,
        boolean seeObfuscatedName,
        boolean nametagBackgroundEnabled,
        boolean nametagTextShadowEnabled,
        boolean bedrock
) {

    /** Deve ser invocado apenas na região dona do jogador. */
    public static RegionSnapshot capture(Player player, NametagConfig config) {
        return capture(player, config, player != null && player.isSneaking());
    }

    /**
     * Deve ser invocado apenas na região dona do jogador.
     *
     * @param sneaking estado explícito — use {@code PlayerToggleSneakEvent#isSneaking()},
     *                 porque dentro do evento {@code player.isSneaking()} ainda pode ser o
     *                 estado antigo.
     */
    public static RegionSnapshot capture(Player player, NametagConfig config, boolean sneaking) {
        if (player == null) {
            return null;
        }
        World world = player.getWorld();
        Location location = player.getLocation();
        boolean defaultBackground = config == null || !"transparent".equalsIgnoreCase(config.getBackground());
        boolean defaultShadow = config == null || config.hasTextShadow();
        UUID playerId = player.getUniqueId();
        AnarchyTags plugin = AnarchyTags.getInstance();
        NickHideManager nickHide = plugin == null ? null : plugin.getNickHideManager();
        boolean seeObfuscated = nickHide != null
                ? nickHide.canBypass(player)
                : player.hasPermission(NickHideManager.PERM_OBFUSCATED_VIEW);
        return new RegionSnapshot(
                playerId,
                player.getName(),
                world == null ? null : world.getUID(),
                location.getX(),
                location.getY(),
                location.getZ(),
                player.isOnline(),
                player.isDead(),
                sneaking,
                player.isInvisible(),
                VanishUtil.isVanished(player),
                player.getGameMode(),
                seeObfuscated,
                TagsPlayerConfig.nametagBackgroundEnabled(player, defaultBackground),
                TagsPlayerConfig.nametagTextShadowEnabled(player, defaultShadow),
                BedrockUtil.isMathematicallyBedrock(playerId)
        );
    }

    public boolean sameWorld(UUID otherWorldId) {
        return worldId != null && worldId.equals(otherWorldId);
    }

    public double distanceSquared(double otherX, double otherY, double otherZ) {
        double dx = x - otherX;
        double dy = y - otherY;
        double dz = z - otherZ;
        return dx * dx + dy * dy + dz * dz;
    }

    public double distanceSquared(RegionSnapshot other) {
        if (other == null) {
            return Double.MAX_VALUE;
        }
        return distanceSquared(other.x, other.y, other.z);
    }
}
