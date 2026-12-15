package anarchy.minesky.tags.api;

import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * Snapshot imutável do estado de tag/nick de um jogador, montado apenas a partir de
 * caches em memória (mapas concorrentes). Nunca bloqueia nem acessa entidades, sendo
 * seguro para leitura de qualquer thread no Folia.
 *
 * @param playerId       UUID do jogador
 * @param hideMode       modo público de ocultação do nick
 * @param tagInvisible   {@code true} se a nametag 3D está oculta (modo {@link NickHideMode#INVISIBLE})
 * @param nickHidden     {@code true} se existe identidade falsa ativa ({@link NickHideMode#OBFUSCATED})
 * @param fakeName       nome falso atual, ou {@code null} quando não há identidade ativa
 * @param resolvedPrefix prefixo resolvido em cache para o Tab/nametag (vazio se não houver)
 * @param resolvedSuffix sufixo resolvido em cache para o Tab/nametag (vazio se não houver)
 */
public record TagSnapshot(
        UUID playerId,
        NickHideMode hideMode,
        boolean tagInvisible,
        boolean nickHidden,
        @Nullable String fakeName,
        String resolvedPrefix,
        String resolvedSuffix
) {
}
