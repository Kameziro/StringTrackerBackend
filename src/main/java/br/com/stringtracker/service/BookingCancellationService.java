package br.com.stringtracker.service;

import br.com.stringtracker.dto.AffectedBookingResponse;
import br.com.stringtracker.dto.BookingResponse;
import br.com.stringtracker.model.Coach;
import br.com.stringtracker.model.User;
import br.com.stringtracker.model.schedule.Booking;
import br.com.stringtracker.model.schedule.BookingStatus;
import br.com.stringtracker.repository.BookingRepository;
import br.com.stringtracker.service.payment.RefundService;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotFoundException;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

/**
 * Cancelamento de reserva por aluno, clube ou professor, com o registro de quem cancelou, quando e quanto foi
 * devolvido (CANC-06). O aluno só tem reembolso com 24h ou mais de antecedência; clube e professor devolvem
 * sempre o valor integral. Todo cancelamento acontece com a linha da reserva travada, antes do pagamento. Reúne
 * também as ações do admin sobre um reembolso que falhou (reiniciar e resolver manualmente), com a mesma trava.
 *
 * <p>São dois passos. Primeiro o cancelamento e o pedido de reembolso são gravados juntos, sem chamar o provedor. Só
 * depois do commit o Pix é acertado, uma reserva por vez e sem transação durante a chamada: provedor lento ou fora do ar não desfaz o
 * cancelamento, e nenhum valor é devolvido de uma aula que continua confirmada. O que não couber no segundo passo
 * fica pendente no banco para os jobs.
 */
@ApplicationScoped
public class BookingCancellationService {

    /** Antecedência mínima para o aluno ser reembolsado quando cancela (CANC-01, CANC-02). */
    public static final Duration FULL_REFUND_NOTICE = Duration.ofHours(24);

    /** Tempo que um pedido espera o provedor num cancelamento em lote; o resto fica para os jobs. */
    private static final Duration SETTLE_BUDGET = Duration.ofSeconds(20);

    private static final Logger LOG = Logger.getLogger(BookingCancellationService.class);

    /** Reserva cancelada pelo clube ou pelo professor cujo Pix falta acertar; só a aula confirmada avisa o aluno. */
    public record StaffCancellation(long bookingId, boolean wasConfirmed) {
    }

    @Inject
    CurrentUserService currentUserService;

    @Inject
    ClubAccessService access;

    @Inject
    BookingRepository bookingRepository;

    @Inject
    BookingService bookingService;

    @Inject
    RefundService refundService;

    @Inject
    LessonNotifier notifier;

    @Inject
    Clock clock;

    public BookingResponse cancelByStudent(long bookingId) {
        QuarkusTransaction.requiringNew().run(() -> applyStudentCancellation(bookingId));
        settle(bookingId, true, booking -> {
        });
        return responseOf(bookingId);
    }

    private void applyStudentCancellation(long bookingId) {
        User student = currentUserService.requireCurrentUser();
        Booking booking = bookingRepository.findByIdAndStudentForUpdate(bookingId, student.getId())
                .orElseThrow(BookingCancellationService::notFound);
        if (booking.getStatus() != BookingStatus.CONFIRMED) {
            throw new BusinessRuleException("Só é possível cancelar aulas confirmadas");
        }
        requireNotStarted(booking);
        Instant refundDeadline = booking.getLessonSlot().getStartsAt().minus(FULL_REFUND_NOTICE);
        cancel(booking, student, !clock.instant().isAfter(refundDeadline));
        notifier.coachBookingCancelled(booking);
    }

    public BookingResponse cancelByClub(long clubId, long bookingId) {
        StaffCancellation cancelled = QuarkusTransaction.requiringNew().call(() -> {
            access.requireClubAdmin(clubId);
            User admin = currentUserService.requireCurrentUser();
            Booking booking = lockClubBooking(clubId, bookingId);
            StaffCancellation cancellation = cancelWithFullRefund(booking, admin);
            if (cancellation.wasConfirmed()) {
                notifier.coachBookingCancelledByClub(booking);
            }
            return cancellation;
        });
        settleAll(List.of(cancelled));
        return responseOf(bookingId);
    }

    /** Reinicia as tentativas de um reembolso que falhou e tenta já (CANC-05). Só admin do clube da reserva. */
    public BookingResponse restartRefund(long clubId, long bookingId) {
        QuarkusTransaction.requiringNew().run(() -> {
            access.requireClubAdmin(clubId);
            refundService.restart(lockClubBooking(clubId, bookingId));
        });
        refundService.attemptRestarted(bookingId);
        return responseOf(bookingId);
    }

    /** Dá por resolvido por fora um reembolso que falhou, registrando quem e quando (CANC-05). */
    @Transactional
    public BookingResponse resolveRefundManually(long clubId, long bookingId) {
        access.requireClubAdmin(clubId);
        User admin = currentUserService.requireCurrentUser();
        Booking booking = lockClubBooking(clubId, bookingId);
        refundService.resolveManually(booking, admin);
        return BookingResponse.from(booking, null);
    }

    /** A reserva ativa travada, que tem de ser do clube dado. */
    private Booking lockClubBooking(long clubId, long bookingId) {
        Booking booking = bookingRepository.findActiveForUpdate(bookingId)
                .orElseThrow(BookingCancellationService::notFound);
        if (booking.getLessonSlot().getClubCoach().getClub().getId() != clubId) {
            throw new ForbiddenException("Esta reserva é de outro clube");
        }
        return booking;
    }

    public BookingResponse cancelByCoach(long bookingId) {
        StaffCancellation cancelled = QuarkusTransaction.requiringNew().call(() -> {
            Coach coach = access.requireCurrentCoach();
            Booking booking = bookingRepository.findActiveForUpdate(bookingId)
                    .orElseThrow(BookingCancellationService::notFound);
            if (!booking.getLessonSlot().getCoach().getId().equals(coach.getId())) {
                throw new ForbiddenException("Esta aula é de outro professor");
            }
            return cancelWithFullRefund(booking, coach.getUser());
        });
        settleAll(List.of(cancelled));
        return responseOf(bookingId);
    }

    private BookingResponse responseOf(long bookingId) {
        return QuarkusTransaction.requiringNew()
                .call(() -> BookingResponse.from(bookingRepository.findById(bookingId), null));
    }

    /**
     * Grava o cancelamento de uma reserva já travada, com o valor integral a devolver se {@code refund}. Reserva
     * segurada (Pix ainda não pago) só libera a vaga: um pagamento que apareça depois é reembolsado.
     */
    private void cancel(Booking booking, User actor, boolean refund) {
        if (booking.getStatus() == BookingStatus.HELD) {
            bookingService.releaseHold(booking, BookingStatus.CANCELLED);
        } else {
            booking.setStatus(BookingStatus.CANCELLED);
            if (refund) {
                refundService.openRefund(booking);
            }
        }
        booking.setCancelledBy(actor);
        booking.setCancelledAt(clock.instant());
        if (booking.getRefundAmountCents() == null) {
            booking.setRefundAmountCents(0L);
        }
    }

    /**
     * Cancela com reembolso integral as reservas ativas dos ids dados (as que já não estão ativas ficam de fora), na
     * transação de quem chama, sem falar com o provedor. Depois do commit, quem chama passa o resultado a
     * {@link #settleAll}. Cada reserva é travada antes de ser lida: um webhook ou o job de expiração pode ter mudado o
     * estado dela desde que os ids foram listados.
     */
    public List<StaffCancellation> cancelAllWithFullRefund(Collection<Long> bookingIds, User actor) {
        List<StaffCancellation> cancelled = new ArrayList<>();
        for (long bookingId : bookingIds) {
            bookingRepository.findActiveForUpdate(bookingId)
                    .filter(booking -> booking.getStatus().holdsSeat())
                    .ifPresent(booking -> cancelled.add(cancelByStaff(booking, actor)));
        }
        return cancelled;
    }

    /**
     * Acerta o Pix das reservas canceladas e avisa os alunos, uma reserva por vez, depois do commit do
     * cancelamento. Não lança: o que o provedor não aceitar, ou não couber em {@link #SETTLE_BUDGET}, segue pendente
     * para os jobs, e o aviso diz que o reembolso está sendo processado.
     */
    public void settleAll(List<StaffCancellation> cancelled) {
        long start = System.nanoTime();
        for (StaffCancellation cancellation : cancelled) {
            boolean callProvider = System.nanoTime() - start < SETTLE_BUDGET.toNanos();
            settle(cancellation.bookingId(), callProvider, booking -> {
                if (cancellation.wasConfirmed()) {
                    notifier.bookingCancelledByStaff(booking);
                }
            });
        }
    }

    private void settle(long bookingId, boolean callProvider, Consumer<Booking> then) {
        try {
            if (callProvider) {
                refundService.attemptOpened(bookingId);
                bookingService.invalidateReleasedPix(bookingId);
            }
        } catch (RuntimeException e) {
            LOG.errorf(e, "O Pix da reserva cancelada %d ficou para os jobs", bookingId);
        }
        try {
            QuarkusTransaction.requiringNew().run(() -> then.accept(bookingRepository.findById(bookingId)));
        } catch (RuntimeException e) {
            LOG.errorf(e, "O aluno da reserva cancelada %d não foi avisado", bookingId);
        }
    }

    /** As reservas canceladas como ficaram depois de {@link #settleAll}, para a resposta. */
    public List<AffectedBookingResponse> describe(List<StaffCancellation> cancelled) {
        List<Long> ids = cancelled.stream().map(StaffCancellation::bookingId).toList();
        return QuarkusTransaction.requiringNew()
                .call(() -> bookingRepository.listByIds(ids).stream().map(AffectedBookingResponse::from).toList());
    }

    private StaffCancellation cancelWithFullRefund(Booking booking, User actor) {
        if (!booking.getStatus().holdsSeat()) {
            throw new BusinessRuleException("Esta reserva não pode ser cancelada");
        }
        requireNotStarted(booking);
        return cancelByStaff(booking, actor);
    }

    /** Cancelamento do clube ou do professor: sempre reembolso integral. */
    private StaffCancellation cancelByStaff(Booking booking, User actor) {
        boolean wasConfirmed = booking.getStatus() == BookingStatus.CONFIRMED;
        cancel(booking, actor, true);
        return new StaffCancellation(booking.getId(), wasConfirmed);
    }

    private void requireNotStarted(Booking booking) {
        if (!clock.instant().isBefore(booking.getLessonSlot().getStartsAt())) {
            throw new BusinessRuleException("A aula já começou");
        }
    }

    private static NotFoundException notFound() {
        return new NotFoundException("Reserva não encontrada");
    }
}
