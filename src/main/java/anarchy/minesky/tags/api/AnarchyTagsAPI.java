package anarchy.minesky.tags.api;

import anarchy.minesky.tags.AnarchyTags;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Optional;
import java.util.UUID;

/**
 * API pública e estável do AnarchyTags para plugins externos (AnarchyCore, AnarchyClans, etc.).
 *
 * <p><b>Thread-safety / Folia:</b> todos os métodos novos desta API leem apenas snapshots
 * imutáveis e mapas concorrentes ({@code ConcurrentHashMap}), nunca acessando entidades ou
 * regiões de outros jogadores. Podem ser chamados de qualquer thread (região, async ou Netty).</p>
 *
 * <p><b>Obtenção:</b></p>
 * <pre>{@code
 * Optional<AnarchyTagsAPI> api = AnarchyTagsAPI.get();
 * if (api.isPresent()) { ... }
 * // ou via Bukkit ServicesManager:
 * AnarchyTagsAPI api = Bukkit.getServicesManager().load(AnarchyTagsAPI.class);
 * }</pre>
 */
public interface AnarchyTagsAPI {

    /**
     * Retorna a API se o AnarchyTags estiver habilitado e registrado.
     * Seguro para chamar de qualquer thread.
     */
    static @NotNull Optional<AnarchyTagsAPI> get() {
        return Optional.ofNullable(AnarchyTags.getAPI());
    }

    /** {@code true} se a API estiver disponível no momento. */
    static boolean isAvailable() {
        return AnarchyTags.getAPI() != null;
    }

    // ------------------------------------------------------------------
    // API legada (mantida para compatibilidade)
    // ------------------------------------------------------------------

    /**
     * Força a atualização do texto da tag para todos que estão olhando o jogador.
     */
    void refreshTag(@NotNull Player target);

    /**
     * Define um formato customizado de placeholder exclusivo para este jogador.
     */
    void setCustomFormat(@NotNull Player player, @Nullable String format);

    /**
     * Recarrega a configuração do plugin e sincroniza as tags na hora.
     */
    void reload();

    /**
     * Registra um filtro de visibilidade (fog of war, zonas, etc.). Thread-safe.
     */
    void registerVisibilityFilter(@NotNull NametagVisibilityFilter filter);

    /**
     * Remove um filtro registrado anteriormente.
     */
    void unregisterVisibilityFilter(@NotNull NametagVisibilityFilter filter);

    /**
     * Avalia se a tag 3D de {@code target} deve aparecer para {@code viewer}
     * (distância, vanish, nick-hide, filtros externos, etc.).
     */
    boolean isNametagVisibleFor(@NotNull Player viewer, @NotNull Player target);

    /**
     * Modo de esconder nick persistido do jogador (enum interno legado).
     *
     * @deprecated prefira {@link #getHideMode(UUID)} com o enum público {@link NickHideMode}.
     */
    @Deprecated
    @NotNull
    anarchy.minesky.tags.nick.NickHideMode getNickHideMode(@NotNull Player player);

    /**
     * Se a linha do nick ({@code {player}}) está habilitada na tag (prefixo / economia / clãs permanecem no modo normal).
     */
    boolean isNickLineEnabled(@NotNull Player player);

    /**
     * Reavalia visibilidade e texto das tags afetadas por {@code target} (após mudar fog of war, etc.).
     */
    void refreshVisibilityFor(@NotNull Player target);

    // ------------------------------------------------------------------
    // Identidade & /escondernick (thread-safe por UUID)
    // ------------------------------------------------------------------

    /**
     * {@code true} se o jogador está com identidade falsa ativa (modo {@link NickHideMode#OBFUSCATED}).
     * Seguro para qualquer thread.
     */
    boolean isNickHidden(@Nullable UUID playerId);

    /**
     * Retorna os dados da identidade falsa ativa do jogador, se houver.
     * Nunca bloqueia nem lê entidades.
     */
    @NotNull
    Optional<HiddenNickInfo> getHiddenNick(@Nullable UUID playerId);

    /**
     * Resolve o UUID real a partir de um UUID real ou de um {@code fakeUuid} ativo.
     */
    @NotNull
    Optional<UUID> resolveRealUuid(@Nullable UUID fakeOrRealUuid);

    /**
     * Resolve o UUID real a partir de um {@code fakeName} ativo (case-insensitive).
     */
    @NotNull
    Optional<UUID> resolveRealUuidByFakeName(@Nullable String fakeName);

    /**
     * {@code true} se a nametag 3D do jogador está totalmente invisível
     * (modo {@link NickHideMode#INVISIBLE}).
     */
    boolean isTagInvisible(@Nullable UUID playerId);

    /**
     * Modo público de ocultação do nick do jogador ({@link NickHideMode#NORMAL} se desconhecido).
     */
    @NotNull
    NickHideMode getHideMode(@Nullable UUID playerId);

    /**
     * {@code true} se o viewer pode ver identidades reais (permissão de bypass).
     * Consoles normalmente bypassam.
     */
    boolean canBypassHiddenNick(@Nullable CommandSender viewer);

    /**
     * Variante por UUID, baseada no snapshot de região do viewer (sem ler entidades alheias).
     */
    boolean canBypassHiddenNick(@Nullable UUID viewerId);

    /**
     * {@code true} quando a identidade de {@code targetId} deve ser mascarada para
     * {@code viewerId} (viewer diferente do alvo, sem bypass e com identidade ativa).
     * Um viewer {@code null} é tratado como sem bypass (mascara).
     */
    boolean shouldHideIdentity(@Nullable UUID viewerId, @Nullable UUID targetId);

    // ------------------------------------------------------------------
    // Formatação e mascaramento (para chat/morte/logs de outros plugins)
    // ------------------------------------------------------------------

    /**
     * Nome que o viewer deve ver: {@code fakeName} se a identidade estiver oculta para ele,
     * ou {@code realNameFallback} caso contrário. Seguro para qualquer thread.
     */
    @NotNull
    String getEffectiveName(@Nullable UUID viewerId, @Nullable UUID targetId,
                            @NotNull String realNameFallback);

    /**
     * Display name que o viewer deve ver: {@code §k<fakeName>} (componente decorado) se a
     * identidade estiver oculta para ele, ou {@code realDisplayFallback} caso contrário.
     */
    @NotNull
    Component getEffectiveDisplayName(@Nullable UUID viewerId, @Nullable UUID targetId,
                                      @NotNull Component realDisplayFallback);

    /**
     * Mascaramento recursivo de um {@link Component} (texto, componentes traduzíveis,
     * argumentos, filhos e hover events). Recebe o viewer para preservar o nick do próprio
     * jogador e não mascarar nada para quem tem bypass.
     */
    @Nullable
    Component maskHiddenNames(@Nullable Component component, @Nullable UUID viewerId);

    /**
     * Versão para texto simples/legado: troca nomes reais de identidades ocultas por
     * {@code §k<fakeName>§r} com boundary seguro.
     */
    @Nullable
    String maskHiddenNames(@Nullable String text, @Nullable UUID viewerId);

    // ------------------------------------------------------------------
    // Tags / snapshot
    // ------------------------------------------------------------------

    /**
     * Snapshot imutável do estado de tag/nick do jogador, montado só com dados em cache.
     */
    @NotNull
    Optional<TagSnapshot> getTagSnapshot(@Nullable UUID playerId);
}
