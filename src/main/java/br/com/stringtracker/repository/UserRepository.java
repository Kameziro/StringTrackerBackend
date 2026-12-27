package br.com.stringtracker.repository;

import br.com.stringtracker.model.User;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.LockModeType;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

@ApplicationScoped
public class UserRepository implements PanacheRepository<User> {

    /** Inclui contas desativadas: o keycloak_id continua reservado a elas. */
    public Optional<User> findByKeycloakId(String keycloakId) {
        return find("keycloakId", keycloakId).firstResultOptional();
    }

    /** Inclui contas desativadas: o e-mail continua reservado a elas. */
    public Optional<User> findByEmail(String email) {
        return find("email", email).firstResultOptional();
    }

    public Optional<User> findActiveByEmailIgnoreCase(String email) {
        return find("active = true and lower(email) = lower(?1)", email.trim()).firstResultOptional();
    }

    /** Usuários ativos cujo nome contém o texto (sem diferenciar maiúsculas), por nome. */
    public List<User> searchActiveByName(String text, int limit) {
        String escaped = text.trim().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return find("active = true and lower(name) like ?1 escape '\\' order by name, id", "%" + escaped + "%")
                .page(0, limit).list();
    }

    public List<User> findAvailableTodayByCategoryAndCity(int category, Long cityId) {
        return list(
                "active = true and category = ?1 and availableToday = true and city.id = ?2 ORDER BY name ASC",
                category,
                cityId
        );
    }

    public List<User> findByCategoryAndCity(int category, Long cityId) {
        return list("active = true and category = ?1 and city.id = ?2", category, cityId);
    }

    /** Trava o usuário até o fim da transação: os limites por usuário são conferidos um pedido por vez. */
    public User lock(User user) {
        // Por consulta e não findById: o findById junta a cidade, e aí o Hibernate só trava num segundo select.
        return find("id", user.getId()).withLock(LockModeType.PESSIMISTIC_WRITE).singleResult();
    }
}
