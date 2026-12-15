package anarchy.minesky.tags.nick;

import anarchy.minesky.tags.AnarchyTags;
import anarchy.minesky.tags.api.NickHideStateChangeEvent;
import anarchy.minesky.tags.config.NickHideConfig;
import anarchy.minesky.tags.nametags.Nametag;
import anarchy.minesky.tags.nametags.NametagManager;
import anarchy.minesky.tags.region.RegionSnapshot;
import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.TextureProperty;
import com.github.retrooper.packetevents.protocol.player.UserProfile;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnPlayer;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.Style;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;

import java.security.SecureRandom;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gerencia o nick ofuscado ({@code &k}) e o modo invisível.
 *
 * <p>Regras de thread (Folia):</p>
 * <ul>
 *     <li>Somente a região dona do jogador pode ler/mutar estado do {@code Player}
 *     (skin, permissões, nametag). Operações disparadas de outra região usam
 *     {@code player.getScheduler()}.</li>
 *     <li>Os mapas internos são {@link ConcurrentHashMap}; {@link QuotaRuntime} expõe
 *     apenas métodos sincronizados para garantir visibilidade e consistência.</li>
 *     <li>Nada aqui agenda tasks durante o shutdown: {@link #stop()} detecta
 *     {@code plugin.isEnabled() == false} e apenas grava as cotas de forma síncrona.</li>
 * </ul>
 */
public final class NickHideManager {

    public static final String PERM_OBFUSCATED = "anarchytags.nick.ofuscado";
    public static final String PERM_OBFUSCATED_VIEW = "anarchytags.nick.ofuscado.view";
    public static final String PERM_INVISIBLE = "anarchytags.nick.invisible";
    public static final String PERM_INVISIBLE_OTHERS = "anarchytags.nick.invisible.others";

    private static final String STEVE_TEXTURE =
            "eyJ0aW1lc3RhbXAiOjAsInByb2ZpbGVJZCI6Ijg2NjdiYTcxLWI4NWEtNDAwNC1hZjAzLTQ1OTkzOGQ1MzEzZSIsInByb2ZpbGVOYW1lIjoiU3RldmUifQ==";

    private static final String FAKE_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final int FAKE_NAME_LENGTH = 8;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final EnumSet<WrapperPlayServerPlayerInfoUpdate.Action> IDENTITY_ACTIONS = EnumSet.of(
            WrapperPlayServerPlayerInfoUpdate.Action.ADD_PLAYER,
            WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LISTED,
            WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_GAME_MODE,
            WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LATENCY,
            WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_DISPLAY_NAME
    );

    /** Identidade falsa devolvida a viewers sem bypass enquanto o modo OBFUSCATED está ativo. */
    public record FakeIdentity(UUID realUuid, String realName, String fakeName, UUID fakeUuid) {}

    private final Map<UUID, FakeIdentity> identities = new ConcurrentHashMap<>();
    private final Map<String, FakeIdentity> identitiesByName = new ConcurrentHashMap<>();
    private final Set<String> usedFakeNames = ConcurrentHashMap.newKeySet();

    private final AnarchyTags plugin;
    private final NickHideStorage storage;
    private final Map<UUID, NickHideMode> active = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> nickLineEnabled = new ConcurrentHashMap<>();
    private final Map<UUID, PlayerProfile> savedProfiles = new ConcurrentHashMap<>();
    private final Map<UUID, QuotaRuntime> quotas = new ConcurrentHashMap<>();
    /** Cache da cota diária resolvida por LuckPerms — evita consultar grupos a cada tick. */
    private final Map<UUID, Long> durationCache = new ConcurrentHashMap<>();

    private volatile ScheduledTask quotaTask;
    private int persistTicks;

    public NickHideManager(AnarchyTags plugin) {
        this.plugin = plugin;
        this.storage = new NickHideStorage(plugin);
        storage.load();
    }

    public void start() {
        cancelTicker();
        persistTicks = 0;
        durationCache.clear();
        if (!plugin.isEnabled()) {
            return;
        }
        try {
            quotaTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(
                    plugin,
                    scheduled -> tickQuotas(),
                    20L,
                    20L
            );
        } catch (RuntimeException e) {
            quotaTask = null;
            plugin.getLogger().warning("Não foi possível agendar o ticker de cotas de nick-hide: " + e.getMessage());
        }
    }

    /**
     * Recarrega caches dependentes de config. Seguro em runtime (plugin habilitado).
     */
    public void reload() {
        durationCache.clear();
        if (plugin.isEnabled()) {
            start();
        }
    }

    /**
     * Encerra o gerenciador.
     *
     * <ul>
     *     <li><b>Reload</b> ({@code plugin.isEnabled()}): restaura skins na região dona via
     *     {@code player.getScheduler()}; o perfil salvo só é removido dentro da task (ou no
     *     callback {@code retired}).</li>
     *     <li><b>Shutdown</b> ({@code onDisable}): não agenda nenhuma task; grava todas as
     *     cotas em memória e faz flush síncrono do arquivo.</li>
     * </ul>
     */
    public void stop() {
        cancelTicker();
        try {
            if (plugin.isEnabled()) {
                stopForReload();
            } else {
                stopForShutdown();
            }
        } finally {
            durationCache.clear();
        }
    }

    public NickHideMode getMode(Player player) {
        if (player == null) {
            return NickHideMode.OFF;
        }
        return getMode(player.getUniqueId());
    }

    public NickHideMode getMode(UUID playerId) {
        if (playerId == null) {
            return NickHideMode.OFF;
        }
        NickHideMode mode = active.get(playerId);
        return mode == null ? NickHideMode.OFF : mode;
    }

    public boolean isNickLineEnabled(Player player) {
        if (player == null) {
            return true;
        }
        return isNickLineEnabled(player.getUniqueId());
    }

    /** Thread-safe: lê apenas o mapa por UUID. */
    public boolean isNickLineEnabled(UUID playerId) {
        if (playerId == null) {
            return true;
        }
        return nickLineEnabled.getOrDefault(playerId, true);
    }

    public boolean isHidden(Player player) {
        return getMode(player) != NickHideMode.OFF;
    }

    public boolean canSeeHiddenNametag(Player viewer, Player target) {
        if (viewer == null || target == null) {
            return false;
        }
        return canSeeHiddenNametag(viewer.getUniqueId(), target.getUniqueId());
    }

    /** Thread-safe: lê apenas o mapa de modos por UUID. */
    public boolean canSeeHiddenNametag(UUID viewerId, UUID targetId) {
        if (viewerId == null || targetId == null) {
            return false;
        }
        return getMode(targetId) != NickHideMode.FULL_HIDDEN;
    }

    // ------------------------------------------------------------------
    // Identidade falsa (anti-leak em pacotes: GameProfile.name / UUID)
    // ------------------------------------------------------------------

    /** Identidade ativa do alvo, ou {@code null}. Thread-safe. */
    public FakeIdentity identity(UUID realUuid) {
        return realUuid == null ? null : identities.get(realUuid);
    }

    /** Busca por nome real (usado em pacotes de time/chat). */
    public FakeIdentity identityByRealName(String realName) {
        return realName == null ? null : identitiesByName.get(realName);
    }

    /** Busca por nome real sem diferenciar maiúsculas/minúsculas (tab-complete). */
    public FakeIdentity identityByRealNameIgnoreCase(String realName) {
        if (realName == null || realName.isEmpty()) {
            return null;
        }
        FakeIdentity exact = identitiesByName.get(realName);
        if (exact != null) {
            return exact;
        }
        for (FakeIdentity identity : identities.values()) {
            if (identity != null && identity.realName() != null
                    && identity.realName().equalsIgnoreCase(realName)) {
                return identity;
            }
        }
        return null;
    }

    /** Resolve o UUID real a partir de um UUID real ou de um {@code fakeUuid} ativo. */
    public UUID resolveRealUuid(UUID uuid) {
        if (uuid == null) {
            return null;
        }
        FakeIdentity direct = identities.get(uuid);
        if (direct != null) {
            return direct.realUuid();
        }
        for (FakeIdentity identity : identities.values()) {
            if (identity != null && uuid.equals(identity.fakeUuid())) {
                return identity.realUuid();
            }
        }
        return null;
    }

    /** Resolve o UUID real a partir de um {@code fakeName} ativo (case-insensitive). */
    public UUID resolveRealUuidByFakeName(String fakeName) {
        if (fakeName == null || fakeName.isEmpty()) {
            return null;
        }
        for (FakeIdentity identity : identities.values()) {
            if (identity != null && identity.fakeName() != null
                    && identity.fakeName().equalsIgnoreCase(fakeName)) {
                return identity.realUuid();
            }
        }
        return null;
    }

    public boolean hasIdentity(UUID realUuid) {
        return realUuid != null && identities.containsKey(realUuid);
    }

    /** Nome usado para ordenar no tab (não vaza o nick real no nome do time). */
    public String sortNameFor(UUID targetId, String realName) {
        FakeIdentity identity = identities.get(targetId);
        return identity == null ? realName : identity.fakeName();
    }

    /**
     * Nome que o viewer deve ver: fakeName para viewers sem bypass (e != target),
     * nome real para o próprio jogador, para bypass ou quando não há identidade.
     * Pode ser chamado na região do viewer.
     */
    public String displayNameForViewer(Player viewer, UUID targetId, String realName) {
        FakeIdentity identity = identities.get(targetId);
        if (identity == null || viewer == null) {
            return realName;
        }
        if (viewer.getUniqueId().equals(targetId) || canBypass(viewer)) {
            return realName;
        }
        return identity.fakeName();
    }

    /**
     * Variante por UUID (thread-safe, sem exigir a região do viewer). A checagem de bypass
     * lê apenas a permissão do viewer, como já ocorre no listener de pacotes.
     */
    public String displayNameForViewer(UUID viewerId, UUID targetId, String realName) {
        FakeIdentity identity = identities.get(targetId);
        if (identity == null || viewerId == null) {
            return realName;
        }
        if (viewerId.equals(targetId)) {
            return realName;
        }
        Player viewer = Bukkit.getPlayer(viewerId);
        if (viewer != null && canBypass(viewer)) {
            return realName;
        }
        return identity.fakeName();
    }

    /** Token legacy `§k<fakeName>§r` para a nametag TextDisplay (ou o nome real). */
    public String maskedToken(UUID realUuid, String realName) {
        FakeIdentity identity = identities.get(realUuid);
        return identity == null ? realName : "§k" + identity.fakeName() + "§r";
    }

    /** Componente obfuscado (TextDecoration.OBFUSCATED) com o fakeName. */
    public Component maskedComponent(FakeIdentity identity) {
        if (identity == null) {
            return Component.empty();
        }
        return Component.text(identity.fakeName())
                .color(NamedTextColor.WHITE)
                .decorate(TextDecoration.OBFUSCATED);
    }

    /** Substitui o nick real pelo fakeName obfuscado dentro de um Component. */
    public Component maskNameInComponent(Component component, UUID realUuid, String realName) {
        if (component == null || realName == null || realName.isEmpty()) {
            return component;
        }
        FakeIdentity identity = identities.get(realUuid);
        if (identity == null) {
            return component;
        }
        Component replacement = maskedComponent(identity);
        return component.replaceText(builder -> builder.matchLiteral(realName).replacement(replacement));
    }

    /**
     * Mascara recursivamente o nick real de <b>qualquer</b> jogador com identidade falsa ativa
     * em texto, argumentos de componentes traduzíveis (ex.: mensagens de morte), filhos e
     * hover events ({@code SHOW_TEXT} / {@code SHOW_ENTITY}).
     *
     * @param viewerId jogador que vai receber o componente; seu próprio nick nunca é mascarado
     *                 quando {@code viewerId == target}. {@code null} mascara todos.
     */
    public Component maskHiddenNames(Component component, UUID viewerId) {
        if (component == null || identities.isEmpty()) {
            return component;
        }
        MaskContext ctx = buildMaskContext(viewerId);
        if (ctx == null) {
            return component;
        }
        return maskRecursive(component, ctx);
    }

    /** Variante que mascara todas as identidades ativas (ex.: console). */
    public Component maskHiddenNames(Component component) {
        return maskHiddenNames(component, null);
    }

    /**
     * Versão para texto simples/legado: troca nomes reais de identidades ocultas por
     * {@code §k<fakeName>§r}, com boundary seguro e case-insensitive.
     */
    public String maskHiddenNames(String text, UUID viewerId) {
        if (text == null || text.isEmpty() || identities.isEmpty()) {
            return text;
        }
        MaskContext ctx = buildMaskContext(viewerId);
        if (ctx == null) {
            return text;
        }
        Matcher matcher = ctx.pattern.matcher(text);
        StringBuilder builder = new StringBuilder(text.length() + 16);
        boolean found = false;
        while (matcher.find()) {
            found = true;
            String matched = matcher.group(1);
            FakeIdentity identity = ctx.resolve(matched);
            String replacement = identity != null
                    ? "§k" + identity.fakeName() + "§r"
                    : matched;
            matcher.appendReplacement(builder, Matcher.quoteReplacement(replacement));
        }
        if (!found) {
            return text;
        }
        matcher.appendTail(builder);
        return builder.toString();
    }

    private static final class MaskContext {
        final Pattern pattern;
        final Map<String, FakeIdentity> byLowerName;
        final Set<UUID> realIds;

        MaskContext(Pattern pattern, Map<String, FakeIdentity> byLowerName, Set<UUID> realIds) {
            this.pattern = pattern;
            this.byLowerName = byLowerName;
            this.realIds = realIds;
        }

        FakeIdentity resolve(String matched) {
            return matched == null ? null : byLowerName.get(matched.toLowerCase(Locale.ROOT));
        }

        boolean contains(FakeIdentity identity) {
            return identity != null && realIds.contains(identity.realUuid());
        }
    }

    private MaskContext buildMaskContext(UUID viewerId) {
        List<FakeIdentity> active = new ArrayList<>();
        for (FakeIdentity identity : identities.values()) {
            if (identity == null || identity.realName() == null || identity.realName().isEmpty()) {
                continue;
            }
            if (viewerId != null && viewerId.equals(identity.realUuid())) {
                continue;
            }
            active.add(identity);
        }
        if (active.isEmpty()) {
            return null;
        }
        // Nomes mais longos primeiro evitam que um prefixo de outro nome seja mascarado antes.
        active.sort((a, b) -> Integer.compare(b.realName().length(), a.realName().length()));
        StringBuilder regex = new StringBuilder("(?<![A-Za-z0-9_])(");
        Map<String, FakeIdentity> byName = new HashMap<>();
        Set<UUID> realIds = new java.util.HashSet<>();
        for (int i = 0; i < active.size(); i++) {
            FakeIdentity identity = active.get(i);
            if (i > 0) {
                regex.append('|');
            }
            regex.append(Pattern.quote(identity.realName()));
            byName.put(identity.realName().toLowerCase(Locale.ROOT), identity);
            realIds.add(identity.realUuid());
        }
        regex.append(")(?![A-Za-z0-9_])");
        Pattern pattern = Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        return new MaskContext(pattern, byName, realIds);
    }

    private Component maskRecursive(Component component, MaskContext ctx) {
        if (component == null) {
            return null;
        }
        Style maskedStyle = maskStyle(component.style(), ctx);
        List<? extends Component> originalChildren = component.children();
        List<Component> maskedChildren = null;
        if (!originalChildren.isEmpty()) {
            maskedChildren = new ArrayList<>(originalChildren.size());
            for (Component child : originalChildren) {
                maskedChildren.add(maskRecursive(child, ctx));
            }
        }

        if (component instanceof TextComponent text) {
            TextComponent.Builder builder = Component.text();
            if (maskedStyle != null) {
                builder.style(maskedStyle);
            }
            appendMaskedText(builder, text.content(), ctx);
            if (maskedChildren != null) {
                for (Component child : maskedChildren) {
                    builder.append(child);
                }
            }
            return builder.build();
        }

        if (component instanceof TranslatableComponent translatable) {
            TranslatableComponent.Builder builder = Component.translatable();
            if (maskedStyle != null) {
                builder.style(maskedStyle);
            }
            builder.key(translatable.key());
            String fallback = translatable.fallback();
            if (fallback != null) {
                builder.fallback(fallback);
            }
            List<Component> args = new ArrayList<>();
            for (var arg : translatable.arguments()) {
                args.add(maskRecursive(arg.asComponent(), ctx));
            }
            builder.arguments(args);
            if (maskedChildren != null) {
                for (Component child : maskedChildren) {
                    builder.append(child);
                }
            }
            return builder.build();
        }

        Component result = component;
        if (maskedStyle != null && maskedStyle != component.style()) {
            result = result.style(maskedStyle);
        }
        if (maskedChildren != null) {
            result = result.children(maskedChildren);
        }
        return result;
    }

    private Style maskStyle(Style style, MaskContext ctx) {
        if (style == null) {
            return null;
        }
        HoverEvent<?> hover = style.hoverEvent();
        if (hover == null) {
            return style;
        }
        HoverEvent<?> masked = maskHover(hover, ctx);
        return masked == hover ? style : style.hoverEvent(masked);
    }

    private HoverEvent<?> maskHover(HoverEvent<?> hover, MaskContext ctx) {
        if (hover == null) {
            return null;
        }
        HoverEvent.Action<?> action = hover.action();
        if (action == HoverEvent.Action.SHOW_TEXT) {
            Object rawValue = hover.value();
            if (rawValue instanceof Component value) {
                Component masked = maskRecursive(value, ctx);
                if (masked != value) {
                    return HoverEvent.showText(masked);
                }
            }
            return hover;
        }
        if (action == HoverEvent.Action.SHOW_ENTITY) {
            Object rawValue = hover.value();
            if (rawValue instanceof HoverEvent.ShowEntity show) {
                UUID originalId = show.id();
                UUID newId = originalId;
                if (originalId != null) {
                    FakeIdentity identity = identities.get(originalId);
                    if (identity != null && ctx.contains(identity)) {
                        newId = identity.fakeUuid();
                    }
                }
                Component name = show.name();
                Component maskedName = name == null ? null : maskRecursive(name, ctx);
                if (Objects.equals(newId, originalId) && maskedName == name) {
                    return hover;
                }
                return HoverEvent.showEntity(show.type(), newId, maskedName);
            }
        }
        return hover;
    }

    private void appendMaskedText(TextComponent.Builder builder, String content, MaskContext ctx) {
        if (content == null || content.isEmpty()) {
            return;
        }
        if (ctx == null || ctx.pattern == null) {
            builder.append(Component.text(content));
            return;
        }
        Matcher matcher = ctx.pattern.matcher(content);
        int last = 0;
        boolean found = false;
        while (matcher.find()) {
            found = true;
            if (matcher.start() > last) {
                builder.append(Component.text(content.substring(last, matcher.start())));
            }
            String matched = matcher.group(1);
            FakeIdentity identity = ctx.resolve(matched);
            if (identity != null) {
                builder.append(maskedComponent(identity));
            } else {
                builder.append(Component.text(matched));
            }
            last = matcher.end();
        }
        if (!found) {
            builder.append(Component.text(content));
        } else if (last < content.length()) {
            builder.append(Component.text(content.substring(last)));
        }
    }

    /** Permissão configurável de bypass (+ legado anarchytags.nick.ofuscado.view). */
    public boolean canBypass(Player viewer) {
        if (viewer == null) {
            return false;
        }
        String permission = plugin.config().getNickHideConfig().getBypassPermission();
        if (permission != null && !permission.isBlank() && viewer.hasPermission(permission)) {
            return true;
        }
        return !PERM_OBFUSCATED_VIEW.equals(permission) && viewer.hasPermission(PERM_OBFUSCATED_VIEW);
    }

    /** Permissão configurável para usar /escondernick. */
    public boolean canUseObfuscated(Player player) {
        if (player == null) {
            return false;
        }
        return player.hasPermission(plugin.config().getNickHideConfig().getUsePermission());
    }

    /**
     * Chamado no pre-login (async) para que a identidade falsa já exista antes dos
     * primeiros pacotes de PlayerInfoUpdate do join. A validação de quota/permissão
     * ocorre depois em {@link #restoreOnJoin(Player)}.
     */
    public void prepareJoinIdentity(UUID uuid, String name) {
        if (uuid == null || name == null || name.isBlank()) {
            return;
        }
        if (identities.containsKey(uuid)) {
            return;
        }
        if (storage.readMode(uuid) != NickHideMode.OBFUSCATED) {
            return;
        }
        ensureIdentity(uuid, name);
    }

    private FakeIdentity ensureIdentity(UUID uuid, String realName) {
        FakeIdentity existing = identities.get(uuid);
        if (existing != null) {
            if (existing.realName().equals(realName)) {
                return existing;
            }
            FakeIdentity updated = new FakeIdentity(uuid, realName, existing.fakeName(), existing.fakeUuid());
            identitiesByName.remove(existing.realName(), existing);
            identities.put(uuid, updated);
            identitiesByName.put(realName, updated);
            return updated;
        }
        String fakeName = randomFakeName();
        UUID fakeUuid = UUID.randomUUID();
        while (fakeUuid.equals(uuid)) {
            fakeUuid = UUID.randomUUID();
        }
        FakeIdentity created = new FakeIdentity(uuid, realName, fakeName, fakeUuid);
        identities.put(uuid, created);
        identitiesByName.put(realName, created);
        return created;
    }

    private FakeIdentity removeIdentity(UUID uuid) {
        if (uuid == null) {
            return null;
        }
        FakeIdentity removed = identities.remove(uuid);
        if (removed != null) {
            identitiesByName.remove(removed.realName(), removed);
            usedFakeNames.remove(removed.fakeName());
        }
        return removed;
    }

    private void clearIdentities() {
        identities.clear();
        identitiesByName.clear();
        usedFakeNames.clear();
    }

    private String randomFakeName() {
        for (int attempt = 0; attempt < 64; attempt++) {
            StringBuilder builder = new StringBuilder(FAKE_NAME_LENGTH);
            for (int i = 0; i < FAKE_NAME_LENGTH; i++) {
                builder.append(FAKE_ALPHABET.charAt(RANDOM.nextInt(FAKE_ALPHABET.length())));
            }
            String candidate = builder.toString();
            if (usedFakeNames.add(candidate)) {
                return candidate;
            }
        }
        // Fallback determinístico se o espaço de nomes estiver saturado (improvável).
        String fallback = UUID.randomUUID().toString().replace("-", "").substring(0, FAKE_NAME_LENGTH);
        usedFakeNames.add(fallback);
        return fallback;
    }

    /** Executa na região dona do jogador (chamado pelo {@code NametagManager#startJoin}). */
    public void restoreOnJoin(Player player) {
        if (player == null) {
            return;
        }
        UUID id = player.getUniqueId();
        durationCache.put(id, plugin.config().getNickHideConfig().durationMillisFor(player));
        boolean hadIdentity = identities.containsKey(id);

        NickHideMode stored = storage.readMode(id);
        if (stored == NickHideMode.FULL_HIDDEN && !player.hasPermission(PERM_INVISIBLE)) {
            stored = NickHideMode.OFF;
            storage.writeMode(id, NickHideMode.OFF);
        }
        if (stored == NickHideMode.OBFUSCATED && !canUseObfuscated(player)) {
            stored = NickHideMode.OFF;
            storage.writeMode(id, NickHideMode.OFF);
        }
        boolean nickLine = storage.readNickLineEnabled(id);
        nickLineEnabled.put(id, nickLine);

        loadQuota(id);
        if (stored == NickHideMode.OBFUSCATED && remainingMillis(player) <= 0) {
            stored = NickHideMode.OFF;
            storage.writeMode(id, NickHideMode.OFF);
        }

        if (stored == NickHideMode.OFF) {
            active.remove(id);
        } else {
            active.put(id, stored);
        }
        if (stored == NickHideMode.OBFUSCATED) {
            beginObfuscatedSession(id);
            if (!hadIdentity) {
                // Sem preparo no pre-login (ex.: plugin carregado com jogador online):
                // cria agora e reenvia a identidade para quem já estava vendo o nick real.
                FakeIdentity created = ensureIdentity(id, player.getName());
                refreshIdentityForViewers(player, null, created);
            } else {
                ensureIdentity(id, player.getName());
            }
        } else {
            FakeIdentity removed = removeIdentity(id);
            if (removed != null) {
                refreshIdentityForViewers(player, removed, null);
            }
        }
        if (stored != NickHideMode.OFF || !nickLine) {
            scheduleOnOwner(player, () -> applyVisualState(player, false));
        }
    }

    public NickHideToggleResult toggleObfuscated(Player player) {
        if (player == null || !player.isOnline() || !canUseObfuscated(player)) {
            return NickHideToggleResult.DENIED;
        }
        NickHideMode current = getMode(player);
        if (current == NickHideMode.FULL_HIDDEN) {
            return NickHideToggleResult.FULL_HIDDEN;
        }
        if (current == NickHideMode.OBFUSCATED) {
            return setMode(player, NickHideMode.OFF) ? NickHideToggleResult.DISABLED : NickHideToggleResult.DENIED;
        }
        loadQuota(player.getUniqueId());
        if (remainingMillis(player) <= 0) {
            return NickHideToggleResult.QUOTA_EXHAUSTED;
        }
        if (!setMode(player, NickHideMode.OBFUSCATED)) {
            return NickHideToggleResult.DENIED;
        }
        maybeWarn(player);
        return NickHideToggleResult.ENABLED;
    }

    public boolean toggleNickLine(Player player) {
        if (player == null) {
            return false;
        }
        UUID id = player.getUniqueId();
        boolean next = !nickLineEnabled.getOrDefault(id, true);
        nickLineEnabled.put(id, next);
        storage.writeNickLineEnabled(id, next);
        NickHideMode currentMode = getMode(id);
        fireStateChange(player, currentMode, !next, currentMode, next);
        scheduleOnOwner(player, () -> applyVisualState(player, true));
        return next;
    }

    /**
     * Compatibilidade: retorna apenas se o toggle foi aceito. Prefira
     * {@link #toggleInvisibleMode(Player, Player)} para saber o novo estado.
     */
    public boolean toggleInvisible(Player actor, Player target) {
        return toggleInvisibleMode(actor, target) != null;
    }

    /**
     * Alterna o modo invisível de {@code target}.
     *
     * @return o novo modo, ou {@code null} se negado/sem permissão.
     *         A mutação em si é sempre executada na região dona do {@code target}.
     */
    public NickHideMode toggleInvisibleMode(Player actor, Player target) {
        if (actor == null || target == null) {
            return null;
        }
        UUID actorId = actor.getUniqueId();
        UUID targetId = target.getUniqueId();
        boolean self = actorId.equals(targetId);
        NickHideMode next = nextInvisibleMode(targetId);

        if (self) {
            if (!actor.hasPermission(PERM_INVISIBLE)) {
                return null;
            }
            if (!actor.isOnline()) {
                return null;
            }
            if (next == NickHideMode.FULL_HIDDEN && !actor.hasPermission(PERM_INVISIBLE)) {
                return null;
            }
            applyMode(actor, next);
            return next;
        }

        if (!actor.hasPermission(PERM_INVISIBLE_OTHERS)) {
            return null;
        }
        if (!scheduleOnOwner(target, () -> {
            if (!plugin.isEnabled() || !target.isOnline()) {
                return;
            }
            if (next == NickHideMode.FULL_HIDDEN && !target.hasPermission(PERM_INVISIBLE)) {
                return;
            }
            applyMode(target, next);
        })) {
            return null;
        }
        return next;
    }

    /**
     * Define o modo diretamente. Deve ser chamado na região dona do jogador.
     */
    public boolean setMode(Player player, NickHideMode mode) {
        if (player == null || !player.isOnline() || mode == null) {
            return false;
        }
        if (mode == NickHideMode.FULL_HIDDEN && !player.hasPermission(PERM_INVISIBLE)) {
            return false;
        }
        applyMode(player, mode);
        return true;
    }

    public long remainingMillis(Player player) {
        if (player == null) {
            return 0L;
        }
        long quota = durationFor(player);
        if (plugin.config().getNickHideConfig().isUnlimited(quota)) {
            return quota;
        }
        QuotaRuntime runtime = loadQuota(player.getUniqueId());
        long used = runtime == null ? 0L : runtime.usedIncludingSession();
        return Math.max(0L, quota - used);
    }

    public boolean isUnlimited(Player player) {
        if (player == null) {
            return false;
        }
        return plugin.config().getNickHideConfig().isUnlimited(durationFor(player));
    }

    public static String formatDuration(long millis) {
        long totalSeconds = Math.max(0L, millis / 1000L);
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        if (hours > 0) {
            return hours + "h " + minutes + "m " + seconds + "s";
        }
        if (minutes > 0) {
            return minutes + "m " + seconds + "s";
        }
        return seconds + "s";
    }

    /** Chamado na região dona do jogador durante o quit. */
    public void onQuit(Player player) {
        if (player == null) {
            return;
        }
        UUID id = player.getUniqueId();
        if (getMode(id) == NickHideMode.OBFUSCATED) {
            endObfuscatedSession(id, true);
        } else {
            flushQuota(id, true);
        }
        savedProfiles.remove(id);
        active.remove(id);
        nickLineEnabled.remove(id);
        quotas.remove(id);
        durationCache.remove(id);
        removeIdentity(id);
    }

    private NickHideMode nextInvisibleMode(UUID targetId) {
        return getMode(targetId) == NickHideMode.FULL_HIDDEN
                ? NickHideMode.OFF
                : NickHideMode.FULL_HIDDEN;
    }

    /** Deve rodar na região dona do jogador. */
    private void applyMode(Player player, NickHideMode mode) {
        UUID id = player.getUniqueId();
        NickHideMode previous = getMode(id);
        boolean oldNickLine = isNickLineEnabled(id);
        boolean wasObfuscated = previous == NickHideMode.OBFUSCATED;
        FakeIdentity previousIdentity = null;

        if (wasObfuscated && mode != NickHideMode.OBFUSCATED) {
            endObfuscatedSession(id, true);
            previousIdentity = removeIdentity(id);
        }
        if (mode == NickHideMode.OFF) {
            active.remove(id);
            storage.writeMode(id, NickHideMode.OFF);
        } else {
            active.put(id, mode);
            storage.writeMode(id, mode);
        }
        if (mode == NickHideMode.OBFUSCATED) {
            beginObfuscatedSession(id);
            FakeIdentity identity = ensureIdentity(id, player.getName());
            if (!wasObfuscated) {
                refreshIdentityForViewers(player, null, identity);
            }
        } else if (wasObfuscated) {
            refreshIdentityForViewers(player, previousIdentity, null);
        }
        fireStateChange(player, previous, oldNickLine, mode, oldNickLine);
        scheduleOnOwner(player, () -> applyVisualState(player, true));
    }

    /** Dispara {@link NickHideStateChangeEvent} apenas quando o modo público realmente muda. */
    private void fireStateChange(Player player, NickHideMode oldMode, boolean oldNickLine,
                                 NickHideMode newMode, boolean newNickLine) {
        if (player == null || !plugin.isEnabled()) {
            return;
        }
        anarchy.minesky.tags.api.NickHideMode oldApi =
                anarchy.minesky.tags.api.NickHideMode.fromInternal(oldMode, oldNickLine);
        anarchy.minesky.tags.api.NickHideMode newApi =
                anarchy.minesky.tags.api.NickHideMode.fromInternal(newMode, newNickLine);
        if (oldApi == newApi) {
            return;
        }
        try {
            Bukkit.getPluginManager().callEvent(new NickHideStateChangeEvent(player, oldApi, newApi));
        } catch (RuntimeException e) {
            plugin.getLogger().warning("Falha ao disparar NickHideStateChangeEvent: " + e.getMessage());
        }
    }

    /**
     * Envia a troca de identidade (real <-> fake) para todos os viewers na região dona.
     * O self e viewers com bypass nunca são alterados.
     *
     * @param oldIdentity identidade que o viewer conhecia ({@code null} = real)
     * @param newIdentity identidade nova ({@code null} = real)
     */
    private void refreshIdentityForViewers(Player target, FakeIdentity oldIdentity, FakeIdentity newIdentity) {
        if (target == null || !plugin.isEnabled() || !target.isOnline()) {
            return;
        }
        UUID targetId = target.getUniqueId();
        String realName = target.getName();
        UUID oldUuid = oldIdentity != null ? oldIdentity.fakeUuid() : targetId;
        UUID newUuid = newIdentity != null ? newIdentity.fakeUuid() : targetId;

        UserProfile newProfile = buildUserProfile(target, newIdentity);
        Component newDisplayName = newIdentity != null
                ? maskedComponent(newIdentity)
                : defaultListName(target, realName);
        int latency = Math.max(0, target.getPing());
        GameMode gameMode = toPacketGameMode(target.getGameMode());
        int entityId = target.getEntityId();
        Location location = target.getLocation();
        Vector3d position = new Vector3d(location.getX(), location.getY(), location.getZ());
        float yaw = location.getYaw();
        float pitch = location.getPitch();

        NametagManager nametagManager = plugin.getNametagManager();
        Nametag targetTag = nametagManager == null ? null : nametagManager.get(target);
        UUID targetWorldId = target.getWorld() == null ? null : target.getWorld().getUID();

        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (viewer == null) {
                continue;
            }
            UUID viewerId = viewer.getUniqueId();
            if (viewerId.equals(targetId) || canBypass(viewer)) {
                continue;
            }
            boolean externalVisible = nametagManager == null
                    || nametagManager.passesExternalVisibility(viewer, target);
            // Remove o que o viewer conhecia; se não for visível (Fog of War/vanish), não re-adiciona.
            sendSilently(viewer, new WrapperPlayServerPlayerInfoRemove(oldUuid));
            if (!externalVisible) {
                continue;
            }

            WrapperPlayServerPlayerInfoUpdate.PlayerInfo info =
                    new WrapperPlayServerPlayerInfoUpdate.PlayerInfo(
                            newProfile, true, latency, gameMode, newDisplayName, null, 0, true);
            sendSilently(viewer, new WrapperPlayServerPlayerInfoUpdate(EnumSet.copyOf(IDENTITY_ACTIONS), info));

            Boolean trackingState = nametagManager == null ? null : nametagManager.trackingState(viewerId, targetId);
            RegionSnapshot viewerSnapshot = nametagManager == null ? null : nametagManager.snapshots().get(viewerId);
            boolean sameWorld = viewerSnapshot != null && targetWorldId != null
                    && targetWorldId.equals(viewerSnapshot.worldId());
            boolean tracking = nametagManager != null
                    && (Boolean.TRUE.equals(trackingState)
                    || (targetTag != null && targetTag.getViewers().contains(viewerId))
                    || (trackingState == null && sameWorld));
            if (tracking) {
                sendSilently(viewer, new WrapperPlayServerDestroyEntities(entityId));
                sendSilently(viewer, new WrapperPlayServerSpawnPlayer(
                        entityId, newUuid, position, yaw, pitch, Collections.emptyList()));
                if (targetTag != null && !targetTag.isDisposed() && targetTag.getViewers().contains(viewerId)) {
                    RegionSnapshot snapshot = nametagManager.snapshots().get(viewerId);
                    if (snapshot != null) {
                        // Re-monta a TextDisplay no player recém-spawnado.
                        targetTag.hide(viewerId);
                        targetTag.show(snapshot);
                    }
                }
            }
        }

        if (nametagManager != null) {
            nametagManager.tabOrder().recompute(target);
        }
    }

    private UserProfile buildUserProfile(Player target, FakeIdentity identity) {
        if (identity == null) {
            return new UserProfile(target.getUniqueId(), target.getName(), copyTextures(target, false));
        }
        boolean stripTextures = plugin.config().getNickHideConfig().isSpoofSkin();
        return new UserProfile(identity.fakeUuid(), identity.fakeName(), copyTextures(target, stripTextures));
    }

    private List<TextureProperty> copyTextures(Player target, boolean stripTextures) {
        PlayerProfile profile = target.getPlayerProfile();
        if (profile == null) {
            return List.of();
        }
        Collection<ProfileProperty> properties = profile.getProperties();
        if (properties == null || properties.isEmpty()) {
            return List.of();
        }
        List<TextureProperty> textures = new ArrayList<>(properties.size());
        for (ProfileProperty property : properties) {
            if (property == null) {
                continue;
            }
            if (stripTextures && "textures".equalsIgnoreCase(property.getName())) {
                continue;
            }
            textures.add(new TextureProperty(property.getName(), property.getValue(), property.getSignature()));
        }
        return textures;
    }

    private Component defaultListName(Player target, String realName) {
        Component listName = target.playerListName();
        return listName != null ? listName : Component.text(realName);
    }

    private static GameMode toPacketGameMode(org.bukkit.GameMode mode) {
        if (mode == null) {
            return GameMode.SURVIVAL;
        }
        return switch (mode) {
            case CREATIVE -> GameMode.CREATIVE;
            case ADVENTURE -> GameMode.ADVENTURE;
            case SPECTATOR -> GameMode.SPECTATOR;
            default -> GameMode.SURVIVAL;
        };
    }

    private static void sendSilently(Player viewer, PacketWrapper<?> wrapper) {
        if (viewer == null || wrapper == null) {
            return;
        }
        try {
            PacketEvents.getAPI().getPlayerManager().sendPacketSilently(viewer, wrapper);
        } catch (RuntimeException ignored) {
            // Conexão encerrando.
        }
    }

    /** Deve rodar na região dona do jogador. */
    private void applyVisualState(Player player, boolean refreshOthers) {
        if (!plugin.isEnabled() || !player.isOnline()) {
            return;
        }
        NickHideMode mode = getMode(player);
        applySkinForMode(player, mode);

        NametagManager manager = plugin.getNametagManager();
        if (manager == null) {
            return;
        }
        Nametag own = manager.get(player);
        boolean packetsReady = manager.isPacketsReady(player);

        if (own != null) {
            if (mode == NickHideMode.FULL_HIDDEN) {
                own.hideForAll();
            } else if (packetsReady) {
                own.updateVisibility(24);
            }
            if (packetsReady) {
                own.invalidateVisuals();
                own.refreshAllViewerTextsIfChanged();
            }
        }

        if (refreshOthers && packetsReady) {
            UUID playerId = player.getUniqueId();
            for (Nametag tag : manager.getAll()) {
                Player owner = tag.getPlayer();
                if (owner == null || playerId.equals(owner.getUniqueId())) {
                    continue;
                }
                // Só a região dona do outro jogador muta o ClientTextDisplay dele.
                scheduleOnOwner(owner, () -> {
                    if (!plugin.isEnabled()) {
                        return;
                    }
                    if (tag.getViewers().contains(playerId)) {
                        tag.invalidateVisual(playerId);
                        tag.refreshTextIfChanged(player);
                    } else {
                        tag.presentTo(player);
                    }
                });
            }
        }

        manager.tabOrder().recompute(player);
        manager.refreshVisibilityFor(player);
    }

    /** Deve rodar na região dona do jogador. */
    private void applySkinForMode(Player player, NickHideMode mode) {
        if (mode == NickHideMode.OFF) {
            restoreSkin(player);
        } else if (mode == NickHideMode.OBFUSCATED) {
            savedProfiles.computeIfAbsent(player.getUniqueId(), id -> copyProfile(player.getPlayerProfile()));
            applySteveSkin(player);
        }
    }

    private void tickQuotas() {
        if (!plugin.isEnabled()) {
            return;
        }
        persistTicks++;
        boolean persist = persistTicks >= 10;
        if (persist) {
            persistTicks = 0;
        }
        for (UUID id : new ArrayList<>(active.keySet())) {
            if (getMode(id) != NickHideMode.OBFUSCATED) {
                continue;
            }
            Player player = Bukkit.getPlayer(id);
            if (player == null) {
                continue;
            }
            scheduleOnOwner(player, () -> tickObfuscated(player, persist));
        }
    }

    /** Deve rodar na região dona do jogador. */
    private void tickObfuscated(Player player, boolean persist) {
        if (!player.isOnline() || getMode(player) != NickHideMode.OBFUSCATED) {
            return;
        }
        loadQuota(player.getUniqueId());
        long remaining = remainingMillis(player);
        if (remaining <= 0) {
            expireObfuscated(player);
            return;
        }
        maybeWarn(player);
        if (persist) {
            flushQuota(player.getUniqueId(), false);
        }
    }

    /** Deve rodar na região dona do jogador. */
    private void expireObfuscated(Player player) {
        setMode(player, NickHideMode.OFF);
        plugin.getMessageManager().send(player, "escondernick.timer-expired");
    }

    /** Deve rodar na região dona do jogador. */
    private void maybeWarn(Player player) {
        NickHideConfig config = plugin.config().getNickHideConfig();
        long warnAt = config.getWarnRemainingMillis();
        if (warnAt <= 0 || isUnlimited(player)) {
            return;
        }
        QuotaRuntime runtime = quotas.get(player.getUniqueId());
        if (runtime == null) {
            return;
        }
        long remaining = remainingMillis(player);
        if (remaining > warnAt) {
            return;
        }
        if (!runtime.markWarned()) {
            return;
        }
        flushQuota(player.getUniqueId(), true);
        plugin.getMessageManager().send(player, "escondernick.timer-warning",
                "time", formatDuration(remaining));
    }

    private void beginObfuscatedSession(UUID id) {
        QuotaRuntime runtime = loadQuota(id);
        if (runtime != null) {
            runtime.startSession();
        }
    }

    private void endObfuscatedSession(UUID id, boolean persist) {
        QuotaRuntime runtime = quotas.get(id);
        if (runtime == null) {
            return;
        }
        runtime.endSession();
        if (persist) {
            flushQuota(id, true);
        }
    }

    /**
     * Carrega (uma única vez, de forma atômica) a cota do jogador e aplica o rollover diário.
     */
    private QuotaRuntime loadQuota(UUID id) {
        if (id == null) {
            return null;
        }
        QuotaRuntime runtime = quotas.computeIfAbsent(id, key -> {
            QuotaRuntime fresh = new QuotaRuntime();
            fresh.apply(storage.readQuota(key));
            return fresh;
        });
        if (runtime.rollover(LocalDate.now().toString())) {
            flushQuota(id, true);
        }
        return runtime;
    }

    private void flushQuota(UUID id, boolean forceWrite) {
        if (id == null) {
            return;
        }
        QuotaRuntime runtime = quotas.get(id);
        if (runtime == null) {
            return;
        }
        NickHideStorage.QuotaSnapshot snapshot = runtime.snapshot();
        if (!forceWrite && snapshot.isEmpty()) {
            return;
        }
        storage.writeQuota(id, snapshot);
    }

    private long durationFor(Player player) {
        NickHideConfig config = plugin.config().getNickHideConfig();
        if (player == null) {
            return config.durationMillisFor(null);
        }
        return durationCache.computeIfAbsent(player.getUniqueId(), id -> config.durationMillisFor(player));
    }

    /** Executa na região dona do jogador — sem leitura de estado alheio. */
    private void restoreSkin(Player player) {
        PlayerProfile saved = savedProfiles.remove(player.getUniqueId());
        if (saved != null) {
            player.setPlayerProfile(copyProfile(saved));
        }
    }

    private static void applySteveSkin(Player player) {
        PlayerProfile profile = Bukkit.createProfile(player.getUniqueId(), player.getName());
        profile.setProperty(new ProfileProperty("textures", STEVE_TEXTURE));
        player.setPlayerProfile(profile);
    }

    private static PlayerProfile copyProfile(PlayerProfile source) {
        PlayerProfile copy = Bukkit.createProfile(source.getUniqueId(), source.getName());
        Collection<ProfileProperty> properties = source.getProperties();
        if (properties != null) {
            for (ProfileProperty property : properties) {
                copy.setProperty(property);
            }
        }
        return copy;
    }

    private void cancelTicker() {
        ScheduledTask task = quotaTask;
        quotaTask = null;
        if (task != null) {
            try {
                task.cancel();
            } catch (RuntimeException ignored) {
                // Scheduler já encerrado (shutdown).
            }
        }
    }

    private boolean scheduleOnOwner(Player player, Runnable action) {
        if (player == null || action == null) {
            return false;
        }
        try {
            player.getScheduler().run(plugin, task -> {
                if (plugin.isEnabled()) {
                    action.run();
                }
            }, null);
            return true;
        } catch (RuntimeException e) {
            // Jogador removido / plugin desabilitando.
            return false;
        }
    }

    /** Reaplica a skin na região dona, mantendo o perfil salvo até a task rodar. */
    private void scheduleRestoreSkin(UUID id, FakeIdentity oldIdentity) {
        Player player = Bukkit.getPlayer(id);
        if (player == null) {
            savedProfiles.remove(id);
            return;
        }
        try {
            player.getScheduler().run(plugin, task -> {
                PlayerProfile saved = savedProfiles.remove(id);
                if (player.isOnline()) {
                    if (saved != null) {
                        player.setPlayerProfile(copyProfile(saved));
                    }
                    if (oldIdentity != null) {
                        refreshIdentityForViewers(player, oldIdentity, null);
                    }
                }
            }, () -> savedProfiles.remove(id));
        } catch (RuntimeException e) {
            savedProfiles.remove(id);
        }
    }

    private void stopForReload() {
        for (UUID id : new ArrayList<>(active.keySet())) {
            NickHideMode mode = getMode(id);
            flushQuota(id, true);
            if (mode == NickHideMode.OBFUSCATED) {
                endObfuscatedSession(id, true);
                active.remove(id);
                storage.writeMode(id, NickHideMode.OFF);
                FakeIdentity removed = removeIdentity(id);
                scheduleRestoreSkin(id, removed);
            }
        }
    }

    private void stopForShutdown() {
        storage.beginBatch();
        try {
            for (Map.Entry<UUID, QuotaRuntime> entry : quotas.entrySet()) {
                QuotaRuntime runtime = entry.getValue();
                runtime.endSession();
                NickHideStorage.QuotaSnapshot snapshot = runtime.snapshot();
                if (!snapshot.isEmpty()) {
                    storage.writeQuota(entry.getKey(), snapshot);
                }
            }
        } finally {
            storage.flushSync();
        }
        savedProfiles.clear();
        active.clear();
        nickLineEnabled.clear();
        quotas.clear();
        clearIdentities();
    }

    /**
     * Estado de cota de um jogador. Todos os acessos são sincronizados; os campos
     * nunca são lidos de forma parcial entre threads.
     */
    private static final class QuotaRuntime {

        private String day = "";
        private long usedMillis;
        private boolean warned;
        private long sessionStart;

        synchronized void apply(NickHideStorage.QuotaSnapshot snapshot) {
            this.day = snapshot == null || snapshot.day() == null ? "" : snapshot.day();
            this.usedMillis = snapshot == null ? 0L : Math.max(0L, snapshot.usedMillis());
            this.warned = snapshot != null && snapshot.warned();
            this.sessionStart = 0L;
        }

        /**
         * @return {@code true} se houve virada de dia e o estado foi resetado.
         */
        synchronized boolean rollover(String today) {
            if (today == null) {
                return false;
            }
            if (today.equals(day)) {
                return false;
            }
            day = today;
            usedMillis = 0L;
            warned = false;
            if (sessionStart != 0L) {
                sessionStart = System.currentTimeMillis();
            }
            return true;
        }

        synchronized void startSession() {
            if (sessionStart == 0L) {
                sessionStart = System.currentTimeMillis();
            }
        }

        synchronized void endSession() {
            if (sessionStart == 0L) {
                return;
            }
            usedMillis += Math.max(0L, System.currentTimeMillis() - sessionStart);
            sessionStart = 0L;
        }

        /**
         * @return {@code true} apenas na primeira chamada (marca o aviso como enviado).
         */
        synchronized boolean markWarned() {
            if (warned) {
                return false;
            }
            warned = true;
            return true;
        }

        synchronized long usedIncludingSession() {
            if (sessionStart <= 0L) {
                return usedMillis;
            }
            return usedMillis + Math.max(0L, System.currentTimeMillis() - sessionStart);
        }

        synchronized NickHideStorage.QuotaSnapshot snapshot() {
            return new NickHideStorage.QuotaSnapshot(day, usedIncludingSession(), warned);
        }
    }
}
