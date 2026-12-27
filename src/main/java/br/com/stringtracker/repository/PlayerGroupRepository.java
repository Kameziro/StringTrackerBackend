package br.com.stringtracker.repository;

import br.com.stringtracker.model.PlayerGroup;
import br.com.stringtracker.model.User;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.LockModeType;

import java.util.List;
import java.util.Optional;

@ApplicationScoped
public class PlayerGroupRepository implements PanacheRepository<PlayerGroup> {

    public Optional<PlayerGroup> findActiveById(Long id) {
        return find("active = true and id = ?1", id).firstResultOptional();
    }

    /** Trava o grupo até o fim da transação: entradas, saídas e mudanças de função acontecem uma por vez. */
    public Optional<PlayerGroup> findActiveByIdForUpdate(Long id) {
        return find("active = true and id = ?1", id)
                .withLock(LockModeType.PESSIMISTIC_WRITE).firstResultOptional();
    }

    public List<PlayerGroup> listOrdered(int page, int size) {
        return find("active = true ORDER BY name ASC, id ASC").page(page, size).list();
    }

    public long countCreatedBy(User user) {
        return count("active = true and createdBy = ?1", user);
    }

    public Optional<PlayerGroup> findByNameIgnoreCase(String name) {
        return find("active = true and lower(name) = ?1", name.toLowerCase()).firstResultOptional();
    }
}
