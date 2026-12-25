package br.com.stringtracker.service.job;

import br.com.stringtracker.model.Club;
import br.com.stringtracker.model.ClubCoach;
import br.com.stringtracker.model.schedule.Booking;
import br.com.stringtracker.model.schedule.BookingStatus;
import br.com.stringtracker.model.schedule.LessonSlot;
import br.com.stringtracker.model.schedule.Payment;
import br.com.stringtracker.model.schedule.PaymentStatus;
import br.com.stringtracker.model.schedule.RefundStatus;
import br.com.stringtracker.repository.BookingRepository;
import br.com.stringtracker.repository.PaymentRepository;
import br.com.stringtracker.service.ClockProducer;
import br.com.stringtracker.service.PaymentProviderUnavailableException;
import br.com.stringtracker.service.payment.PaymentGateway;
import br.com.stringtracker.service.payment.PaymentGateway.ClubCredentials;
import br.com.stringtracker.service.payment.PaymentGateway.ProviderPayment;
import br.com.stringtracker.support.ScheduleFixtures;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectMock;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@QuarkusTest
class PaymentReconciliationJobTest {

    private static final Instant NOW = Instant.parse("2026-10-05T12:00:00Z");
    private static final ClubCredentials CREDENTIALS = new ClubCredentials("club-token");

    @InjectMock
    PaymentGateway gateway;

    @Inject
    PaymentReconciliationJob job;

    @Inject
    ScheduleFixtures fixtures;

    @Inject
    BookingRepository bookingRepository;

    @Inject
    PaymentRepository paymentRepository;

    @BeforeEach
    void setUp() {
        QuarkusMock.installMockForType(Clock.fixed(NOW, ClockProducer.ZONE), Clock.class);
        when(gateway.refreshIfNeeded(any(Club.class))).thenReturn(CREDENTIALS);
        // Conferências marcadas por outros testes não entram na conta.
        QuarkusTransaction.requiringNew().run(() -> paymentRepository.update("nextCheckAt = null where nextCheckAt is not null"));
    }

    private record Seed(long bookingId, String orderId) {
    }

    private Seed pix(BookingStatus status, PaymentStatus paymentStatus, Instant nextCheckAt, Instant pixExpiresAt) {
        String orderId = "ORD-" + UUID.randomUUID();
        return QuarkusTransaction.requiringNew().call(() -> {
            Club club = fixtures.connectPayments(fixtures.club("Conciliação Clube"), NOW.plus(Duration.ofDays(30)));
            ClubCoach link = fixtures.link(club, fixtures.coach(), 9000L, null);
            LessonSlot slot = fixtures.slot(link, NOW.plus(Duration.ofDays(2)));
            Booking booking = fixtures.pixBooking(slot, fixtures.user("kc-reconcile-student"), status, paymentStatus, orderId);
            Payment payment = paymentRepository.findByBookingId(booking.getId()).orElseThrow();
            payment.setNextCheckAt(nextCheckAt);
            payment.setExpiresAt(pixExpiresAt);
            return new Seed(booking.getId(), orderId);
        });
    }

    private Seed held() {
        return pix(BookingStatus.HELD, PaymentStatus.PENDING, NOW, NOW.plus(Duration.ofMinutes(5)));
    }

    private Seed expired() {
        return pix(BookingStatus.EXPIRED, PaymentStatus.EXPIRED, NOW, NOW.minus(Duration.ofMinutes(5)));
    }

    private void providerSays(Seed seed, PaymentStatus status) {
        doReturn(new ProviderPayment(seed.orderId(), status)).when(gateway).getOrder(CREDENTIALS, seed.orderId());
    }

    private void check(Seed seed, Consumer<Booking> bookingCheck, Consumer<Payment> paymentCheck) {
        QuarkusTransaction.requiringNew().run(() -> {
            bookingCheck.accept(bookingRepository.findById(seed.bookingId()));
            paymentCheck.accept(paymentRepository.findByBookingId(seed.bookingId()).orElseThrow());
        });
    }

    @Test
    void heldBookingPaidWithoutAWebhook_isConfirmed() {
        Seed seed = held();
        providerSays(seed, PaymentStatus.APPROVED);

        job.reconcileDue();

        check(seed, b -> assertEquals(BookingStatus.CONFIRMED, b.getStatus()), p -> {
            assertEquals(PaymentStatus.APPROVED, p.getStatus());
            assertNull(p.getNextCheckAt());
        });
    }

    @Test
    void heldBookingStillUnpaid_keepsItsPixAndIsCheckedAgainInAMinute() {
        Seed seed = held();
        providerSays(seed, PaymentStatus.PENDING);

        job.reconcileDue();

        verify(gateway, never()).cancel(any(), anyString(), anyString());
        check(seed, b -> assertEquals(BookingStatus.HELD, b.getStatus()),
                p -> assertEquals(NOW.plus(Duration.ofMinutes(1)), p.getNextCheckAt()));
    }

    @Test
    void expiredBookingThatWasPaid_isRefundedInFullOnce() {
        Seed seed = expired();
        providerSays(seed, PaymentStatus.APPROVED);

        job.reconcileDue();
        job.reconcileDue();

        verify(gateway, times(1)).refund(CREDENTIALS, seed.orderId(), "refund-" + seed.bookingId());
        check(seed, b -> {
            assertEquals(BookingStatus.EXPIRED, b.getStatus());
            assertEquals(RefundStatus.DONE, b.getRefundStatus());
            assertEquals(9000L, b.getRefundAmountCents());
        }, p -> {
            assertEquals(PaymentStatus.REFUNDED, p.getStatus());
            assertNull(p.getNextCheckAt());
        });
    }

    @Test
    void expiredBookingWhosePixIsStillOpen_isCancelledAtTheProviderAndCheckedAgain() {
        Seed seed = expired();
        providerSays(seed, PaymentStatus.PENDING);

        job.reconcileDue();

        verify(gateway).cancel(CREDENTIALS, seed.orderId(), "cancel-" + seed.bookingId());
        check(seed, b -> assertEquals(BookingStatus.EXPIRED, b.getStatus()),
                p -> assertEquals(NOW.plus(Duration.ofMinutes(15)), p.getNextCheckAt()));
    }

    @Test
    void pixTheProviderConfirmsAsExpired_isNeverCheckedAgain() {
        Seed seed = expired();
        providerSays(seed, PaymentStatus.EXPIRED);

        job.reconcileDue();
        job.reconcileDue();

        verify(gateway, times(1)).getOrder(CREDENTIALS, seed.orderId());
        check(seed, b -> assertEquals(RefundStatus.NONE, b.getRefundStatus()), p -> assertNull(p.getNextCheckAt()));
    }

    @Test
    void providerDown_isTriedAgainLater_andDoesNotStopTheOthers() {
        Seed down = expired();
        doThrow(new PaymentProviderUnavailableException("fora do ar", null)).when(gateway).getOrder(any(), eq(down.orderId()));
        Seed broken = expired();
        doThrow(new IllegalArgumentException("token não decifra")).when(gateway).getOrder(any(), eq(broken.orderId()));
        Seed paid = expired();
        providerSays(paid, PaymentStatus.APPROVED);

        job.reconcileDue();

        for (Seed seed : new Seed[]{down, broken}) {
            check(seed, b -> assertEquals(BookingStatus.EXPIRED, b.getStatus()),
                    p -> assertEquals(NOW.plus(Duration.ofMinutes(15)), p.getNextCheckAt()));
        }
        check(paid, b -> assertEquals(RefundStatus.DONE, b.getRefundStatus()), p -> {
        });
    }

    @Test
    void afterSevenDaysWithoutAnAnswer_itStopsAsking() {
        Seed seed = pix(BookingStatus.EXPIRED, PaymentStatus.EXPIRED, NOW, NOW.minus(Duration.ofDays(7)));
        doThrow(new PaymentProviderUnavailableException("fora do ar", null)).when(gateway).getOrder(any(), eq(seed.orderId()));

        job.reconcileDue();

        check(seed, b -> {
        }, p -> assertNull(p.getNextCheckAt()));
    }

    @Test
    void paymentsNotDue_areLeftAlone() {
        pix(BookingStatus.HELD, PaymentStatus.PENDING, NOW.plusSeconds(1), NOW.plus(Duration.ofMinutes(5)));
        pix(BookingStatus.CONFIRMED, PaymentStatus.APPROVED, null, NOW);

        assertEquals(0, job.reconcileDue());

        verify(gateway, never()).getOrder(any(), anyString());
    }
}
