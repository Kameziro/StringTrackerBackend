package br.com.stringtracker.service;

import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionSynchronizationRegistry;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Executa chamadas a serviços externos depois do commit e fora da thread da requisição, para que a demora deles não
 * segure trava, conexão do banco nem a resposta. Se a transação for desfeita, a tarefa é descartada. A fila é
 * limitada: cheia, a tarefa nova é descartada e registrada, porque nada aqui pode mudar o resultado do pedido.
 */
@ApplicationScoped
public class AfterCommitExecutor {

    private static final Logger LOG = Logger.getLogger(AfterCommitExecutor.class);
    private static final int THREADS = 2;
    private static final int QUEUE_SIZE = 1000;

    @Inject
    TransactionSynchronizationRegistry transactions;

    /** Nos testes é false: a tarefa roda na hora, logo depois do commit. */
    @ConfigProperty(name = "after-commit.async", defaultValue = "true")
    boolean async;

    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(THREADS, THREADS, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(QUEUE_SIZE), task -> {
        Thread thread = new Thread(task, "after-commit");
        thread.setDaemon(true);
        thread.setContextClassLoader(AfterCommitExecutor.class.getClassLoader());
        return thread;
    });

    public void execute(Runnable task) {
        switch (transactions.getTransactionStatus()) {
            case Status.STATUS_ACTIVE -> transactions.registerInterposedSynchronization(new Synchronization() {
                @Override
                public void beforeCompletion() {
                }

                @Override
                public void afterCompletion(int status) {
                    if (status == Status.STATUS_COMMITTED) {
                        start(task);
                    }
                }
            });
            case Status.STATUS_NO_TRANSACTION, Status.STATUS_COMMITTED -> start(task);
            default -> LOG.debug("Transação desfeita: tarefa descartada");
        }
    }

    void start(Runnable task) {
        if (!async) {
            runQuietly(task);
            return;
        }
        try {
            pool.execute(() -> runQuietly(task));
        } catch (RejectedExecutionException e) {
            LOG.warn("Fila de tarefas pós-commit cheia: tarefa descartada");
        }
    }

    private static void runQuietly(Runnable task) {
        try {
            task.run();
        } catch (RuntimeException e) {
            LOG.warn("Tarefa pós-commit falhou", e);
        }
    }

    /** Dá um tempo para os avisos já na fila saírem antes de a API parar. */
    @PreDestroy
    void stop() {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                pool.shutdownNow();
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
