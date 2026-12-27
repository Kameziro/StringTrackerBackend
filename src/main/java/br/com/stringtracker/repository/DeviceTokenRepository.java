package br.com.stringtracker.repository;

import br.com.stringtracker.model.DeviceToken;
import br.com.stringtracker.model.User;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@ApplicationScoped
public class DeviceTokenRepository implements PanacheRepository<DeviceToken> {

    public Optional<DeviceToken> findByToken(String expoPushToken) {
        return find("active = true and expoPushToken = ?1", expoPushToken).firstResultOptional();
    }

    public List<DeviceToken> findByUser(User user) {
        return list("active = true and user = ?1", user);
    }

    /** Do registrado (ou visto de novo) há menos tempo para o mais antigo. */
    public List<DeviceToken> findByUserNewestFirst(User user) {
        return list("active = true and user = ?1 order by updateDate desc, id desc", user);
    }

    /** Desativa o token só se ele ainda for deste usuário. */
    public void excludeOf(User user, String expoPushToken, Instant now) {
        update("active = false, exclusionDate = ?1, updateDate = ?1 where active = true and user = ?2 and expoPushToken = ?3",
                now, user, expoPushToken);
    }

    public void excludeByIds(Collection<Long> ids, Instant now) {
        update("active = false, exclusionDate = ?1, updateDate = ?1 where active = true and id in ?2", now, ids);
    }

    public List<DeviceToken> findByUserIds(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return List.of();
        }
        return list("active = true and user.active = true and user.id in ?1", userIds);
    }
}
