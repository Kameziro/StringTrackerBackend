package br.com.stringtracker.service;

import br.com.stringtracker.dto.BookingResponse;
import br.com.stringtracker.dto.CreateBookingRequest;
import br.com.stringtracker.model.ClubCoach;
import br.com.stringtracker.model.User;
import br.com.stringtracker.model.schedule.Booking;
import br.com.stringtracker.model.schedule.BookingStatus;
import br.com.stringtracker.model.schedule.LessonSlot;
import br.com.stringtracker.model.schedule.LessonSlotStatus;
import br.com.stringtracker.model.schedule.LessonType;
import br.com.stringtracker.model.schedule.Payment;
import br.com.stringtracker.model.schedule.PaymentMode;
import br.com.stringtracker.model.schedule.PaymentStatus;
import br.com.stringtracker.model.schedule.RefundStatus;
import br.com.stringtracker.repository.BookingRepository;
import br.com.stringtracker.repository.PaymentRepository;
import br.com.stringtracker.service.payment.PaymentGateway;
import br.com.stringtracker.service.payment.PaymentGateway.ClubCredentials;
import br.com.stringtracker.service.payment.PaymentGateway.PixCharge;
import br.com.stringtracker.service.payment.RefundService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.NotFoundException;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Reserva de aula paga com Pix. A vaga é segurada por 10 minutos pelo relógio da API; o horário é travado
 * (FOR UPDATE) durante o hold, e o índice único de vaga do banco (V13) continua sendo a garantia final.
 */
@ApplicationScoped
public class BookingService {

    public static final Duration HOLD = Duration.ofMinutes(10);
    public static final Duration BOOKING_CLOSES_BEFORE_START = Duration.ofHours(2);

    /** Espera entre consultas do Pix de uma reserva segurada, e até a primeira conferência depois de liberá-la. */
    private static final Duration HELD_CHECK_INTERVAL = Duration.ofMinutes(1);
    /** Espera entre conferências do Pix de uma reserva já encerrada. */
    private static final Duration CLOSED_CHECK_INTERVAL = Duration.ofMinutes(15);
    /** Prazo, depois do vencimento do Pix, para o provedor confirmar o estado final dele. */
    private static final Duration CHECK_LIMIT = Duration.ofDays(7);

    private static final Logger LOG = Logger.getLogger(BookingService.class);
    private static final String PROVIDER = "MERCADOPAGO";
    private static final String SEAT_TAKEN = "Esse horário acabou de ser reservado";

    @Inject
    CurrentUserService currentUserService;

    @Inject
    SeatService seatService;

    @Inject
    BookingRepository bookingRepository;

    @Inject
    PaymentRepository paymentRepository;

    @Inject
    PaymentGateway gateway;

    @Inject
    RefundService refundService;

    @Inject
    LessonNotifier notifier;

    @Inject
    Clock clock;

    /**
     * Segura uma vaga do horário e gera o Pix. Tudo acontece numa transação: se o provedor falhar, a vaga
     * segurada desaparece junto (BOOK-08); quem chega durante o hold espera e então recebe 409 (BOOK-05).
     */
    @Transactional
    public BookingResponse hold(CreateBookingRequest request) {
        User student = currentUserService.requireCurrentUser();
        LessonSlot slot = requireBookableSlot(request.slotId());
        ClubCoach link = LessonOffer.requireOffered(slot, request.type());
        long price = priceOf(link, request.type());
        PaymentGateway.ClubCredentials credentials = gateway.refreshIfNeeded(link.getClub());

        Instant now = clock.instant();
        Booking booking = Booking.create(slot, seatService.freeSeat(slot, SEAT_TAKEN), request.type(), price, PaymentMode.PIX,
                BookingStatus.HELD, student);
        booking.setStudentUser(student);
        booking.setHoldExpiresAt(now.plus(HOLD));
        if (request.type() == LessonType.DOUBLES) {
            booking.setPartnerName(request.partnerName());
        }
        seatService.persist(booking, SEAT_TAKEN);

        String reference = "booking-" + booking.getId();
        PixCharge charge = gateway.createPix(credentials, price,
                "Aula de padel com " + slot.getCoach().getUser().getName(), student.getEmail(), reference, HOLD,
                reference);
        Payment payment = Payment.create(booking, PROVIDER, price, booking.getHoldExpiresAt());
        payment.setProviderPaymentId(charge.providerOrderId());
        payment.setPixCopiaECola(charge.qrCode());
        payment.setPixQrCodeBase64(charge.qrCodeBase64());
        payment.setPixTicketUrl(charge.ticketUrl());
        payment.setNextCheckAt(now.plus(HELD_CHECK_INTERVAL));
        paymentRepository.persist(payment);

        return BookingResponse.from(booking, BookingResponse.Pix.of(payment));
    }

    /** Expira o hold vencido (BOOK-03). O relógio do hold é o da API. */
    @Transactional
    public void expireHold(long bookingId) {
        expireIfOverdue(bookingRepository.findById(bookingId, LockModeType.PESSIMISTIC_WRITE));
    }

    /**
     * O Pix é invalidado antes de a vaga ser liberada: se o provedor recusa porque ele já foi pago (webhook atrasado
     * ou perdido), a vaga ainda é do aluno e a aula é confirmada. Quem chama já travou a reserva e leu o estado
     * depois do lock.
     */
    private void expireIfOverdue(Booking booking) {
        if (!isHoldOverdue(booking)) {
            return;
        }
        paymentRepository.findByBookingId(booking.getId()).ifPresent(this::invalidatePix);
        if (booking.getStatus() == BookingStatus.HELD) {
            releaseHold(booking, BookingStatus.EXPIRED);
        }
    }

    private boolean isHoldOverdue(Booking booking) {
        return booking.getStatus() == BookingStatus.HELD && booking.getHoldExpiresAt().isBefore(clock.instant());
    }

    /**
     * Encerra um hold só no banco: a reserva vai para {@code finalStatus} (EXPIRED ou CANCELLED), o pagamento vira
     * EXPIRED e a vaga fica livre para outro aluno. O Pix fica marcado para conferência no provedor, que cancela o que
     * ainda pode ser pago e devolve o que já foi. Quem chama já travou a reserva.
     */
    public void releaseHold(Booking booking, BookingStatus finalStatus) {
        booking.setStatus(finalStatus);
        paymentRepository.findByBookingId(booking.getId()).ifPresent(payment -> {
            if (payment.getStatus() == PaymentStatus.PENDING) {
                payment.setStatus(PaymentStatus.EXPIRED);
                payment.setNextCheckAt(clock.instant().plus(HELD_CHECK_INTERVAL));
            }
        });
    }

    /** Invalida já o Pix de um hold encerrado; o que falhar fica para a conciliação. Quem chama já travou a reserva. */
    public void invalidateReleasedPix(Booking booking) {
        paymentRepository.findByBookingId(booking.getId())
                .filter(payment -> payment.getNextCheckAt() != null)
                .ifPresent(this::invalidatePix);
    }

    /**
     * Cancela o Pix no provedor. Se ele recusa, o Pix já não está em aberto: consulta o pedido e aplica o estado real.
     * Falha do provedor não lança: a conciliação confere o Pix depois.
     */
    private void invalidatePix(Payment payment) {
        try {
            cancelAtProvider(payment);
        } catch (PaymentProviderException refused) {
            remoteStatus(payment).ifPresent(remote -> applyPaymentStatus(payment, remote));
        } catch (RuntimeException e) {
            LOG.warnf("Pix da reserva %d não foi cancelado no provedor: %s", payment.getBooking().getId(),
                    e.getMessage());
        }
    }

    private void cancelAtProvider(Payment payment) {
        gateway.cancel(credentialsFor(payment), payment.getProviderPaymentId(),
                "cancel-" + payment.getBooking().getId());
    }

    /** Estado do pedido no provedor, ou vazio se não deu para consultar agora. */
    private Optional<PaymentStatus> remoteStatus(Payment payment) {
        try {
            return Optional.of(gateway.getOrder(credentialsFor(payment), payment.getProviderPaymentId()).status());
        } catch (RuntimeException e) {
            LOG.warnf("Pix da reserva %d não pôde ser consultado no provedor: %s", payment.getBooking().getId(),
                    e.getMessage());
            return Optional.empty();
        }
    }

    private ClubCredentials credentialsFor(Payment payment) {
        return gateway.refreshIfNeeded(payment.getBooking().getLessonSlot().getClubCoach().getClub());
    }

    /**
     * Confere no provedor um Pix sem estado final, para não depender só do webhook: pago com a vaga segurada confirma
     * a aula, pago depois de ela ser liberada é devolvido. O que segue em aberto é conferido de novo mais tarde.
     */
    @Transactional
    public void reconcile(long bookingId) {
        Booking booking = bookingRepository.findById(bookingId, LockModeType.PESSIMISTIC_WRITE);
        Payment payment = paymentRepository.findByBookingId(bookingId).orElseThrow();
        if (payment.getNextCheckAt() == null) {
            return;
        }
        Optional<PaymentStatus> remote = remoteStatus(payment);
        if (remote.isPresent() && remote.get() != PaymentStatus.PENDING) {
            applyPaymentStatus(payment, remote.get());
            return;
        }
        scheduleNextCheck(payment);
        if (remote.isPresent() && booking.getStatus() != BookingStatus.HELD) {
            invalidatePix(payment);
        }
    }

    private void scheduleNextCheck(Payment payment) {
        Instant now = clock.instant();
        if (payment.getBooking().getStatus() == BookingStatus.HELD) {
            payment.setNextCheckAt(now.plus(HELD_CHECK_INTERVAL));
        } else if (now.isBefore(payment.getExpiresAt().plus(CHECK_LIMIT))) {
            payment.setNextCheckAt(now.plus(CLOSED_CHECK_INTERVAL));
        } else {
            payment.setNextCheckAt(null);
            LOG.errorf("Pix da reserva %d (pedido %s) ficou sem estado final no provedor: confira no Mercado Pago se foi pago",
                    payment.getBooking().getId(), payment.getProviderPaymentId());
        }
    }

    /**
     * A reserva só é visível ao aluno que a fez; para os demais ela não existe. Enquanto está HELD, traz o Pix
     * guardado na criação, sem consultar o provedor. Um hold já vencido é expirado aqui mesmo, pelo caminho do job
     * (lock, cancelamento do Pix, pagamento): assim o status devolvido é o gravado, e um pagamento que chegue depois
     * é reembolsado em vez de confirmar uma reserva que o app já mostrou como expirada.
     */
    @Transactional
    public BookingResponse get(long bookingId) {
        User student = currentUserService.requireCurrentUser();
        Booking booking = bookingRepository.findByIdAndStudent(bookingId, student.getId())
                .orElseThrow(() -> new NotFoundException("Reserva não encontrada"));
        if (isHoldOverdue(booking)) {
            // Relê já travada: o webhook pode ter confirmado a reserva depois da leitura sem lock.
            bookingRepository.reloadForUpdate(booking);
            expireIfOverdue(booking);
        }
        return BookingResponse.from(booking, booking.getStatus() == BookingStatus.HELD ? heldPix(booking) : null);
    }

    private BookingResponse.Pix heldPix(Booking booking) {
        return paymentRepository.findByBookingId(booking.getId()).map(BookingResponse.Pix::of).orElse(null);
    }

    /**
     * Aplica à reserva o estado do pagamento lido no provedor. Quem chama já travou a reserva
     * e passa um pagamento carregado depois do lock. Repetir o mesmo estado não muda nada.
     */
    public void applyPaymentStatus(Payment payment, PaymentStatus remote) {
        if (remote != PaymentStatus.PENDING) {
            payment.setNextCheckAt(null);
        }
        switch (remote) {
            case APPROVED -> approve(payment);
            case EXPIRED -> expireUnpaid(payment);
            case REFUNDED -> markRefunded(payment);
            case PENDING -> {
            }
        }
    }

    // Pago a tempo: confirma. Pago depois que o horário foi liberado (BOOK-04): reembolso integral.
    private void approve(Payment payment) {
        if (payment.getStatus() == PaymentStatus.APPROVED || payment.getStatus() == PaymentStatus.REFUNDED) {
            return;
        }
        Booking booking = payment.getBooking();
        payment.setStatus(PaymentStatus.APPROVED);
        if (booking.getStatus() == BookingStatus.HELD) {
            booking.setStatus(BookingStatus.CONFIRMED);
            notifier.bookingConfirmed(booking);
            notifier.coachNewBooking(booking);
        } else {
            refundService.requestRefund(booking);
            notifier.latePaymentRefunded(booking);
        }
    }

    private void expireUnpaid(Payment payment) {
        if (payment.getStatus() != PaymentStatus.PENDING) {
            return;
        }
        payment.setStatus(PaymentStatus.EXPIRED);
        if (payment.getBooking().getStatus() == BookingStatus.HELD) {
            payment.getBooking().setStatus(BookingStatus.EXPIRED);
        }
    }

    private void markRefunded(Payment payment) {
        if (payment.getStatus() == PaymentStatus.REFUNDED) {
            return;
        }
        Booking booking = payment.getBooking();
        payment.setStatus(PaymentStatus.REFUNDED);
        payment.setNextRefundAt(null);
        booking.setRefundStatus(RefundStatus.DONE);
        if (booking.getRefundAmountCents() == null) {
            booking.setRefundAmountCents(payment.getAmountCents());
        }
    }

    private LessonSlot requireBookableSlot(long slotId) {
        LessonSlot slot = seatService.lockSlot(slotId);
        if (slot.getStatus() == LessonSlotStatus.BLOCKED) {
            throw new SlotConflictException("Esse horário não está mais disponível");
        }
        if (slot.getStartsAt().isBefore(clock.instant().plus(BOOKING_CLOSES_BEFORE_START))) {
            throw new BusinessRuleException("Reservas fecham 2h antes da aula");
        }
        return slot;
    }

    private static long priceOf(ClubCoach link, LessonType type) {
        Long price = link.priceOf(type);
        if (price == null) {
            throw new BusinessRuleException("O professor não tem preço definido para esse tipo de aula");
        }
        return price;
    }
}
