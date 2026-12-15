package anarchy.minesky.tags.nick;

import anarchy.minesky.tags.AnarchyTags;
import com.destroystokyo.paper.event.server.AsyncTabCompleteEvent;
import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.server.TabCompleteEvent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Anti-vazamento fora dos pacotes: chat, tab-complete e preparo da identidade falsa antes
 * do jogador entrar.
 *
 * <p>Mensagens de morte/join/quit e o chat formatado por outros plugins (ex.: AnarchyCore)
 * são mascarados por viewer no {@link NickHidePacketListener} ({@code SYSTEM_CHAT_MESSAGE} /
 * {@code DISGUISED_CHAT} / {@code DEATH_COMBAT_EVENT}), preservando o nick real para quem
 * tem permissão de bypass.</p>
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

    /**
     * Embrulha o renderer já configurado por outros plugins (ex.: AnarchyCore) em HIGHEST,
     * aplicando o mascaramento recursivo inclusive na saída final do renderer deles.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        NickHideManager nickHide = nickHide();
        if (nickHide == null) {
            return;
        }
        Player source = event.getPlayer();
        UUID sourceId = source.getUniqueId();
        NickHideManager.FakeIdentity identity = nickHide.identity(sourceId);
        ChatRenderer original = event.renderer();
        event.renderer((src, sourceDisplayName, message, viewer) -> {
            if (viewer instanceof Player recipient) {
                if (nickHide.canBypass(recipient)) {
                    return original.render(src, sourceDisplayName, message, recipient);
                }
                UUID recipientId = recipient.getUniqueId();
                Component displayName = sourceDisplayName;
                if (identity != null && !recipientId.equals(sourceId)) {
                    displayName = nickHide.maskedComponent(identity);
                }
                Component safeMessage = nickHide.maskHiddenNames(message, recipientId);
                Component rendered = original.render(src, displayName, safeMessage, recipient);
                return nickHide.maskHiddenNames(rendered, recipientId);
            }
            // Console/outros audiences: mascara todas as identidades ativas.
            Component displayName = identity != null
                    ? nickHide.maskedComponent(identity)
                    : sourceDisplayName;
            Component safeMessage = nickHide.maskHiddenNames(message);
            Component rendered = original.render(src, displayName, safeMessage, viewer);
            return nickHide.maskHiddenNames(rendered);
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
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
        List<String> filtered = filterCompletions(
                nickHide, viewer.getUniqueId(), completions, lastToken(event.getBuffer()));
        if (filtered != null) {
            event.setCompletions(filtered);
        }
    }

    /**
     * Tab-complete assíncrono do Paper (usado por plugins modernos e Brigadier).
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAsyncTabComplete(AsyncTabCompleteEvent event) {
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
        List<String> filtered = filterCompletions(
                nickHide, viewer.getUniqueId(), completions, lastToken(event.getBuffer()));
        if (filtered != null) {
            event.setCompletions(filtered);
        }
    }

    private static List<String> filterCompletions(NickHideManager nickHide, UUID viewerId,
                                                  List<String> completions, String token) {
        String tokenLower = token == null ? "" : token.toLowerCase(Locale.ROOT);
        List<String> filtered = new ArrayList<>(completions.size());
        Set<String> present = new HashSet<>();
        boolean changed = false;
        for (String completion : completions) {
            if (completion == null) {
                continue;
            }
            NickHideManager.FakeIdentity identity = nickHide.identityByRealNameIgnoreCase(completion);
            if (identity == null) {
                String trimmed = completion.trim();
                if (!trimmed.equals(completion)) {
                    identity = nickHide.identityByRealNameIgnoreCase(trimmed);
                }
            }
            if (identity == null || viewerId.equals(identity.realUuid())) {
                filtered.add(completion);
                present.add(completion.toLowerCase(Locale.ROOT));
                continue;
            }
            changed = true;
            String fakeName = identity.fakeName();
            String fakeLower = fakeName.toLowerCase(Locale.ROOT);
            boolean safeToAdd = tokenLower.isEmpty() || fakeLower.startsWith(tokenLower);
            if (safeToAdd && present.add(fakeLower)) {
                filtered.add(fakeName);
            }
        }
        return changed ? filtered : null;
    }

    private static String lastToken(String buffer) {
        if (buffer == null) {
            return "";
        }
        int lastSpace = buffer.lastIndexOf(' ');
        return lastSpace < 0 ? buffer : buffer.substring(lastSpace + 1);
    }
}
