package anarchy.minesky.tags.api;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * Evento disparado quando o modo público de {@code /escondernick} de um jogador muda
 * (ex.: {@code NORMAL → OBFUSCATED}, {@code OBFUSCATED → INVISIBLE}, toggle da linha do nick).
 *
 * <p>Compatível com Folia: é disparado na região dona do jogador e a flag
 * {@link #isAsynchronous()} reflete corretamente a thread atual (uma thread de região não é
 * a thread global). Listeners devem consultar estado via {@code AnarchyTagsAPI}, que só lê
 * snapshots concorrentes.</p>
 */
public final class NickHideStateChangeEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final UUID playerId;
    private final String playerName;
    private final NickHideMode oldMode;
    private final NickHideMode newMode;

    public NickHideStateChangeEvent(@NotNull Player player,
                                    @NotNull NickHideMode oldMode,
                                    @NotNull NickHideMode newMode) {
        super(!Bukkit.isPrimaryThread());
        this.playerId = player.getUniqueId();
        this.playerName = player.getName();
        this.oldMode = oldMode;
        this.newMode = newMode;
    }

    public @NotNull UUID getPlayerId() {
        return playerId;
    }

    public @NotNull String getPlayerName() {
        return playerName;
    }

    /** Retorna o jogador se ainda estiver online (resolvido por UUID, sem ler região alheia). */
    public @Nullable Player getPlayer() {
        return Bukkit.getPlayer(playerId);
    }

    public @NotNull NickHideMode getOldMode() {
        return oldMode;
    }

    public @NotNull NickHideMode getNewMode() {
        return newMode;
    }

    public boolean isEnabled() {
        return newMode != NickHideMode.NORMAL && newMode != NickHideMode.NO_NICKLINE;
    }

    @Override
    public @NotNull HandlerList getHandlers() {
        return HANDLERS;
    }

    public static @NotNull HandlerList getHandlerList() {
        return HANDLERS;
    }
}
