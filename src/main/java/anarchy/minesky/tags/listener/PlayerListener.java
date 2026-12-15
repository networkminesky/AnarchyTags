package anarchy.minesky.tags.listener;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.hook.VoiceChatBridge;
import anarchy.minesky.tags.nametags.Nametag;
import anarchy.minesky.tags.nametags.NametagManager;
import anarchy.minesky.tags.nametags.PlayerConfigPreferenceWatcher;
import anarchy.minesky.tags.region.RegionSnapshot;
import anarchy.minesky.tags.sorting.TabOrder;
import anarchy.minesky.tags.util.FoliaTasks;
import anarchy.minesky.tags.utils.handlers.NametagHandler;
import io.papermc.paper.event.player.PlayerClientLoadedWorldEvent;
import io.papermc.paper.event.player.PlayerTrackEntityEvent;
import io.papermc.paper.event.player.PlayerUntrackEntityEvent;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;

import java.util.UUID;

public class PlayerListener implements Listener {

    private final AnarchyTags plugin;
    private final NametagManager nametagManager;
    private final PlayerConfigPreferenceWatcher preferenceWatcher;

    public PlayerListener(AnarchyTags plugin) {
        this.plugin = plugin;
        this.nametagManager = plugin.getNametagManager();
        this.preferenceWatcher = plugin.getPreferenceWatcher();
    }

    /**
     * Join imediato: pré-calcula a chave de ordenação e sincroniza os times do Tab nos
     * dois sentidos sem esperar o dreno/update-interval.
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        NametagManager manager = plugin.getNametagManager();
        if (manager == null) {
            return;
        }
        TabOrder tabOrder = manager.tabOrder();
        if (tabOrder == null) {
            return;
        }
        tabOrder.prepareJoinIdentity(player.getUniqueId(), player.getName());
        if (!plugin.config().getNametagConfig().isSortingEnabled()) {
            return;
        }
        FoliaTasks.runOnEntity(plugin, player, () -> {
            if (!plugin.isEnabled() || !player.isOnline()) {
                return;
            }
            tabOrder.registerPlayer(player);
            tabOrder.prepareTarget(player);
            tabOrder.syncJoinImmediate(player);
        });
    }

    @EventHandler
    public void onPlayerLoad(PlayerClientLoadedWorldEvent event) {
        if (!plugin.config().getNametagConfig().isEnabled()) {
            return;
        }
        Player player = event.getPlayer();
        VoiceChatBridge.onPlayerJoin(player);
        nametagManager.scheduleJoin(player);
        preferenceWatcher.seed(player);
        if (plugin.config().getScoreboardConfig().isEnabled()) {
            FoliaTasks.runOnEntityDelayed(plugin, player, () -> {
                if (player.isOnline()) {
                    plugin.getScoreboardUpdateTask().seed(player);
                }
            }, 2L);
        }
    }

    /**
     * Disparado quando o jogador começa a ver outro jogador (após RTP, chunk load, etc.).
     * A visibilidade entra aqui, sempre na região dona do target.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerTrackEntity(PlayerTrackEntityEvent event) {
        if (!plugin.config().getNametagConfig().isEnabled()) {
            return;
        }
        if (!(event.getEntity() instanceof Player target)) {
            return;
        }
        Player viewer = event.getPlayer();
        UUID viewerId = viewer.getUniqueId();
        UUID targetId = target.getUniqueId();
        if (viewerId.equals(targetId)) {
            return;
        }

        // Passou a rastrear: o display só pode nascer a partir daqui.
        nametagManager.setTracked(viewerId, targetId, true);

        // Executa na thread da região do TARGET com delay de 2 ticks
        // para dar tempo do cliente do viewer criar a entidade do player (veículo).
        FoliaTasks.runOnEntityDelayed(plugin, target, () -> {
            if (!plugin.isEnabled()) {
                return;
            }
            // Untrack pode ter chegado durante o delay: não re-spawnar.
            if (Boolean.FALSE.equals(nametagManager.trackingState(viewerId, targetId))) {
                return;
            }
            Nametag tag = nametagManager.get(target);
            if (tag == null || tag.isDisposed()) {
                return;
            }
            RegionSnapshot viewerSnapshot = nametagManager.snapshots().get(viewerId);
            if (viewerSnapshot == null || !tag.canShowTo(viewerSnapshot)) {
                return;
            }
            // Força reset para garantir que monte limpo.
            tag.hide(viewerId);
            tag.show(viewerSnapshot);
        }, 2L);
    }

    /**
     * Disparado quando o jogador deixa de ver o outro (descarregou chunk / teleporte).
     * O hide é roteado para a região dona do target.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerUntrackEntity(PlayerUntrackEntityEvent event) {
        if (!plugin.config().getNametagConfig().isEnabled()) {
            return;
        }
        if (!(event.getEntity() instanceof Player target)) {
            return;
        }
        UUID viewerId = event.getPlayer().getUniqueId();
        UUID targetId = target.getUniqueId();
        nametagManager.setTracked(viewerId, targetId, false);
        FoliaTasks.runOnEntity(plugin, target, () -> {
            if (!plugin.isEnabled()) {
                return;
            }
            Nametag tag = nametagManager.get(target);
            if (tag != null) {
                tag.hide(viewerId);
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        nametagManager.clearViewerReady(player);
        // remove() limpa também o RegionSnapshot, mesmo com nametags desativadas.
        nametagManager.remove(player);
        NametagHandler.clearViewer(player);
        preferenceWatcher.forget(player);
        plugin.getScoreboardUpdateTask().forget(player);
        plugin.getScoreboardManager().remove(player);
        plugin.getNickHideManager().onQuit(player);
        if (plugin.getNickHidePacketListener() != null) {
            plugin.getNickHidePacketListener().clearPlayer(player.getUniqueId());
        }
        VoiceChatBridge.clearPlayer(player.getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerDeath(PlayerDeathEvent event) {
        if (!plugin.config().getNametagConfig().isEnabled()) {
            return;
        }
        // PlayerDeathEvent roda na região dona.
        Player player = event.getEntity();
        nametagManager.captureSnapshot(player);
        Nametag nametag = nametagManager.get(player);
        if (nametag != null) {
            nametag.hideForAll();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        if (!plugin.config().getNametagConfig().isEnabled()) {
            return;
        }
        Player player = event.getPlayer();
        FoliaTasks.runOnEntity(plugin, player, () -> nametagManager.onPlayerRespawn(player));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        if (!plugin.config().getNametagConfig().isEnabled()) {
            return;
        }
        nametagManager.afterPlayerTeleported(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerWorldChange(PlayerChangedWorldEvent event) {
        if (!plugin.config().getNametagConfig().isEnabled()) {
            return;
        }
        nametagManager.afterPlayerTeleported(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerGameModeChange(PlayerGameModeChangeEvent event) {
        if (!plugin.config().getNametagConfig().isEnabled()) {
            return;
        }
        // Evento roda na região dona.
        Player player = event.getPlayer();
        nametagManager.captureSnapshot(player);
        Nametag nametag = nametagManager.get(player);
        if (nametag == null) {
            return;
        }
        if (event.getNewGameMode() == GameMode.SPECTATOR) {
            nametag.hideForAll();
        } else if (player.getPreviousGameMode() == GameMode.SPECTATOR) {
            nametag.updateVisibilityForAll();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerToggleSneak(PlayerToggleSneakEvent event) {
        if (!plugin.config().getNametagConfig().isEnabled()) {
            return;
        }
        Player player = event.getPlayer();
        // isSneaking() é o NOVO estado; player.isSneaking() ainda pode ser o antigo aqui.
        nametagManager.captureSnapshot(player, event.isSneaking());
        Nametag nametag = nametagManager.get(player);
        if (nametag == null) {
            return;
        }
        // No Folia, o evento de sneak roda na thread de região do player.
        nametag.onSneakToggle(event.isSneaking());
    }
}
