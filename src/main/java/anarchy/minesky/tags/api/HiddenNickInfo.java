package anarchy.minesky.tags.api;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;

import java.util.UUID;

/**
 * Snapshot imutável de uma identidade falsa ativa enquanto um jogador está no modo
 * {@link NickHideMode#OBFUSCATED}.
 *
 * <p>Todos os campos são valores simples/concorrentes; o record pode ser lido de
 * qualquer thread/região no Folia sem tocar em entidades.</p>
 *
 * @param realUuid UUID real do jogador
 * @param realName nick real do jogador
 * @param fakeUuid UUID falso enviado aos viewers sem bypass
 * @param fakeName nome falso enviado aos viewers sem bypass
 * @param mode     modo público atual do jogador
 */
public record HiddenNickInfo(
        UUID realUuid,
        String realName,
        UUID fakeUuid,
        String fakeName,
        NickHideMode mode
) {

    /** Componente {@code §k<fakeName>} (decorado com {@link TextDecoration#OBFUSCATED}). */
    public Component obfuscatedComponent() {
        String safeName = fakeName == null ? "" : fakeName;
        return Component.text(safeName)
                .color(NamedTextColor.WHITE)
                .decorate(TextDecoration.OBFUSCATED);
    }

    /** Token legado {@code §k<fakeName>§r}, útil em textos antigos/placeholders. */
    public String obfuscatedLegacyToken() {
        String safeName = fakeName == null ? "" : fakeName;
        return "§k" + safeName + "§r";
    }
}
