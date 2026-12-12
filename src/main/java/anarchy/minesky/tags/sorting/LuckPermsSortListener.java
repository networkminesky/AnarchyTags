package anarchy.minesky.tags.sorting;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.nametags.NametagManager;
import anarchy.minesky.tags.util.FoliaTasks;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.event.EventBus;
import net.luckperms.api.event.EventSubscription;
import net.luckperms.api.event.node.NodeMutateEvent;
import net.luckperms.api.event.user.UserDataRecalculateEvent;
import net.luckperms.api.model.user.User;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Atualização instantânea do sorting quando o LuckPerms recalcula o usuário ou muta nós.
 *
 * <p>Os eventos do LuckPerms rodam em threads próprias; o recompute é sempre roteado para
 * a região dona do jogador e nunca lê estado de {@code Player} fora dela.</p>
 */
public final class LuckPermsSortListener {

    private final AnarchyTags plugin;
    private final List<EventSubscription<?>> subscriptions = new CopyOnWriteArrayList<>();
    private volatile boolean registered;

    public LuckPermsSortListener(AnarchyTags plugin) {
        this.plugin = plugin;
    }

    public void register() {
        if (registered || plugin == null || !plugin.isEnabled()) {
            return;
        }
        LuckPerms luckPerms = Bukkit.getServicesManager().load(LuckPerms.class);
        if (luckPerms == null) {
            return;
        }
        EventBus bus = luckPerms.getEventBus();
        subscriptions.add(bus.subscribe(plugin, UserDataRecalculateEvent.class,
                event -> scheduleRecompute(event.getUser().getUniqueId())));
        subscriptions.add(bus.subscribe(plugin, NodeMutateEvent.class, event -> {
            if (event.isUser() && event.getTarget() instanceof User user) {
                scheduleRecompute(user.getUniqueId());
            }
        }));
        registered = true;
        plugin.getLogger().info("TabOrder conectado aos eventos do LuckPerms (sorting instantâneo).");
    }

    private void scheduleRecompute(UUID playerId) {
        if (playerId == null || !plugin.isEnabled()) {
            return;
        }
        Player player = Bukkit.getPlayer(playerId);
        if (player == null) {
            return;
        }
        FoliaTasks.runOnEntity(plugin, player, () -> {
            if (!plugin.isEnabled()) {
                return;
            }
            NametagManager manager = plugin.getNametagManager();
            if (manager != null) {
                manager.tabOrder().recompute(player);
            }
        });
    }

    public void unregister() {
        for (EventSubscription<?> subscription : subscriptions) {
            try {
                subscription.close();
            } catch (RuntimeException ignored) {
                // Bus já encerrado.
            }
        }
        subscriptions.clear();
        registered = false;
    }
}
