package br.com.stringtracker.resource;

import br.com.stringtracker.client.MercadoPagoClient;
import br.com.stringtracker.client.MercadoPagoClient.Order;
import br.com.stringtracker.client.MercadoPagoClient.OrderPayment;
import br.com.stringtracker.client.MercadoPagoClient.OrderPaymentMethod;
import br.com.stringtracker.client.MercadoPagoClient.OrderTransactions;
import br.com.stringtracker.client.MercadoPagoOAuthClient;
import br.com.stringtracker.client.MercadoPagoOAuthClient.TokenResponse;
import br.com.stringtracker.model.Club;
import br.com.stringtracker.model.ClubCoach;
import br.com.stringtracker.model.schedule.Booking;
import br.com.stringtracker.model.schedule.BookingStatus;
import br.com.stringtracker.model.schedule.LessonSlot;
import br.com.stringtracker.model.schedule.Payment;
import br.com.stringtracker.model.schedule.PaymentStatus;
import br.com.stringtracker.model.schedule.RefundStatus;
import br.com.stringtracker.repository.BookingRepository;
import br.com.stringtracker.repository.ClubCoachRepository;
import br.com.stringtracker.repository.ClubRepository;
import br.com.stringtracker.repository.LessonSlotRepository;
import br.com.stringtracker.repository.PaymentRepository;
import br.com.stringtracker.service.BookingService;
import br.com.stringtracker.service.ClockProducer;
import br.com.stringtracker.service.job.HoldExpiryJob;
import br.com.stringtracker.service.job.PaymentReconciliationJob;
import br.com.stringtracker.service.job.RefundRetryJob;
import br.com.stringtracker.service.payment.PaymentWebhookService;
import br.com.stringtracker.support.ScheduleFixtures;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * O caminho do Pix entre o banco e o provedor: nenhuma chamada com transação aberta, o que acontece quando ela falha no
 * meio e quantas reservas um aluno segura sem pagar.
 */
@QuarkusTest
class LessonBookingPaymentFlowTest {

    private static final String STUDENT = "kc-flow-student";
    private static final String ADMIN = "kc-flow-admin";
    private static final Instant NOW = Instant.parse("2026-10-05T12:00:00Z");
    private static final String TOKEN = "Bearer club-access-token";

    @InjectMock
    @RestClient
    MercadoPagoClient mercadoPago;

    @InjectMock
    @RestClient
    MercadoPagoOAuthClient oauth;

    @Inject
    ScheduleFixtures fixtures;

    @Inject
    BookingRepository bookingRepository;

    @Inject
    PaymentRepository paymentRepository;

    @Inject
    LessonSlotRepository lessonSlotRepository;

    @Inject
    ClubRepository clubRepository;

    @Inject
    ClubCoachRepository clubCoachRepository;

    @Inject
    HoldExpiryJob holdExpiry;

    @Inject
    PaymentReconciliationJob reconciliation;

    @Inject
    RefundRetryJob refundRetry;

    @Inject
    PaymentWebhookService webhook;

    /** Chamadas ao provedor feitas com uma transação aberta. */
    private final ConcurrentLinkedQueue<String> insideTransaction = new ConcurrentLinkedQueue<>();
    private String remoteStatus;
    private long clubId;
    private long linkId;
    private int slots;

    @BeforeEach
    void seed() {
        clockAt(NOW);
        slots = 0;
        remoteStatus = "action_required";
        doAnswer(outside(() -> order("ORD-" + UUID.randomUUID()))).when(mercadoPago).createOrder(any(), any(), any());
        doAnswer(outside(() -> order("ORD"))).when(mercadoPago).getOrder(any(), any());
        doAnswer(outside(() -> order("ORD"))).when(mercadoPago).cancel(any(), any(), any());
        doAnswer(outside(() -> order("ORD"))).when(mercadoPago).refund(any(), any(), any());
        QuarkusTransaction.requiringNew().run(() -> {
            // Conferências, prazos e reembolsos deixados por outros testes não entram na conta.
            paymentRepository.update("nextCheckAt = null, nextRefundAt = null where 1 = 1");
            bookingRepository.update("holdExpiresAt = null, status = ?1 where status = ?2", BookingStatus.CANCELLED,
                    BookingStatus.HELD);
            fixtures.forgetHolds(fixtures.user(STUDENT));
            Club club = fixtures.connectPayments(fixtures.club("Fluxo Clube"), NOW.plus(Duration.ofDays(30)));
            fixtures.admin(club, fixtures.user(ADMIN));
            fixtures.admin(club, fixtures.user(STUDENT));
            clubId = club.getId();
            linkId = fixtures.link(club, fixtures.coach(), 9000L, null).getId();
        });
    }

    @AfterEach
    void noProviderCallHappensInsideATransaction() {
        assertEquals(List.of(), List.copyOf(insideTransaction));
    }

    private <T> Answer<T> outside(Supplier<T> result) {
        return call -> {
            if (QuarkusTransaction.isActive()) {
                insideTransaction.add(call.getMethod().getName());
            }
            return result.get();
        };
    }

    private Order order(String id) {
        return new Order(id, remoteStatus, "processed".equals(remoteStatus) ? "accredited" : null,
                new OrderTransactions(List.of(new OrderPayment("PAY", remoteStatus,
                        new OrderPaymentMethod("copia-e-cola", "qr", "https://mp/ticket")))));
    }

    private static void clockAt(Instant instant) {
        QuarkusMock.installMockForType(Clock.fixed(instant, ClockProducer.ZONE), Clock.class);
    }

    private long newSlot() {
        return QuarkusTransaction.requiringNew().call(() -> fixtures.slot(clubCoachRepository.findById(linkId),
                NOW.plus(Duration.ofDays(3)).plus(Duration.ofHours(slots++))).getId());
    }

    private static ValidatableResponse hold(long slotId) {
        return given().contentType(ContentType.JSON).body("{\"slotId\":%d,\"type\":\"SINGLES\"}".formatted(slotId))
                .when().post("/api/lessons/bookings").then();
    }

    private static long held(long slotId) {
        return hold(slotId).statusCode(201).extract().jsonPath().getLong("bookingId");
    }

    private <T> T booking(long id, Function<Booking, T> read) {
        return QuarkusTransaction.requiringNew().call(() -> read.apply(bookingRepository.findById(id)));
    }

    private Payment payment(long bookingId) {
        return QuarkusTransaction.requiringNew().call(() -> paymentRepository.findByBookingId(bookingId).orElseThrow());
    }

    private long onlyBookingOf(long slotId) {
        return QuarkusTransaction.requiringNew().call(() ->
                bookingRepository.find("lessonSlot.id", slotId).singleResult().getId());
    }

    // --- provedor fora da transação ---

    @Test
    @TestSecurity(user = STUDENT)
    @JwtSecurity(claims = {@Claim(key = "sub", value = STUDENT)})
    void holdPaymentAndCancellation_callTheProviderWithNoTransactionOpen() {
        long bookingId = held(newSlot());
        String orderId = payment(bookingId).getProviderPaymentId();
        remoteStatus = "processed";
        webhook.handle("mp-" + UUID.randomUUID(), orderId);
        assertEquals(BookingStatus.CONFIRMED, booking(bookingId, Booking::getStatus));

        given().when().post("/api/lessons/bookings/" + bookingId + "/cancel")
                .then().statusCode(200).body("refundStatus", equalTo("DONE"));

        verify(mercadoPago).refund(TOKEN, "refund-" + bookingId, orderId);
    }

    @Test
    @TestSecurity(user = STUDENT)
    @JwtSecurity(claims = {@Claim(key = "sub", value = STUDENT)})
    void expiryReconciliationAndLateRefund_callTheProviderWithNoTransactionOpen() {
        long bookingId = held(newSlot());
        String orderId = payment(bookingId).getProviderPaymentId();
        clockAt(NOW.plus(Duration.ofMinutes(11)));
        holdExpiry.expireDue();
        verify(mercadoPago).cancel(TOKEN, "cancel-" + bookingId, orderId);
        assertEquals(BookingStatus.EXPIRED, booking(bookingId, Booking::getStatus));

        // O Pix aparece pago depois do vencimento, e o primeiro reembolso falha.
        remoteStatus = "processed";
        doAnswer(outside(() -> {
            throw new ProcessingException("timeout");
        })).when(mercadoPago).refund(any(), any(), any());
        clockAt(NOW.plus(Duration.ofMinutes(13)));
        reconciliation.reconcileDue();
        assertEquals(RefundStatus.PENDING, booking(bookingId, Booking::getRefundStatus));

        doAnswer(outside(() -> order("ORD"))).when(mercadoPago).refund(any(), any(), any());
        refundRetry.retryDue();
        verify(mercadoPago, times(1)).refund(any(), any(), any());
        clockAt(NOW.plus(Duration.ofMinutes(28)));
        refundRetry.retryDue();

        verify(mercadoPago, times(2)).refund(TOKEN, "refund-" + bookingId, orderId);
        assertEquals(RefundStatus.DONE, booking(bookingId, Booking::getRefundStatus));
        assertEquals(PaymentStatus.REFUNDED, payment(bookingId).getStatus());
    }

    @Test
    @TestSecurity(user = STUDENT)
    @JwtSecurity(claims = {@Claim(key = "sub", value = STUDENT)})
    void restartingARefund_callsTheProviderWithNoTransactionOpen() {
        long bookingId = QuarkusTransaction.requiringNew().call(() -> {
            Booking failed = fixtures.pixBooking(fixtures.slot(clubCoachRepository.findById(linkId),
                            NOW.plus(Duration.ofDays(5))), fixtures.user(STUDENT), BookingStatus.CANCELLED,
                    PaymentStatus.APPROVED, "ORD-" + UUID.randomUUID());
            failed.setRefundStatus(RefundStatus.FAILED);
            failed.setRefundAmountCents(9000L);
            return failed.getId();
        });

        given().when().post("/api/admin/clubs/" + clubId + "/bookings/" + bookingId + "/refund/retry")
                .then().statusCode(200).body("refundStatus", equalTo("DONE"));
    }

    @Test
    @TestSecurity(user = STUDENT)
    @JwtSecurity(claims = {@Claim(key = "sub", value = STUDENT)})
    void simultaneousHoldsWithAnExpiringToken_renewItOnce_withNoTransactionOpen() throws Exception {
        QuarkusTransaction.requiringNew().run(() ->
                clubRepository.findById(clubId).setMpTokenExpiresAt(NOW.plusSeconds(60)));
        doAnswer(outside(() -> {
            pause(300);
            return new TokenResponse("renewed", "refresh-renewed", 15_552_000L, 123L);
        })).when(oauth).refreshToken(any(), any(), any(), any());

        assertEquals(List.of(201, 201), inParallel(List.of(newSlot(), newSlot())));

        verify(oauth, times(1)).refreshToken(any(), any(), any(), any());
        verify(mercadoPago, times(2)).createOrder(eq("Bearer renewed"), anyString(), any());
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Pede os horários todos ao mesmo tempo e devolve os status, em ordem crescente. */
    private static List<Integer> inParallel(List<Long> slotIds) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(slotIds.size());
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (long slotId : slotIds) {
                results.add(pool.submit(() -> {
                    go.await();
                    return hold(slotId).extract().statusCode();
                }));
            }
            go.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : results) {
                statuses.add(result.get());
            }
            return statuses.stream().sorted().toList();
        } finally {
            pool.shutdownNow();
        }
    }

    // --- falhas no meio do caminho ---

    @Test
    @TestSecurity(user = STUDENT)
    @JwtSecurity(claims = {@Claim(key = "sub", value = STUDENT)})
    void providerThatTookTheOrderButDidNotAnswer_isFoundAgainWithTheSameKey_andAPaidPixIsRefunded() {
        doAnswer(outside(() -> {
            throw new ProcessingException("timeout");
        })).when(mercadoPago).createOrder(any(), any(), any());
        long slotId = newSlot();
        hold(slotId).statusCode(503);
        long bookingId = onlyBookingOf(slotId);
        assertEquals(BookingStatus.EXPIRED, booking(bookingId, Booking::getStatus));

        doAnswer(outside(() -> order("ORD-LOST-" + bookingId))).when(mercadoPago).createOrder(any(), any(), any());
        remoteStatus = "processed";
        clockAt(NOW.plus(Duration.ofMinutes(1)));
        reconciliation.reconcileDue();

        verify(mercadoPago, times(2)).createOrder(any(), eq("booking-" + bookingId), any());
        verify(mercadoPago).refund(TOKEN, "refund-" + bookingId, "ORD-LOST-" + bookingId);
        assertEquals(RefundStatus.DONE, booking(bookingId, Booking::getRefundStatus));
        assertNull(payment(bookingId).getNextCheckAt());
    }

    @Test
    @TestSecurity(user = STUDENT)
    @JwtSecurity(claims = {@Claim(key = "sub", value = STUDENT)})
    void lostOrderStillUnpaid_isCancelledAtTheProvider_andTheStudentNeverSeesItsPix() {
        doAnswer(outside(() -> {
            throw new ProcessingException("timeout");
        })).when(mercadoPago).createOrder(any(), any(), any());
        long slotId = newSlot();
        hold(slotId).statusCode(503);
        long bookingId = onlyBookingOf(slotId);

        // Ainda fora do ar na primeira conferência: tenta de novo depois.
        clockAt(NOW.plus(Duration.ofMinutes(1)));
        reconciliation.reconcileDue();
        assertEquals(NOW.plus(Duration.ofMinutes(16)), payment(bookingId).getNextCheckAt());

        doAnswer(outside(() -> order("ORD-LOST-" + bookingId))).when(mercadoPago).createOrder(any(), any(), any());
        clockAt(NOW.plus(Duration.ofMinutes(16)));
        reconciliation.reconcileDue();

        verify(mercadoPago).cancel(TOKEN, "cancel-" + bookingId, "ORD-LOST-" + bookingId);
        assertNull(payment(bookingId).getPixCopiaECola());
        assertEquals(BookingStatus.EXPIRED, booking(bookingId, Booking::getStatus));
    }

    @Test
    @TestSecurity(user = STUDENT)
    @JwtSecurity(claims = {@Claim(key = "sub", value = STUDENT)})
    void orderTheProviderRefused_freesTheSlotAndIsNotCheckedAgain() {
        doAnswer(outside(() -> {
            throw new WebApplicationException(400);
        })).when(mercadoPago).createOrder(any(), any(), any());
        long slotId = newSlot();

        hold(slotId).statusCode(502);

        long bookingId = onlyBookingOf(slotId);
        assertEquals(BookingStatus.EXPIRED, booking(bookingId, Booking::getStatus));
        assertNull(payment(bookingId).getNextCheckAt());
    }

    @Test
    @TestSecurity(user = STUDENT)
    @JwtSecurity(claims = {@Claim(key = "sub", value = STUDENT)})
    void orderCreatedWithoutAQrCode_freesTheSlotAndIsCancelledAtTheProvider() {
        String orderId = "ORD-NOQR-" + UUID.randomUUID();
        doAnswer(outside(() -> new Order(orderId, "action_required", null, null)))
                .when(mercadoPago).createOrder(any(), any(), any());
        long slotId = newSlot();

        hold(slotId).statusCode(502).body(equalTo("O Mercado Pago não devolveu o QR Code do Pix"));

        long bookingId = onlyBookingOf(slotId);
        assertEquals(BookingStatus.EXPIRED, booking(bookingId, Booking::getStatus));
        assertEquals(orderId, payment(bookingId).getProviderPaymentId());
        assertEquals(NOW.plus(Duration.ofMinutes(1)), payment(bookingId).getNextCheckAt());
        verify(mercadoPago).cancel(TOKEN, "cancel-" + bookingId, orderId);
    }

    @Test
    void holdInterruptedBeforeItsPixWasSaved_isReleasedAndItsOrderCancelled() {
        long bookingId = QuarkusTransaction.requiringNew().call(() -> {
            Booking interrupted = fixtures.pixBooking(fixtures.slot(clubCoachRepository.findById(linkId),
                    NOW.plus(Duration.ofDays(5))), fixtures.user(STUDENT), BookingStatus.HELD, PaymentStatus.PENDING, null);
            interrupted.setHoldExpiresAt(NOW.plus(Duration.ofMinutes(9)));
            paymentRepository.findByBookingId(interrupted.getId()).orElseThrow().setNextCheckAt(NOW);
            return interrupted.getId();
        });

        reconciliation.reconcileDue();

        assertEquals(BookingStatus.EXPIRED, booking(bookingId, Booking::getStatus));
        verify(mercadoPago).createOrder(any(), eq("booking-" + bookingId), any());
        verify(mercadoPago).cancel(TOKEN, "cancel-" + bookingId, payment(bookingId).getProviderPaymentId());
    }

    @Test
    @TestSecurity(user = STUDENT)
    @JwtSecurity(claims = {@Claim(key = "sub", value = STUDENT)})
    void coachUnlinkedWhileThePixWasBeingCreated_cancelsThePixAndReturns409() {
        long coachId = QuarkusTransaction.requiringNew().call(() ->
                clubCoachRepository.findById(linkId).getCoach().getId());
        doAnswer(outside(() -> {
            given().when().delete("/api/admin/clubs/" + clubId + "/coaches/" + coachId + "?confirm=true")
                    .then().statusCode(200);
            return order("ORD-LATE-" + clubId);
        })).when(mercadoPago).createOrder(any(), any(), any());
        long slotId = newSlot();

        hold(slotId).statusCode(409).body(equalTo("Esse horário não está mais disponível"));

        long bookingId = onlyBookingOf(slotId);
        verify(mercadoPago).cancel(TOKEN, "cancel-" + bookingId, "ORD-LATE-" + clubId);
        assertEquals(BookingStatus.CANCELLED, booking(bookingId, Booking::getStatus));
        // Se ainda assim ele for pago, a conferência devolve o valor.
        remoteStatus = "processed";
        clockAt(NOW.plus(Duration.ofMinutes(2)));
        reconciliation.reconcileDue();
        assertEquals(RefundStatus.DONE, booking(bookingId, Booking::getRefundStatus));
    }

    @Test
    @TestSecurity(user = STUDENT)
    @JwtSecurity(claims = {@Claim(key = "sub", value = STUDENT)})
    void notificationThatArrivesBeforeThePixIsSaved_isMadeUpForByTheNextCheck() {
        String orderId = "ORD-EARLY-" + UUID.randomUUID();
        remoteStatus = "processed";
        doAnswer(outside(() -> {
            webhook.handle("mp-" + UUID.randomUUID(), orderId);
            return order(orderId);
        })).when(mercadoPago).createOrder(any(), any(), any());
        long bookingId = held(newSlot());

        clockAt(NOW.plus(Duration.ofMinutes(1)));
        reconciliation.reconcileDue();

        assertEquals(BookingStatus.CONFIRMED, booking(bookingId, Booking::getStatus));
        assertEquals(PaymentStatus.APPROVED, payment(bookingId).getStatus());
    }

    // --- limite de reservas sem pagamento ---

    @Test
    @TestSecurity(user = STUDENT)
    @JwtSecurity(claims = {@Claim(key = "sub", value = STUDENT)})
    void aThirdUnpaidHold_isRefused_butAPaidOneDoesNotCount() {
        long first = held(newSlot());
        held(newSlot());
        long third = newSlot();

        hold(third).statusCode(422).body(equalTo("Você já tem 2 reservas aguardando pagamento. "
                + "Pague uma delas ou espere o prazo do Pix acabar"));

        remoteStatus = "processed";
        webhook.handle("mp-" + UUID.randomUUID(), payment(first).getProviderPaymentId());
        remoteStatus = "action_required";
        hold(third).statusCode(201);
    }

    @Test
    @TestSecurity(user = STUDENT)
    @JwtSecurity(claims = {@Claim(key = "sub", value = STUDENT)})
    void simultaneousHolds_neverPassTheLimit() throws Exception {
        List<Long> slotIds = List.of(newSlot(), newSlot(), newSlot(), newSlot(), newSlot());

        assertEquals(List.of(201, 201, 422, 422, 422), inParallel(slotIds));
    }

    @Test
    @TestSecurity(user = STUDENT)
    @JwtSecurity(claims = {@Claim(key = "sub", value = STUDENT)})
    void manualBookingForTheSameStudentInProgress_isNotBlockedByTheirHold() throws Exception {
        long slotId = newSlot();
        CountDownLatch slotLocked = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> manual = pool.submit(() -> QuarkusTransaction.requiringNew().run(() -> {
                LessonSlot slot = lessonSlotRepository.findById(slotId, LockModeType.PESSIMISTIC_WRITE);
                slotLocked.countDown();
                // O pedido do aluno já travou a linha dele e espera por este horário.
                pause(800);
                fixtures.studentBooking(slot, BookingStatus.CONFIRMED, fixtures.user(STUDENT));
            }));
            slotLocked.await();

            hold(slotId).statusCode(409);
            manual.get();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @TestSecurity(user = STUDENT)
    @JwtSecurity(claims = {@Claim(key = "sub", value = STUDENT)})
    void threeHoldsLeftUnpaid_makeTheStudentWait_untilADayHasPassed() {
        for (int i = 0; i < BookingService.MAX_UNPAID_HOLDS; i++) {
            clockAt(NOW.plus(Duration.ofMinutes(15L * i)));
            held(newSlot());
        }
        // Vencida há instantes, a última já conta, mesmo antes de o job passar.
        clockAt(NOW.plus(Duration.ofMinutes(45)));
        long slotId = newSlot();
        hold(slotId).statusCode(422).body(containsString("Você deixou 3 reservas sem pagamento nas últimas 24 horas"));
        holdExpiry.expireDue();
        hold(slotId).statusCode(422);

        clockAt(NOW.plus(Duration.ofHours(24)).plus(Duration.ofMinutes(11)));
        hold(slotId).statusCode(201);
    }

    @Test
    @TestSecurity(user = STUDENT)
    @JwtSecurity(claims = {@Claim(key = "sub", value = STUDENT)})
    void failuresOfTheProvider_doNotCountAgainstTheStudent() {
        doAnswer(outside(() -> {
            throw new ProcessingException("timeout");
        })).when(mercadoPago).createOrder(any(), any(), any());
        long slotId = newSlot();
        for (int i = 0; i < 4; i++) {
            hold(slotId).statusCode(503);
        }

        doAnswer(outside(() -> order("ORD-" + UUID.randomUUID()))).when(mercadoPago).createOrder(any(), any(), any());
        hold(slotId).statusCode(201);
        verify(mercadoPago, never()).refund(any(), any(), any());
        assertTrue(payment(QuarkusTransaction.requiringNew().call(() -> bookingRepository
                .find("lessonSlot.id = ?1 and status = ?2", slotId, BookingStatus.HELD).singleResult().getId()))
                .getProviderPaymentId().startsWith("ORD-"));
    }
}
