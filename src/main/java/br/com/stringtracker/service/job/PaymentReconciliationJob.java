package br.com.stringtracker.service.job;

import br.com.stringtracker.repository.PaymentRepository;
import br.com.stringtracker.service.BookingService;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.util.List;

/** A cada minuto confere no provedor os Pix sem estado final, para um webhook perdido não custar a aula nem o dinheiro. */
@ApplicationScoped
public class PaymentReconciliationJob {

    private static final Logger LOG = Logger.getLogger(PaymentReconciliationJob.class);
    private static final int BATCH = 100;

    @Inject
    BookingService bookingService;

    @Inject
    PaymentRepository paymentRepository;

    @Inject
    Clock clock;

    @Scheduled(every = "1m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP, identity = "payment-reconciliation")
    void scheduled() {
        reconcileDue();
    }

    /** Cada pagamento numa transação própria: um que falha não impede os outros. Devolve quantos examinou. */
    public int reconcileDue() {
        List<Long> due = paymentRepository.listBookingIdsToCheck(clock.instant(), BATCH);
        for (long bookingId : due) {
            try {
                bookingService.reconcile(bookingId);
            } catch (RuntimeException e) {
                LOG.errorf(e, "Pix da reserva %d não pôde ser conciliado", bookingId);
            }
        }
        return due.size();
    }
}
