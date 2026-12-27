package br.com.stringtracker.repository;

import br.com.stringtracker.model.GameInterestStatus;
import br.com.stringtracker.model.OpenGame;
import br.com.stringtracker.model.OpenGameStatus;
import br.com.stringtracker.model.User;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.LockModeType;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@ApplicationScoped
public class OpenGameRepository implements PanacheRepository<OpenGame> {

    /** Traz tudo o que a resposta mostra, para a lista não consultar o banco de novo a cada jogo. */
    private static final String WITH_DETAILS = """
            select g from OpenGame g
            join fetch g.organizer o left join fetch o.city oc left join fetch oc.state
            left join fetch g.club left join fetch g.group
            where
            """;

    public Optional<OpenGame> findActiveById(Long id) {
        return find("active = true and id = ?1", id).firstResultOptional();
    }

    /** Trava o jogo até o fim da transação: quem entra, sai ou confirma decide sobre as vagas um por vez. */
    public Optional<OpenGame> findActiveByIdForUpdate(Long id) {
        return find("active = true and id = ?1", id)
                .withLock(LockModeType.PESSIMISTIC_WRITE).firstResultOptional();
    }

    /**
     * Uma página dos jogos abertos visíveis: mesma categoria e cidade (sem grupo),
     * ou jogos de grupos dos quais faço parte. Jogo que já começou sai da lista.
     */
    public List<OpenGame> findOpenVisibleTo(User user, int category, Long cityId, Instant now, int page, int size) {
        return find(WITH_DETAILS + """
                g.active = true and g.status = ?1 and g.startsAt > ?5 and (
                  (g.group is null and g.category = ?2 and g.city.id = ?3)
                  or (g.group is not null and g.group.id in (
                    select gm.group.id from GroupMember gm where gm.active = true and gm.user = ?4
                  ))
                )
                order by g.startsAt, g.id
                """,
                OpenGameStatus.OPEN,
                category,
                cityId,
                user,
                now
        ).page(page, size).list();
    }

    /** Uma página dos jogos que o usuário organiza ou nos quais está, do mais novo para o mais antigo. */
    public List<OpenGame> findForUser(User user, int page, int size) {
        return find(WITH_DETAILS + """
                g.active = true and (g.organizer = ?1 or g.id in (
                  select gi.game.id from GameInterest gi
                  where gi.active = true and gi.user = ?1 and gi.status in (?2, ?3)
                ))
                order by g.startsAt desc, g.id desc
                """,
                user,
                GameInterestStatus.INTERESTED,
                GameInterestStatus.CONFIRMED
        ).page(page, size).list();
    }

    /** Jogos do organizador ainda à procura de jogadores ou de confirmação, com horário no futuro. */
    public long countUpcomingUnconfirmed(User organizer, Instant now) {
        return count("active = true and organizer = ?1 and status in (?2, ?3) and startsAt > ?4",
                organizer, OpenGameStatus.OPEN, OpenGameStatus.FULL, now);
    }

    /** Tudo o que o organizador publicou desde o instante, inclusive jogos cancelados ou excluídos. */
    public long countCreatedSince(User organizer, Instant since) {
        return count("organizer = ?1 and registrationDate > ?2", organizer, since);
    }
}
