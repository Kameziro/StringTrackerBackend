package br.com.stringtracker.repository;

import br.com.stringtracker.model.Invite;
import br.com.stringtracker.model.InviteKind;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.LockModeType;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@ApplicationScoped
public class InviteRepository implements PanacheRepository<Invite> {

    // O filtro `active` é explícito: @SQLRestriction na BaseEntity (@MappedSuperclass) não é aplicado pelo Hibernate.
    public Optional<Invite> findByTokenHash(String tokenHash) {
        return find("tokenHash = ?1 and active = true", tokenHash).firstResultOptional();
    }

    /** Trava a linha para que dois aceites simultâneos do mesmo convite não passem juntos. */
    public Optional<Invite> findByTokenHashForUpdate(String tokenHash) {
        return find("tokenHash = ?1 and active = true", tokenHash)
                .withLock(LockModeType.PESSIMISTIC_WRITE).firstResultOptional();
    }

    /**
     * Serializa, até o fim da transação, tudo o que muda convites e admins do clube. É um lock só disso, e não o da
     * linha do clube: a renovação do token do Mercado Pago trava essa linha com uma reserva já travada.
     */
    public void lockInvitesOfClub(long clubId) {
        getEntityManager()
                .createNativeQuery("select cast(pg_advisory_xact_lock(hashtextextended(:key, 0)) as text)", String.class)
                .setParameter("key", "club-invites:" + clubId)
                .getSingleResult();
    }

    /** Só o id do clube, para travar os convites dele antes de ler o convite. */
    public Optional<Long> findClubIdByTokenHash(String tokenHash) {
        return getEntityManager().createQuery(
                        "select i.club.id from Invite i where i.tokenHash = :hash and i.active = true", Long.class)
                .setParameter("hash", tokenHash)
                .getResultStream().findFirst();
    }

    public List<Invite> findPending(long clubId, String email, InviteKind kind) {
        return list("club.id = ?1 and lower(email) = lower(?2) and kind = ?3 and acceptedAt is null and active = true",
                clubId, email.trim(), kind);
    }

    public Optional<Invite> findPendingById(long clubId, long inviteId) {
        return find("id = ?1 and club.id = ?2 and acceptedAt is null and active = true", inviteId, clubId)
                .firstResultOptional();
    }

    /** Convites emitidos pelo clube desde {@code since}; os cancelados e os substituídos contam, porque o e-mail já saiu. */
    public long countIssuedSince(long clubId, Instant since) {
        return count("club.id = ?1 and registrationDate > ?2", clubId, since);
    }

    /** O clube já convidou esse e-mail, para qualquer papel, desde {@code since}. */
    public boolean wasIssuedSince(long clubId, String email, Instant since) {
        return count("club.id = ?1 and registrationDate > ?2 and lower(email) = lower(?3)", clubId, since, email) > 0;
    }

    /** Convites do tipo ainda não aceitos, os mais recentes primeiro; reemitir invalida o anterior, então não há repetidos. */
    public List<Invite> listPendingOfClub(long clubId, InviteKind kind) {
        return list("club.id = ?1 and kind = ?2 and acceptedAt is null and active = true order by id desc",
                clubId, kind);
    }
}
