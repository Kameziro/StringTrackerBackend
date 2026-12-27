package br.com.stringtracker.service;

import br.com.stringtracker.dto.AffectedBookingResponse;
import br.com.stringtracker.dto.ClubCoachesResponse;
import br.com.stringtracker.dto.CoachMeResponse;
import br.com.stringtracker.dto.CoachOffersResponse;
import br.com.stringtracker.dto.CoachPricesResponse;
import br.com.stringtracker.dto.PendingInviteResponse;
import br.com.stringtracker.dto.UnlinkCoachResponse;
import br.com.stringtracker.dto.UpdateCoachOffersRequest;
import br.com.stringtracker.dto.UpdateCoachPricesRequest;
import br.com.stringtracker.model.ClubCoach;
import br.com.stringtracker.model.Coach;
import br.com.stringtracker.model.Invite;
import br.com.stringtracker.model.InviteKind;
import br.com.stringtracker.model.schedule.LessonSlot;
import br.com.stringtracker.model.schedule.LessonSlotStatus;
import br.com.stringtracker.model.schedule.ScheduleBlock;
import br.com.stringtracker.repository.BookingRepository;
import br.com.stringtracker.repository.ClubCoachRepository;
import br.com.stringtracker.repository.InviteRepository;
import br.com.stringtracker.repository.LessonSlotRepository;
import br.com.stringtracker.repository.ScheduleBlockRepository;
import br.com.stringtracker.service.BookingCancellationService.StaffCancellation;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.NotFoundException;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * Tipos de aula oferecidos (pelo professor), preços por clube e saída do professor do clube (pelo admin do clube).
 */
@ApplicationScoped
public class CoachService {

    @Inject
    ClubAccessService access;

    @Inject
    CurrentUserService currentUserService;

    @Inject
    ClubCoachRepository clubCoachRepository;

    @Inject
    LessonSlotRepository lessonSlotRepository;

    @Inject
    ScheduleBlockRepository scheduleBlockRepository;

    @Inject
    BookingRepository bookingRepository;

    @Inject
    BookingCancellationService cancellationService;

    @Inject
    InviteRepository inviteRepository;

    @Inject
    ObjectStorage storage;

    @Inject
    Clock clock;

    @Transactional
    public ClubCoachesResponse listCoaches(long clubId) {
        access.requireClubAdmin(clubId);
        Instant now = clock.instant();
        return new ClubCoachesResponse(
                clubCoachRepository.listActiveOfClub(clubId).stream()
                        .map(link -> ClubCoachesResponse.Coach.from(link, storage)).toList(),
                inviteRepository.listPendingOfClub(clubId, InviteKind.COACH).stream()
                        .map(invite -> PendingInviteResponse.from(invite, now)).toList());
    }

    /** O perfil do professor logado: tipos que oferece e, por clube ativo onde atende, os preços do clube. */
    @Transactional
    public CoachMeResponse me() {
        Coach coach = access.requireCurrentCoach();
        return CoachMeResponse.from(coach, clubCoachRepository.listActiveOfCoach(coach.getId()), storage);
    }

    @Transactional
    public CoachOffersResponse updateOffers(UpdateCoachOffersRequest request) {
        Coach coach = access.requireCurrentCoach();
        coach.setOffersSingles(request.singles());
        coach.setOffersDoubles(request.doubles());
        coach.setOffersGroup(request.group());
        return CoachOffersResponse.from(coach);
    }

    @Transactional
    public CoachPricesResponse updatePrices(long clubId, long coachId, UpdateCoachPricesRequest request) {
        access.requireClubAdmin(clubId);
        ClubCoach link = clubCoachRepository.findByClubAndCoach(clubId, coachId)
                .filter(ClubCoach::isActive)
                .orElseThrow(() -> new NotFoundException("Professor não vinculado a este clube"));
        link.setPriceSinglesCents(request.singlesCents());
        link.setPriceDoublesCents(request.doublesCents());
        link.setPriceGroupCents(request.groupCents());
        return CoachPricesResponse.from(link);
    }

    /**
     * Desvincula o professor do clube (PROF-06). Sem {@code confirm} lista as aulas futuras afetadas e não muda nada;
     * com {@code confirm} cancela-as com reembolso integral, remove os horários futuros e os blocos do clube e inativa o
     * vínculo e os convites de professor pendentes dele. O vínculo com outros clubes não é tocado. A linha do professor é travada antes dos horários.
     */
    public UnlinkCoachResponse unlink(long clubId, long coachId, boolean confirm) {
        if (!confirm) {
            return QuarkusTransaction.requiringNew().call(() -> previewUnlink(requireLinkAsAdmin(clubId, coachId)));
        }
        List<StaffCancellation> cancelled = QuarkusTransaction.requiringNew()
                .call(() -> applyUnlink(requireLinkAsAdmin(clubId, coachId)));
        // Depois do commit: os reembolsos vão um a um e não desfazem o desvínculo.
        cancellationService.settleAll(cancelled);
        return new UnlinkCoachResponse(true, cancellationService.describe(cancelled));
    }

    private ClubCoach requireLinkAsAdmin(long clubId, long coachId) {
        access.requireClubAdmin(clubId);
        return clubCoachRepository.findByClubAndCoach(clubId, coachId)
                .filter(ClubCoach::isActive)
                .orElseThrow(() -> new NotFoundException("Professor não vinculado a este clube"));
    }

    private UnlinkCoachResponse previewUnlink(ClubCoach link) {
        List<LessonSlot> slots = lessonSlotRepository.listUpcomingOfLink(link.getId(), clock.instant(),
                LockModeType.NONE);
        return new UnlinkCoachResponse(false, bookingRepository.listActiveOfSlots(LessonSlot.idsOf(slots)).stream()
                .map(AffectedBookingResponse::from).toList());
    }

    private List<StaffCancellation> applyUnlink(ClubCoach link) {
        long clubId = link.getClub().getId();
        inviteRepository.lockInvitesOfClub(clubId);
        lessonSlotRepository.lockCoachSchedule(link.getCoach());
        List<LessonSlot> slots = lessonSlotRepository.listUpcomingOfLink(link.getId(), clock.instant(),
                LockModeType.PESSIMISTIC_WRITE);
        List<Long> bookingIds = bookingRepository.listActiveIdsOfSlots(LessonSlot.idsOf(slots));
        List<StaffCancellation> cancelled = cancellationService.cancelAllWithFullRefund(bookingIds,
                currentUserService.requireCurrentUser());
        slots.forEach(slot -> slot.setStatus(LessonSlotStatus.REMOVED));
        scheduleBlockRepository.listActiveOfLink(link.getId()).forEach(ScheduleBlock::markExcluded);
        link.markExcluded();
        // Um convite de sobra traria o professor de volta sem o clube querer.
        inviteRepository.findPending(clubId, link.getCoach().getUser().getEmail(), InviteKind.COACH)
                .forEach(Invite::markExcluded);
        return cancelled;
    }
}
