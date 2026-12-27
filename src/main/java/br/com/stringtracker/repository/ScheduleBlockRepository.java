package br.com.stringtracker.repository;

import br.com.stringtracker.model.schedule.ScheduleBlock;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.LocalTime;
import java.util.List;
import java.util.Optional;

@ApplicationScoped
public class ScheduleBlockRepository implements PanacheRepository<ScheduleBlock> {

    // O filtro `active` é explícito: o Hibernate não aplica filtros herdados da BaseEntity (@MappedSuperclass).
    /** Blocos que ainda geram horários: ativos e com o professor ainda vinculado ao clube. */
    public List<Long> listGeneratingIds() {
        return getEntityManager().createQuery(
                        "select b.id from ScheduleBlock b where b.active = true and b.clubCoach.active = true order by b.id",
                        Long.class)
                .getResultList();
    }

    public Optional<ScheduleBlock> findActiveById(long id) {
        return find("id = ?1 and active = true", id).firstResultOptional();
    }

    /**
     * Se o professor já tem, em qualquer clube, um bloco que gera horários no mesmo dia da semana e cruza o intervalo.
     * Quem cria blocos trava antes a agenda do professor, para dois pedidos simultâneos não passarem juntos.
     */
    public boolean coachHasOverlap(long coachId, int dayOfWeek, LocalTime start, LocalTime end) {
        return count("""
                        clubCoach.coach.id = ?1 and active = true and clubCoach.active = true
                        and dayOfWeek = ?2 and startTime < ?4 and endTime > ?3
                        """, coachId, (short) dayOfWeek, start, end) > 0;
    }

    /** Blocos ativos dos professores ainda vinculados ao clube, por professor, dia e início. */
    public List<ScheduleBlock> listActiveOfClub(long clubId) {
        return getEntityManager().createQuery(
                        "select b from ScheduleBlock b join fetch b.clubCoach cc join fetch cc.coach c join fetch c.user u"
                                + " where cc.club.id = :clubId and b.active = true and cc.active = true"
                                + " order by u.name, c.id, b.dayOfWeek, b.startTime",
                        ScheduleBlock.class)
                .setParameter("clubId", clubId)
                .getResultList();
    }

    public List<ScheduleBlock> listActiveOfLink(long clubCoachId) {
        return list("clubCoach.id = ?1 and active = true", clubCoachId);
    }
}
