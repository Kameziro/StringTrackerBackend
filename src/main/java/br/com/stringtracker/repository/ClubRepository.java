package br.com.stringtracker.repository;

import br.com.stringtracker.model.Club;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@ApplicationScoped
public class ClubRepository implements PanacheRepository<Club> {

    public List<Club> listAllActive() {
        return list("active = true ORDER BY name ASC");
    }

    // O filtro `active` é explícito: @SQLRestriction na BaseEntity (@MappedSuperclass) não é aplicado pelo Hibernate.
    public Optional<Club> findActiveById(long id) {
        return find("id = ?1 and active = true", id).firstResultOptional();
    }

    public List<Club> listActiveByIds(Collection<Long> ids) {
        return ids.isEmpty() ? List.of() : list("id in ?1 and active = true", ids);
    }

    public Optional<Club> findByNameIgnoreCase(String name) {
        return find("active = true and lower(name) = lower(?1)", name.trim()).firstResultOptional();
    }

    /** Cria o clube/lugar se ainda não existir (nome livre do usuário). */
    public Club findOrCreateByName(String name) {
        String trimmed = name.trim();
        return findByNameIgnoreCase(trimmed).orElseGet(() -> {
            Club club = Club.create(trimmed);
            persist(club);
            return club;
        });
    }
}
