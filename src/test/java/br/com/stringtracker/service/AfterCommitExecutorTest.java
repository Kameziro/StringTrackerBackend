package br.com.stringtracker.service;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AfterCommitExecutorTest {

    @Test
    void runsOutsideTheCallerThread_andAFailureDoesNotStopTheNextTasks() throws Exception {
        AfterCommitExecutor executor = new AfterCommitExecutor();
        executor.async = true;
        try {
            for (int i = 0; i < 5; i++) {
                executor.start(() -> {
                    throw new IllegalStateException("falha");
                });
            }
            CompletableFuture<String> thread = new CompletableFuture<>();
            executor.start(() -> thread.complete(Thread.currentThread().getName()));

            assertEquals("after-commit", thread.get(10, TimeUnit.SECONDS));
        } finally {
            executor.stop();
        }
    }
}
