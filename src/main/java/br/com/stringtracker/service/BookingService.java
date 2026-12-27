package br.com.stringtracker.service;

import br.com.stringtracker.dto.BookingResponse;
import br.com.stringtracker.dto.CreateBookingRequest;
import br.com.stringtracker.model.Club;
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
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.ws.rs.NotFoundException;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Reserva de aula paga com Pix. A vaga é segurada por 10 minutos pelo relógio da API; o horário é travado
 * (FOR UPDATE) enquanto a vaga é escolhida, e o índice único de vaga do banco (V13) continua sendo a garantia final.
 * O provedor é sempre chamado sem transação aberta: o estado é lido antes e conferido de novo, travado, depois.
 */
@ApplicationScoped
public class BookingService {

    public static final Duration HOLD = Duration.ofMinutes(10);
    public static final Duration BOOKING_CLOSES_BEFORE_START = Duration.ofHours(2);

    /** Reservas que um aluno pode ter ao mesmo tempo aguardando o Pix. */
    public static final int MAX_OPEN_HOLDS = 2;
    /** Reservas deixadas vencer sem pagamento em {@link #UNPAID_WINDOW} a partir das quais o aluno tem de esperar. */
    public static final int MAX_UNPAID_HOLDS = 3;
    public static final Duration UNPAID_WINDOW = Duration.ofHours(24);

    /** Espera entre consultas do Pix de uma reserva segurada, e até a primeira conferência depois de liberá-la. */
    private static final Duration HELD_CHECK_INTERVAL = Duration.ofMinutes(1);
    /** Espera entre conferências do Pix de uma reserva já encerrada. */
    private static final Duration CLOSED_CHECK_INTERVAL = Duration.ofMinutes(15);
    /** Prazo, depois do vencimento do Pix, para o provedor confirmar o estado final dele. */
    private static final Duration CHECK_LIMIT = Duration.ofDays(7);

    private static final Logger LOG = Logger.getLogger(BookingService.class);
    private static final String PROVIDER = "MERCADOPAGO";
    private static final String SEAT_TAKEN = "Esse horário acabou de ser reservado";
    private static final String SLOT_UNAVAILABLE = "Esse horário não está mais disponível";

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

    /** O que o provedor precisa saber do Pix de uma reserva, lido do banco para a chamada acontecer sem transação. */
    private record PixRef(long bookingId, Club club, String orderId, long amountCents, String description,
                          String payerEmail) {

        PixRef withOrder(String newOrderId) {
            return new PixRef(bookingId, club, newOrderId, amountCents, description, payerEmail);
        }
    }

    /**
     * Segura uma vaga do horário e gera o Pix, em três passos: grava a reserva e a cobrança, chama o provedor sem
     * transação nem lock, e grava o Pix. Se o provedor falhar, a vaga é liberada na hora (BOOK-08). A cobrança já nasce
     * marcada para conferência: se a API cair no meio, a conciliação descobre o pedido e o encerra.
     */
    public BookingResponse hold(CreateBookingRequest request) {
        PixRef pix = QuarkusTransaction.requiringNew().call(() -> openHold(request));
        PixCharge charge = chargeOrRelease(pix);
        Optional<BookingResponse> held = QuarkusTransaction.requiringNew().call(() -> savePix(pix.bookingId(), charge));
        return held.orElseThrow(() -> {
            invalidateReleasedPix(pix.bookingId());
            return charge.qrCode() == null
                    ? new PaymentProviderException("O Mercado Pago não devolveu o QR Code do Pix", null)
                    : new SlotConflictException(SLOT_UNAVAILABLE);
        });
    }

    // Ordem dos locks: aluno, horário, reserva. Quem mexe na agenda trava professor, horários e reservas.
    private PixRef openHold(CreateBookingRequest request) {
        User student = currentUserService.requireCurrentUser();
        requireFewUnpaidHolds(student);
        LessonSlot slot = requireBookableSlot(request.slotId());
        ClubCoach link = LessonOffer.requireOffered(slot, request.type());
        long price = priceOf(link, request.type());
        gateway.requireConnected(link.getClub());

        Instant now = clock.instant();
        Booking booking = Booking.create(slot, seatService.freeSeat(slot, SEAT_TAKEN), request.type(), price, PaymentMode.PIX,
                BookingStatus.HELD, student);
        booking.setStudentUser(student);
        booking.setHoldExpiresAt(now.plus(HOLD));
        if (request.type() == LessonType.DOUBLES) {
            booking.setPartnerName(request.partnerName());
        }
        seatService.persist(booking, SEAT_TAKEN);
        Payment payment = Payment.create(booking, PROVIDER, price, booking.getHoldExpiresAt());
        payment.setNextCheckAt(now.plus(HELD_CHECK_INTERVAL));
        paymentRepository.persist(payment);
        return pixRef(booking);
    }

    /** Limita as vagas que um aluno segura sem pagar. A linha dele fica travada: pedidos simultâneos contam em fila. */
    private void requireFewUnpaidHolds(User student) {
        bookingRepository.lockStudent(student);
        Instant now = clock.instant();
        if (bookingRepository.countOpenHolds(student.getId(), now) >= MAX_OPEN_HOLDS) {
            throw new BusinessRuleException(
                    "Você já tem %d reservas aguardando pagamento. Pague uma delas ou espere o prazo do Pix acabar"
                            .formatted(MAX_OPEN_HOLDS));
        }
        if (bookingRepository.countUnpaidHolds(student.getId(), now.minus(UNPAID_WINDOW), now) >= MAX_UNPAID_HOLDS) {
            throw new BusinessRuleException(
                    "Você deixou %d reservas sem pagamento nas últimas %d horas. Tente de novo mais tarde"
                            .formatted(MAX_UNPAID_HOLDS, UNPAID_WINDOW.toHours()));
        }
    }

    private PixCharge chargeOrRelease(PixRef pix) {
        boolean mayExist = false;
        try {
            ClubCredentials credentials = gateway.refreshIfNeeded(pix.club());
            // Sem resposta, o provedor pode ter criado o pedido; numa recusa, ele não existe.
            mayExist = true;
            return createPix(credentials, pix);
        } catch (PaymentProviderException refused) {
            releaseFailedHold(pix.bookingId(), false);
            throw refused;
        } catch (RuntimeException e) {
            releaseFailedHold(pix.bookingId(), mayExist);
            throw e;
        }
    }

    /** A chave de idempotência é sempre a mesma: repetir a criação devolve o pedido original, não cria outro. */
    private PixCharge createPix(ClubCredentials credentials, PixRef pix) {
        String reference = "booking-" + pix.bookingId();
        return gateway.createPix(credentials, pix.amountCents(), pix.description(), pix.payerEmail(), reference, HOLD,
                reference);
    }

    /** Libera a vaga de um hold cujo Pix falhou. Se nem isso der certo, a expiração do hold e a conciliação resolvem. */
    private void releaseFailedHold(long bookingId, boolean orderMayExist) {
        try {
            QuarkusTransaction.requiringNew().run(() -> {
                Booking booking = lock(bookingId);
                if (booking.getStatus() == BookingStatus.HELD) {
                    releaseHold(booking, BookingStatus.EXPIRED);
                }
                if (!orderMayExist) {
                    paymentRepository.findByBookingId(bookingId).orElseThrow().setNextCheckAt(null);
                }
            });
        } catch (RuntimeException e) {
            LOG.errorf(e, "A vaga da reserva %d, sem Pix, não foi liberada agora", bookingId);
        }
    }

    /** Guarda o Pix criado; vazio se ele veio sem QR Code ou se a reserva deixou de valer durante a chamada. */
    private Optional<BookingResponse> savePix(long bookingId, PixCharge charge) {
        Booking booking = lock(bookingId);
        Payment payment = paymentRepository.findByBookingId(bookingId).orElseThrow();
        payment.setProviderPaymentId(charge.providerOrderId());
        if (booking.getStatus() == BookingStatus.HELD && (charge.qrCode() == null || isHoldOverdue(booking)
                || booking.getLessonSlot().getStatus() != LessonSlotStatus.OPEN)) {
            releaseHold(booking, BookingStatus.EXPIRED);
        }
        if (booking.getStatus() != BookingStatus.HELD) {
            return Optional.empty();
        }
        payment.setPixCopiaECola(charge.qrCode());
        payment.setPixQrCodeBase64(charge.qrCodeBase64());
        payment.setPixTicketUrl(charge.ticketUrl());
        return Optional.of(BookingResponse.from(booking, BookingResponse.Pix.of(payment)));
    }

    private Booking lock(long bookingId) {
        return bookingRepository.findById(bookingId, LockModeType.PESSIMISTIC_WRITE);
    }

    private PixRef pixRef(Booking booking) {
        String orderId = paymentRepository.findByBookingId(booking.getId()).map(Payment::getProviderPaymentId).orElse(null);
        return new PixRef(booking.getId(), booking.loadClub(), orderId, booking.getPriceCents(),
                "Aula de padel com " + booking.getLessonSlot().getCoach().getUser().getName(),
                booking.getStudentUser() == null ? null : booking.getStudentUser().getEmail());
    }

    /**
     * Expira o hold vencido (BOOK-03). O relógio do hold é o da API. O Pix é invalidado antes de a vaga ser liberada:
     * se o provedor recusa porque ele já foi pago (webhook atrasado ou perdido), a vaga ainda é do aluno e a aula é
     * confirmada. A chamada ao provedor é feita sem transação, e o estado é relido com a reserva travada.
     */
    public void expireHold(long bookingId) {
        Optional<PixRef> overdue = QuarkusTransaction.requiringNew().call(() ->
                Optional.of(bookingRepository.findById(bookingId)).filter(this::isHoldOverdue).map(this::pixRef));
        if (overdue.isEmpty()) {
            return;
        }
        applyRemote(bookingId, invalidatePix(overdue.get()), booking -> {
            if (isHoldOverdue(booking)) {
                releaseHold(booking, BookingStatus.EXPIRED);
            }
        });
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

    /** Invalida já o Pix de um hold encerrado; o que falhar fica para a conciliação. Chame sem transação aberta. */
    public void invalidateReleasedPix(long bookingId) {
        Optional<PixRef> released = QuarkusTransaction.requiringNew().call(() ->
                paymentRepository.findByBookingId(bookingId)
                        .filter(payment -> payment.getNextCheckAt() != null)
                        .map(payment -> pixRef(payment.getBooking())));
        released.ifPresent(pix -> applyRemote(bookingId, invalidatePix(pix), booking -> {
        }));
    }

    /**
     * Cancela o Pix no provedor. Se ele recusa, o Pix já não está em aberto: consulta o pedido e devolve o estado real.
     * Falha do provedor não lança: a conciliação confere o Pix depois.
     */
    private Optional<PaymentStatus> invalidatePix(PixRef pix) {
        if (pix.orderId() == null) {
            return Optional.empty();
        }
        try {
            gateway.cancel(gateway.refreshIfNeeded(pix.club()), pix.orderId(), "cancel-" + pix.bookingId());
        } catch (PaymentProviderException refused) {
            return remoteStatus(pix);
        } catch (RuntimeException e) {
            LOG.warnf("Pix da reserva %d não foi cancelado no provedor: %s", pix.bookingId(), e.getMessage());
        }
        return Optional.empty();
    }

    /** Estado do pedido no provedor, ou vazio se não deu para consultar agora. */
    private Optional<PaymentStatus> remoteStatus(PixRef pix) {
        try {
            return Optional.of(gateway.getOrder(gateway.refreshIfNeeded(pix.club()), pix.orderId()).status());
        } catch (RuntimeException e) {
            LOG.warnf("Pix da reserva %d não pôde ser consultado no provedor: %s", pix.bookingId(), e.getMessage());
            return Optional.empty();
        }
    }

    /** Aplica o estado lido no provedor, se houver, e depois {@code then}, com a reserva travada e relida. */
    private void applyRemote(long bookingId, Optional<PaymentStatus> remote, Consumer<Booking> then) {
        boolean paidLate = QuarkusTransaction.requiringNew().call(() -> {
            Booking booking = lock(bookingId);
            boolean late = remote.isPresent() && applyPaymentStatus(
                    paymentRepository.findByBookingId(bookingId).orElseThrow(), remote.get());
            then.accept(booking);
            return late;
        });
        if (paidLate) {
            refundLatePayment(bookingId);
        }
    }

    /**
     * Confere no provedor um Pix sem estado final, para não depender só do webhook: pago com a vaga segurada confirma
     * a aula, pago depois de ela ser liberada é devolvido. O que segue em aberto é conferido de novo mais tarde.
     */
    public void reconcile(long bookingId) {
        Optional<PixRef> pending = QuarkusTransaction.requiringNew().call(() -> pixToCheck(bookingId));
        if (pending.isEmpty()) {
            return;
        }
        Optional<PixRef> pix = pending.get().orderId() == null ? recoverOrder(pending.get()) : pending;
        Optional<PaymentStatus> remote = pix.flatMap(this::remoteStatus);
        if (remote.isPresent() && remote.get() != PaymentStatus.PENDING) {
            applyRemote(bookingId, remote, booking -> {
            });
            return;
        }
        boolean released = QuarkusTransaction.requiringNew().call(() -> {
            Booking booking = lock(bookingId);
            Payment payment = paymentRepository.findByBookingId(bookingId).orElseThrow();
            if (payment.getNextCheckAt() == null) {
                return false;
            }
            scheduleNextCheck(payment);
            return booking.getStatus() != BookingStatus.HELD;
        });
        if (remote.isPresent() && released) {
            applyRemote(bookingId, invalidatePix(pix.get()), booking -> {
            });
        }
    }

    /** Vazio se o Pix já tem estado final. Uma reserva ainda sem pedido foi interrompida: o aluno nunca viu o Pix dela. */
    private Optional<PixRef> pixToCheck(long bookingId) {
        Booking booking = lock(bookingId);
        Payment payment = paymentRepository.findByBookingId(bookingId).orElseThrow();
        if (payment.getNextCheckAt() == null) {
            return Optional.empty();
        }
        if (payment.getProviderPaymentId() == null && booking.getStatus() == BookingStatus.HELD) {
            releaseHold(booking, BookingStatus.EXPIRED);
        }
        return Optional.of(pixRef(booking));
    }

    /**
     * Descobre o pedido de uma cobrança cuja criação ficou sem resposta, repetindo-a com a mesma chave. Se o provedor
     * não a tinha recebido, um pedido novo nasce aqui e é cancelado em seguida, como todo Pix de vaga liberada.
     */
    private Optional<PixRef> recoverOrder(PixRef pix) {
        try {
            String orderId = createPix(gateway.refreshIfNeeded(pix.club()), pix).providerOrderId();
            QuarkusTransaction.requiringNew().run(() -> {
                lock(pix.bookingId());
                paymentRepository.findByBookingId(pix.bookingId()).orElseThrow().setProviderPaymentId(orderId);
            });
            return Optional.of(pix.withOrder(orderId));
        } catch (RuntimeException e) {
            LOG.warnf("Pedido do Pix da reserva %d não pôde ser recuperado: %s", pix.bookingId(), e.getMessage());
            return Optional.empty();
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
     * (cancelamento do Pix, lock, pagamento): assim o status devolvido é o gravado, e um pagamento que chegue depois
     * é reembolsado em vez de confirmar uma reserva que o app já mostrou como expirada.
     */
    public BookingResponse get(long bookingId) {
        Optional<BookingResponse> current = QuarkusTransaction.requiringNew().call(() -> {
            Booking booking = requireOwnBooking(bookingId);
            return isHoldOverdue(booking) ? Optional.empty() : Optional.of(responseOf(booking));
        });
        return current.orElseGet(() -> {
            expireHold(bookingId);
            return QuarkusTransaction.requiringNew().call(() -> responseOf(requireOwnBooking(bookingId)));
        });
    }

    private Booking requireOwnBooking(long bookingId) {
        return bookingRepository.findByIdAndStudent(bookingId, currentUserService.requireCurrentUser().getId())
                .orElseThrow(() -> new NotFoundException("Reserva não encontrada"));
    }

    private BookingResponse responseOf(Booking booking) {
        return BookingResponse.from(booking, booking.getStatus() == BookingStatus.HELD ? heldPix(booking) : null);
    }

    private BookingResponse.Pix heldPix(Booking booking) {
        return paymentRepository.findByBookingId(booking.getId()).map(BookingResponse.Pix::of).orElse(null);
    }

    /**
     * Aplica à reserva o estado do pagamento lido no provedor. Quem chama já travou a reserva
     * e passa um pagamento carregado depois do lock. Repetir o mesmo estado não muda nada.
     * Devolve se o pagamento chegou tarde: nesse caso, depois do commit, chame {@link #refundLatePayment}.
     */
    public boolean applyPaymentStatus(Payment payment, PaymentStatus remote) {
        if (remote != PaymentStatus.PENDING) {
            payment.setNextCheckAt(null);
        }
        switch (remote) {
            case APPROVED -> {
                return approve(payment);
            }
            case EXPIRED -> expireUnpaid(payment);
            case REFUNDED -> markRefunded(payment);
            case PENDING -> {
            }
        }
        return false;
    }

    /** Devolve já o pagamento que chegou tarde e avisa o aluno; o que o provedor não aceitar fica para o job. */
    public void refundLatePayment(long bookingId) {
        refundService.attemptOpened(bookingId);
        QuarkusTransaction.requiringNew().run(() ->
                notifier.latePaymentRefunded(bookingRepository.findById(bookingId)));
    }

    // Pago a tempo: confirma. Pago depois que o horário foi liberado (BOOK-04): abre o reembolso integral.
    private boolean approve(Payment payment) {
        if (payment.getStatus() == PaymentStatus.APPROVED || payment.getStatus() == PaymentStatus.REFUNDED) {
            return false;
        }
        Booking booking = payment.getBooking();
        payment.setStatus(PaymentStatus.APPROVED);
        if (booking.getStatus() == BookingStatus.HELD) {
            booking.setStatus(BookingStatus.CONFIRMED);
            notifier.bookingConfirmed(booking);
            notifier.coachNewBooking(booking);
            return false;
        }
        refundService.openRefund(booking);
        return true;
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
            throw new SlotConflictException(SLOT_UNAVAILABLE);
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
