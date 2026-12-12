package anarchy.minesky.tags.nametags;

import anarchy.minesky.tags.api.NametagVisibilityFilter;
import org.bukkit.entity.Player;

import java.util.List;

final class VisibilityFilterChain {

    private VisibilityFilterChain() {}

    /**
     * A lista recebida já deve estar ordenada por prioridade (feito no registro),
     * evitando sort a cada verificação de visibilidade.
     */
    static boolean passes(List<NametagVisibilityFilter> filters, Player viewer, Player target) {
        if (viewer == null || target == null) {
            return false;
        }
        if (filters == null || filters.isEmpty()) {
            return true;
        }
        for (NametagVisibilityFilter filter : filters) {
            if (!filter.shouldShow(viewer, target)) {
                return false;
            }
        }
        return true;
    }
}
