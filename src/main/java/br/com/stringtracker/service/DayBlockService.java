package br.com.stringtracker.service;

import br.com.stringtracker.dto.AffectedBookingResponse;
import br.com.stringtracker.dto.DayBlockRequest;
import br.com.stringtracker.dto.DayBlockResponse;
import br.com.stringtracker.model.Club;
import br.com.stringtracker.model.ClubCoach;
import br.com.stringtracker.model.Coach;
import br.com.stringtracker.model.User;
import br.com.stringtracker.model.schedule.DayBlock;
import br.com.stringtracker.model.schedule.LessonSlot;
import br.com.stringtracker.model.schedule.LessonSlotStatus;
import br.com.stringtracker.repository.BookingRepository;
import br.com.stringtracker.repository.ClubCoachRepository;
import br.com.stringtracker.repository.DayBlockRepository;
import br.com.stringtracker.repository.LessonSlotRepository;
import br.com.stringtracker.service.BookingCancellationService.StaffCancellation;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.ws.rs.NotFoundException;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Supplier;

/**
 * Bloqueio de um dia do professor (AGND-04, PROFAPP-03). O admin bloqueia o dia só no clube dele; o professor, em
 * todos os clubes. Sem confirmação a chamada só lista as reservas afetadas; com confirmação os horários do dia ainda
 * por começar viram BLOCKED e as reservas deles são canceladas com reembolso integral. O dia fica registrado, e a
 * geração de horários passa a pulá-lo. A linha do professor é travada antes de mexer nos horários. Quando é o admin
 * que bloqueia, o professor recebe um único push com o total de reservas canceladas.
 */
@ApplicationScoped
public class DayBlockService {

    @Inject
    ClubAccessService access;

    @Inject
    CurrentUserService currentUserService;

    @Inject
    ClubCoachRepository clubCoachRepository;

    @Inject
    LessonSlotRepository lessonSlotRepository;

    @Inject
    BookingRepository bookingRepository;

    @Inject
    DayBlockRepository dayBlockRepository;

    @Inject
    BookingCancellationService cancellationService;

    @Inject
    LessonNotifier notifier;

    @Inject
    Clock clock;

    public DayBlockResponse blockForClub(long clubId, long coachId, DayBlockRequest request) {
        return block(request, () -> {
            access.requireClubAdmin(clubId);
            ClubCoach link = clubCoachRepository.findByClubAndCoach(clubId, coachId)
                    .filter(ClubCoach::isActive)
                    .orElseThrow(() -> new NotFoundException("Professor não vinculado a este clube"));
            return new Target(link.getCoach(), link.getClub());
        });
    }

    public DayBlockResponse blockForCoach(DayBlockRequest request) {
        return block(request, () -> new Target(access.requireCurrentCoach(), null));
    }

    /** {@code club} nulo bloqueia o dia em todos os clubes do professor. */
    private record Target(Coach coach, Club club) {
    }

    /** O bloqueio e os cancelamentos são gravados juntos; os reembolsos vêm depois do commit, um a um. */
    private DayBlockResponse block(DayBlockRequest request, Supplier<Target> authorize) {
        LocalDate day = request.date();
        if (!request.confirm()) {
            return QuarkusTransaction.requiringNew().call(() -> preview(authorize.get(), day));
        }
        List<StaffCancellation> cancelled = QuarkusTransaction.requiringNew().call(() -> {
            Target target = authorize.get();
            requireNotPast(day);
            List<StaffCancellation> applied = apply(target.coach(), target.club(), day);
            if (target.club() != null) {
                notifier.coachDayBlockedByClub(target.club(), target.coach(), day, applied.size());
            }
            return applied;
        });
        cancellationService.settleAll(cancelled);
        return new DayBlockResponse(day, true, cancellationService.describe(cancelled));
    }

    private void requireNotPast(LocalDate day) {
        if (day.isBefore(LocalDate.now(clock))) {
            throw new BusinessRuleException("Não é possível bloquear um dia que já passou");
        }
    }

    private DayBlockResponse preview(Target target, LocalDate day) {
        requireNotPast(day);
        List<LessonSlot> slots = upcomingSlots(target.coach(), target.club(), day, LockModeType.NONE);
        return new DayBlockResponse(day, false, bookingRepository.listActiveOfSlots(LessonSlot.idsOf(slots)).stream()
                .map(AffectedBookingResponse::from).toList());
    }

    private List<StaffCancellation> apply(Coach coach, Club club, LocalDate day) {
        lessonSlotRepository.lockCoachSchedule(coach);
        List<LessonSlot> slots = upcomingSlots(coach, club, day, LockModeType.PESSIMISTIC_WRITE);
        User actor = currentUserService.requireCurrentUser();
        slots.forEach(slot -> slot.setStatus(LessonSlotStatus.BLOCKED));
        if (!dayBlockRepository.exists(coach.getId(), idOf(club), day)) {
            dayBlockRepository.persist(DayBlock.create(coach, club, day, actor));
        }
        List<Long> bookingIds = bookingRepository.listActiveIdsOfSlots(LessonSlot.idsOf(slots));
        return cancellationService.cancelAllWithFullRefund(bookingIds, actor);
    }

    /** Horários do dia que ainda não começaram, no clube dado ou em todos se for nulo. */
    private List<LessonSlot> upcomingSlots(Coach coach, Club club, LocalDate day, LockModeType lock) {
        return lessonSlotRepository.listUpcomingOfCoachOnDay(coach.getId(), idOf(club),
                day.atStartOfDay(clock.getZone()).toInstant(), day.plusDays(1).atStartOfDay(clock.getZone()).toInstant(),
                clock.instant(), lock);
    }

    private static Long idOf(Club club) {
        return club == null ? null : club.getId();
    }
}
