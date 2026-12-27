package br.com.stringtracker.repository;

import br.com.stringtracker.model.AccountToken;
import br.com.stringtracker.model.AccountTokenPurpose;
import io.quarkus.hibernate.orm.panache.PanacheQuery;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.LockModeType;

import java.time.Instant;
import java.util.Optional;

@ApplicationScoped
public class AccountTokenRepository implements PanacheRepository<AccountToken> {

    public Optional<AccountToken> findUsable(String tokenHash, AccountTokenPurpose purpose) {
        return usable(tokenHash, purpose).firstResultOptional();
    }

    /** Trava a linha para que dois usos simultâneos do mesmo link não passem juntos. */
    public Optional<AccountToken> findUsableForUpdate(String tokenHash, AccountTokenPurpose purpose) {
        return usable(tokenHash, purpose).withLock(LockModeType.PESSIMISTIC_WRITE).firstResultOptional();
    }

    private PanacheQuery<AccountToken> usable(String tokenHash, AccountTokenPurpose purpose) {
        return find("tokenHash = ?1 and purpose = ?2 and usedAt is null and expiresAt > ?3 and active = true "
                + "and user.active = true and user.email = email", tokenHash, purpose, Instant.now());
    }

    public boolean issuedSince(long userId, AccountTokenPurpose purpose, Instant since) {
        return count("user.id = ?1 and purpose = ?2 and registrationDate > ?3", userId, purpose, since) > 0;
    }

    public boolean everSent(long userId, AccountTokenPurpose purpose) {
        return count("user.id = ?1 and purpose = ?2 and sentAt is not null", userId, purpose) > 0;
    }

    public void markSent(long id, Instant sentAt) {
        update("sentAt = ?1 where id = ?2", sentAt, id);
    }

    /** Usado um link, os outros do mesmo tipo da conta deixam de valer. */
    public void useAll(long userId, AccountTokenPurpose purpose, Instant usedAt) {
        update("usedAt = ?1 where user.id = ?2 and purpose = ?3 and usedAt is null", usedAt, userId, purpose);
    }
}
