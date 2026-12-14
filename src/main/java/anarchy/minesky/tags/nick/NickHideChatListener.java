package anarchy.minesky.tags.nick;

import anarchy.minesky.tags.AnarchyTags;
import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.TabCompleteEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Anti-vazamento fora dos pacotes: chat, tab-complete, mensagens de morte/join/quit e
 * preparo da identidade falsa antes do jogador entrar.
 */
public final class NickHideChatListener implements Listener {

    private final AnarchyTags plugin;

    public NickHideChatListener(AnarchyTags plugin) {
        this.plugin = plugin;
    }

    private NickHideManager nickHide() {
        return plugin.getNickHideManager();
    }

    /**
     * Prepara a identidade falsa antes de o jogador aparecer na tab/entites, para que os
     * primeiros PlayerInfoUpdate já sejam interceptados.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            return;
        }
        NickHideManager nickHide = nickHide();
        if (nickHide != null) {
            nickHide.prepareJoinIdentity(event.getUniqueId(), event.getName());
        }
        if (plugin.getNametagManager() != null) {
            plugin.getNametagManager().tabOrder().prepareJoinIdentity(event.getUniqueId(), event.getName());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onJoinMessage(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        Component message = event.joinMessage();
        Component masked = maskMessage(player, message);
        if (masked != null && message != null) {
            event.joinMessage(masked);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onQuitMessage(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        Component message = event.quitMessage();
        Component masked = maskMessage(player, message);
        if (masked != null && message != null) {
            event.quitMessage(masked);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeathMessage(PlayerDeathEvent event) {
        Component message = event.deathMessage();
        if (message == null) {
            return;
        }
        Player player = event.getEntity();
        NickHideManager nickHide = nickHide();
        if (nickHide == null) {
            return;
        }
        Component masked = nickHide.maskNameInComponent(message, player.getUniqueId(), player.getName());
        if (masked != message) {
            event.deathMessage(masked);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        NickHideManager nickHide = nickHide();
        if (nickHide == null) {
            return;
        }
        Player source = event.getPlayer();
        UUID sourceId = source.getUniqueId();
        NickHideManager.FakeIdentity identity = nickHide.identity(sourceId);
        if (identity == null) {
            return;
        }
        ChatRenderer original = event.renderer();
        event.renderer((src, sourceDisplayName, message, viewer) -> {
            if (viewer instanceof Player recipient) {
                if (recipient.getUniqueId().equals(sourceId) || nickHide.canBypass(recipient)) {
                    return original.render(src, sourceDisplayName, message, recipient);
                }
                Component maskedName = nickHide.maskedComponent(identity);
                Component safeMessage = nickHide.maskNameInComponent(message, sourceId, identity.realName());
                return original.render(src, maskedName, safeMessage, recipient);
            }
            // Console/outros audiences: mascara para não vazar o nick real.
            Component maskedName = nickHide.maskedComponent(identity);
            Component safeMessage = nickHide.maskNameInComponent(message, sourceId, identity.realName());
            return original.render(src, maskedName, safeMessage, viewer);
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTabComplete(TabCompleteEvent event) {
        NickHideManager nickHide = nickHide();
        if (nickHide == null || !(event.getSender() instanceof Player viewer)) {
            return;
        }
        if (nickHide.canBypass(viewer)) {
            return;
        }
        List<String> completions = event.getCompletions();
        if (completions == null || completions.isEmpty()) {
            return;
        }
        UUID viewerId = viewer.getUniqueId();
        List<String> filtered = new ArrayList<>(completions.size());
        boolean changed = false;
        for (String completion : completions) {
            NickHideManager.FakeIdentity identity = nickHide.identityByRealName(completion);
            if (identity != null && !identity.realUuid().equals(viewerId)) {
                changed = true;
                continue;
            }
            filtered.add(completion);
        }
        if (changed) {
            event.setCompletions(filtered);
        }
    }

    private Component maskMessage(Player player, Component message) {
        if (message == null) {
            return null;
        }
        NickHideManager nickHide = nickHide();
        if (nickHide == null) {
            return null;
        }
        Component masked = nickHide.maskNameInComponent(message, player.getUniqueId(), player.getName());
        return masked != message ? masked : null;
    }
}
