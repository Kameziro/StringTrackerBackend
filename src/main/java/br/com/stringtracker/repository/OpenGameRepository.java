package br.com.stringtracker.repository;

import br.com.stringtracker.model.OpenGame;
import br.com.stringtracker.model.OpenGameStatus;
import br.com.stringtracker.model.User;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.LockModeType;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@ApplicationScoped
public class OpenGameRepository implements PanacheRepository<OpenGame> {

    public Optional<OpenGame> findActiveById(Long id) {
        return find("active = true and id = ?1", id).firstResultOptional();
    }

    /** Trava o jogo até o fim da transação: quem entra, sai ou confirma decide sobre as vagas um por vez. */
    public Optional<OpenGame> findActiveByIdForUpdate(Long id) {
        return find("active = true and id = ?1", id)
                .withLock(LockModeType.PESSIMISTIC_WRITE).firstResultOptional();
    }

    /**
     * Jogos abertos visíveis: mesma categoria e cidade (sem grupo),
     * ou jogos de grupos dos quais faço parte. Jogo que já começou sai da lista.
     */
    public List<OpenGame> findOpenVisibleTo(User user, int category, Long cityId, Instant now) {
        return list(
                """
                active = true and status = ?1 and startsAt > ?5 and (
                  (group is null and category = ?2 and organizer.city.id = ?3)
                  or (group is not null and group.id in (
                    select gm.group.id from GroupMember gm where gm.active = true and gm.user = ?4
                  ))
                )
                ORDER BY startsAt ASC
                """,
                OpenGameStatus.OPEN,
                category,
                cityId,
                user,
                now
        );
    }

    public List<OpenGame> findForUser(User user) {
        List<OpenGame> organized = list("active = true and organizer = ?1", user);
        List<OpenGame> interested = list(
                "active = true and id IN (SELECT gi.game.id FROM GameInterest gi WHERE gi.active = true and gi.user = ?1)",
                user
        );
        Map<Long, OpenGame> byId = new LinkedHashMap<>();
        for (OpenGame game : organized) {
            byId.put(game.getId(), game);
        }
        for (OpenGame game : interested) {
            byId.putIfAbsent(game.getId(), game);
        }
        List<OpenGame> merged = new ArrayList<>(byId.values());
        merged.sort(Comparator.comparing(OpenGame::getStartsAt).reversed());
        return merged;
    }
}
