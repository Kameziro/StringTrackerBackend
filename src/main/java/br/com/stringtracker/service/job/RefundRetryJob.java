package br.com.stringtracker.service.job;

import br.com.stringtracker.repository.PaymentRepository;
import br.com.stringtracker.service.payment.RefundService;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.util.List;

/**
 * Tenta os reembolsos pendentes cuja hora chegou (CANC-05). Roda a cada minuto para pegar logo os que uma operação em
 * lote deixou para depois; o intervalo de 15 minutos entre tentativas do mesmo reembolso é do {@code RefundService}.
 */
@ApplicationScoped
public class RefundRetryJob {

    private static final Logger LOG = Logger.getLogger(RefundRetryJob.class);

    @Inject
    RefundService refundService;

    @Inject
    PaymentRepository paymentRepository;

    @Inject
    Clock clock;

    @Scheduled(every = "1m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP, identity = "refund-retry")
    void scheduled() {
        retryDue();
    }

    /** Cada reembolso numa transação própria: um que falha não impede os outros. Devolve quantos tentou. */
    public int retryDue() {
        List<Long> due = paymentRepository.listIdsWithRefundDue(clock.instant());
        for (long paymentId : due) {
            try {
                refundService.retry(paymentId);
            } catch (RuntimeException e) {
                LOG.errorf(e, "Reembolso do pagamento %d não pôde ser tentado", paymentId);
            }
        }
        return due.size();
    }
}
