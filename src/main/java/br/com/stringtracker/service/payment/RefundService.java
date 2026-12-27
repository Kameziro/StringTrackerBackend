package br.com.stringtracker.service.payment;

import br.com.stringtracker.model.Club;
import br.com.stringtracker.model.User;
import br.com.stringtracker.model.schedule.Booking;
import br.com.stringtracker.model.schedule.Payment;
import br.com.stringtracker.model.schedule.PaymentMode;
import br.com.stringtracker.model.schedule.PaymentStatus;
import br.com.stringtracker.model.schedule.RefundStatus;
import br.com.stringtracker.repository.BookingRepository;
import br.com.stringtracker.repository.PaymentRepository;
import br.com.stringtracker.service.BusinessRuleException;
import br.com.stringtracker.service.LessonNotifier;
import br.com.stringtracker.service.payment.PaymentGateway.ClubCredentials;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Reembolso total de reserva paga com Pix, sem perder reembolso que falhou (CANC-05): a falha deixa a reserva
 * com {@code refund_status = PENDING} e o {@code RefundRetryJob} tenta de novo a cada 15 minutos. Passadas
 * 24 horas de tentativas (a inicial mais 96 retentativas) o reembolso vira {@code FAILED}, e o admin do clube pode
 * reiniciar as tentativas ({@link #restart}) ou marcá-lo como resolvido por fora ({@link #resolveManually}).
 * O pedido de reembolso ({@link #openRefund}) é gravado junto com o que o causou, e o provedor só é chamado depois do
 * commit ({@link #attemptOpened}), sem transação aberta: assim nenhum valor é devolvido de uma aula que continua
 * confirmada, e um provedor lento não prende o banco.
 */
@ApplicationScoped
public class RefundService {

    public static final Duration RETRY_INTERVAL = Duration.ofMinutes(15);
    public static final int MAX_ATTEMPTS = 1 + (int) (Duration.ofHours(24).dividedBy(RETRY_INTERVAL));

    /** Folga para quem abriu o reembolso fazer a primeira tentativa; se ele não fizer, o job faz. */
    private static final Duration FIRST_ATTEMPT_GRACE = Duration.ofMinutes(1);

    private static final Logger LOG = Logger.getLogger(RefundService.class);

    @Inject
    BookingRepository bookingRepository;

    @Inject
    PaymentRepository paymentRepository;

    @Inject
    PaymentGateway gateway;

    @Inject
    LessonNotifier notifier;

    @Inject
    Clock clock;

    /**
     * Registra o reembolso integral como pendente, sem chamar o provedor. Não faz nada para reserva paga por fora, sem
     * pagamento aprovado ou cujo reembolso já foi pedido. A reserva vem travada.
     */
    @Transactional
    public void openRefund(Booking booking) {
        if (booking.getPaymentMode() != PaymentMode.PIX || booking.getRefundStatus() != RefundStatus.NONE) {
            return;
        }
        paymentRepository.findByBookingId(booking.getId())
                .filter(payment -> payment.getStatus() == PaymentStatus.APPROVED)
                .ifPresent(payment -> {
                    booking.setRefundAmountCents(payment.getAmountCents());
                    booking.setRefundStatus(RefundStatus.PENDING);
                    payment.setNextRefundAt(clock.instant().plus(FIRST_ATTEMPT_GRACE));
                });
    }

    /**
     * Primeira tentativa de um reembolso recém-aberto; as seguintes são do job. Chame depois do commit que o abriu. Não
     * faz nada se ele já foi tentado ou resolvido.
     */
    public void attemptOpened(long bookingId) {
        claim(bookingId, payment -> payment.getRefundAttempts() == 0).ifPresent(attempt -> run(attempt, false));
    }

    /** Nova tentativa de um reembolso pendente; ignora o que já foi resolvido, ou está sendo tentado, por outra via. */
    public void retry(long paymentId) {
        QuarkusTransaction.requiringNew().call(() -> paymentRepository.findBookingIdByPaymentId(paymentId))
                .flatMap(bookingId -> claim(bookingId, payment -> payment.getNextRefundAt() != null
                        && !payment.getNextRefundAt().isAfter(clock.instant())))
                .ifPresent(attempt -> run(attempt, true));
    }

    /**
     * O admin reinicia as tentativas de um reembolso FAILED: ele volta a PENDING com a contagem em zero. A tentativa de
     * agora é {@link #attemptRestarted}, depois do commit; se ela falhar, o job retoma de 15 em 15 minutos. A reserva
     * vem travada.
     */
    @Transactional
    public void restart(Booking booking) {
        requireFailed(booking);
        Payment payment = paymentRepository.findByBookingId(booking.getId()).orElseThrow();
        payment.setRefundAttempts(0);
        payment.setNextRefundAt(clock.instant().plus(FIRST_ATTEMPT_GRACE));
        booking.setRefundStatus(RefundStatus.PENDING);
    }

    /** Como {@link #attemptOpened}, avisando o aluno se o valor for devolvido. */
    public void attemptRestarted(long bookingId) {
        claim(bookingId, payment -> payment.getRefundAttempts() == 0).ifPresent(attempt -> run(attempt, true));
    }

    /** O admin deu o reembolso FAILED por resolvido fora do provedor: guarda quem e quando. A reserva vem travada. */
    @Transactional
    public void resolveManually(Booking booking, User admin) {
        requireFailed(booking);
        booking.setRefundStatus(RefundStatus.RESOLVED_MANUALLY);
        booking.setRefundResolvedBy(admin);
        booking.setRefundResolvedAt(clock.instant());
    }

    private static void requireFailed(Booking booking) {
        if (booking.getRefundStatus() != RefundStatus.FAILED) {
            throw new BusinessRuleException("Só um reembolso que falhou pode ser reiniciado ou resolvido manualmente");
        }
    }

    /** Uma tentativa já contada no banco, com o que o provedor precisa para ela acontecer sem transação. */
    private record Attempt(long bookingId, Club club, String orderId, int number) {
    }

    /**
     * Conta a tentativa e já marca a próxima, com a reserva travada: ninguém mais tenta enquanto o provedor responde,
     * e se a API cair no meio o job repete, com a mesma chave de idempotência. Vazio se não há o que tentar.
     */
    private Optional<Attempt> claim(long bookingId, Predicate<Payment> due) {
        return QuarkusTransaction.requiringNew().call(() -> {
            Booking booking = bookingRepository.findById(bookingId, LockModeType.PESSIMISTIC_WRITE);
            if (booking.getRefundStatus() != RefundStatus.PENDING) {
                return Optional.empty();
            }
            return paymentRepository.findByBookingId(bookingId).filter(due).map(payment -> {
                payment.setRefundAttempts(payment.getRefundAttempts() + 1);
                payment.setNextRefundAt(clock.instant().plus(RETRY_INTERVAL));
                return new Attempt(bookingId, booking.loadClub(), payment.getProviderPaymentId(),
                        payment.getRefundAttempts());
            });
        });
    }

    private void run(Attempt attempt, boolean notify) {
        boolean refunded = refundAtProvider(attempt);
        QuarkusTransaction.requiringNew().run(() -> {
            Booking booking = bookingRepository.findById(attempt.bookingId(), LockModeType.PESSIMISTIC_WRITE);
            Payment payment = paymentRepository.findByBookingId(attempt.bookingId()).orElseThrow();
            if (refunded) {
                booking.setRefundStatus(RefundStatus.DONE);
                payment.setStatus(PaymentStatus.REFUNDED);
                payment.setNextRefundAt(null);
                if (notify) {
                    notifier.refundCompleted(booking);
                }
            } else if (attempt.number() >= MAX_ATTEMPTS && booking.getRefundStatus() == RefundStatus.PENDING) {
                booking.setRefundStatus(RefundStatus.FAILED);
                payment.setNextRefundAt(null);
            }
        });
    }

    private boolean refundAtProvider(Attempt attempt) {
        try {
            ClubCredentials credentials = gateway.refreshIfNeeded(attempt.club());
            gateway.refund(credentials, attempt.orderId(), "refund-" + attempt.bookingId());
            return true;
        } catch (RuntimeException e) {
            // Qualquer falha conta como tentativa, também a de configuração (ex.: token do clube que não decifra).
            LOG.warnf("Reembolso da reserva %d falhou (tentativa %d): %s", attempt.bookingId(), attempt.number(),
                    e.getMessage());
            return false;
        }
    }
}
