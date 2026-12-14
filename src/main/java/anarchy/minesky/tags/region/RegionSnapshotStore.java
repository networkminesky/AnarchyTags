package anarchy.minesky.tags.region;

import anarchy.minesky.tags.AnarchyTags;
import org.bukkit.entity.Player;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registro thread-safe dos snapshots de região.
 *
 * <p>{@link #capture(Player)} só pode ser chamado na região dona do jogador. Leituras
 * ({@link #get(UUID)}, {@link #all()}) são seguras de qualquer thread.</p>
 */
public final class RegionSnapshotStore {

    private final AnarchyTags plugin;
    private final Map<UUID, RegionSnapshot> snapshots = new ConcurrentHashMap<>();

    public RegionSnapshotStore(AnarchyTags plugin) {
        this.plugin = plugin;
    }

    /** Deve rodar na região dona do jogador. */
    public RegionSnapshot capture(Player player) {
        if (player == null) {
            return null;
        }
        return store(RegionSnapshot.capture(player, plugin.config().getNametagConfig()));
    }

    /**
     * Deve rodar na região dona do jogador. Use o valor explícito do
     * {@code PlayerToggleSneakEvent} para não gravar o estado antigo.
     */
    public RegionSnapshot capture(Player player, boolean sneaking) {
        if (player == null) {
            return null;
        }
        return store(RegionSnapshot.capture(player, plugin.config().getNametagConfig(), sneaking));
    }

    private RegionSnapshot store(RegionSnapshot snapshot) {
        if (snapshot != null) {
            snapshots.put(snapshot.playerId(), snapshot);
        }
        return snapshot;
    }

    public RegionSnapshot get(UUID playerId) {
        return playerId == null ? null : snapshots.get(playerId);
    }

    public RegionSnapshot get(Player player) {
        return player == null ? null : get(player.getUniqueId());
    }

    public void remove(UUID playerId) {
        if (playerId != null) {
            snapshots.remove(playerId);
        }
    }

    public void remove(Player player) {
        if (player != null) {
            remove(player.getUniqueId());
        }
    }

    public Collection<RegionSnapshot> all() {
        return snapshots.values();
    }

    public int size() {
        return snapshots.size();
    }

    public boolean contains(UUID playerId) {
        return playerId != null && snapshots.containsKey(playerId);
    }

    public void clear() {
        snapshots.clear();
    }
}
