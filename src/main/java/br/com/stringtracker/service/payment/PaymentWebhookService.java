package br.com.stringtracker.service.payment;

import br.com.stringtracker.model.Club;
import br.com.stringtracker.model.schedule.PaymentEvent;
import br.com.stringtracker.repository.BookingRepository;
import br.com.stringtracker.repository.PaymentRepository;
import br.com.stringtracker.service.BookingService;
import br.com.stringtracker.service.payment.PaymentGateway.ClubCredentials;
import br.com.stringtracker.service.payment.PaymentGateway.ProviderPayment;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import java.util.Optional;

/**
 * Processa uma notificação do Mercado Pago já autenticada. O estado do pedido é sempre lido no provedor, nunca
 * do corpo do webhook, e sem transação aberta. O evento é registrado na mesma transação que o efeito: se o
 * processamento falhar, nada fica registrado e a nova entrega do provedor é processada de verdade (BOOK-09).
 */
@ApplicationScoped
public class PaymentWebhookService {

    @Inject
    EntityManager entityManager;

    @Inject
    PaymentRepository paymentRepository;

    @Inject
    BookingRepository bookingRepository;

    @Inject
    PaymentGateway gateway;

    @Inject
    BookingService bookingService;

    /** Pagamento local do pedido notificado, com o clube carregado para a consulta ao provedor. */
    private record Notified(long bookingId, Club club) {
    }

    public void handle(String eventId, String providerOrderId) {
        Optional<Notified> notified = QuarkusTransaction.requiringNew().call(() -> find(eventId, providerOrderId));
        if (notified.isEmpty()) {
            return;
        }
        long bookingId = notified.get().bookingId();
        ClubCredentials credentials = gateway.refreshIfNeeded(notified.get().club());
        ProviderPayment remote = gateway.getOrder(credentials, providerOrderId);
        boolean paidLate = QuarkusTransaction.requiringNew().call(() -> {
            if (!recordEvent(eventId)) {
                return false;
            }
            // A reserva é o lock do agregado; o pagamento só é carregado depois de travá-la.
            bookingRepository.findById(bookingId, LockModeType.PESSIMISTIC_WRITE);
            return bookingService.applyPaymentStatus(paymentRepository.findByBookingId(bookingId).orElseThrow(),
                    remote.status());
        });
        if (paidLate) {
            bookingService.refundLatePayment(bookingId);
        }
    }

    /**
     * Vazio para um evento já processado ou um pedido desconhecido. Este pode ser de um Pix recém-criado, ainda não
     * gravado: o evento não é registrado, e quem confere o pagamento é a conciliação.
     */
    private Optional<Notified> find(String eventId, String providerOrderId) {
        if (entityManager.find(PaymentEvent.class, eventId) != null) {
            return Optional.empty();
        }
        return paymentRepository.findBookingIdByProviderPaymentId(providerOrderId)
                .map(bookingRepository::findById)
                .map(booking -> new Notified(booking.getId(), booking.loadClub()));
    }

    /** Grava o id do evento; falso se ele já tinha sido recebido (a chave primária decide, mesmo com entregas simultâneas). */
    private boolean recordEvent(String eventId) {
        return entityManager.createNativeQuery("""
                        insert into payment_events (provider_event_id, received_at)
                        values (:id, current_timestamp)
                        on conflict do nothing
                        """)
                .setParameter("id", eventId)
                .executeUpdate() == 1;
    }
}
