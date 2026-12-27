package br.com.stringtracker.repository;

import br.com.stringtracker.model.GameInterest;
import br.com.stringtracker.model.GameInterestStatus;
import br.com.stringtracker.model.OpenGame;
import br.com.stringtracker.model.OpenGameStatus;
import br.com.stringtracker.model.User;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@ApplicationScoped
public class GameInterestRepository implements PanacheRepository<GameInterest> {

    public Optional<GameInterest> findByGameAndUser(OpenGame game, User user) {
        return find("active = true and game = ?1 and user = ?2", game, user).firstResultOptional();
    }

    public List<GameInterest> findByGame(OpenGame game) {
        return findByGames(List.of(game));
    }

    /** Os interesses de vários jogos numa consulta só, já com os jogadores, por ordem de chegada. */
    public List<GameInterest> findByGames(List<OpenGame> games) {
        return games.isEmpty() ? List.of() : list("""
                select i from GameInterest i
                join fetch i.user u left join fetch u.city c left join fetch c.state
                where i.active = true and i.game in ?1
                order by i.registrationDate, i.id
                """, games);
    }

    /** Em quantos jogos futuros, não cancelados, o usuário ocupa vaga. */
    public long countUpcomingOf(User user, Instant now) {
        return count("""
                active = true and user = ?1 and status in (?2, ?3)
                and game.active = true and game.status <> ?4 and game.startsAt > ?5
                """, user, GameInterestStatus.INTERESTED, GameInterestStatus.CONFIRMED, OpenGameStatus.CANCELLED, now);
    }

    /** Quem ocupa vaga além do organizador: interessados e já confirmados. */
    public long countInterested(OpenGame game) {
        return count("active = true and game = ?1 and status in (?2, ?3)", game,
                GameInterestStatus.INTERESTED, GameInterestStatus.CONFIRMED);
    }

    public List<GameInterest> findInterestedOrdered(OpenGame game) {
        return list(
                "active = true and game = ?1 and status = ?2 ORDER BY registrationDate ASC",
                game,
                GameInterestStatus.INTERESTED
        );
    }
}
