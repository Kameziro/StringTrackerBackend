package br.com.stringtracker.service;

import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ServiceUnavailableException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.resteasy.reactive.multipart.FileUpload;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongSupplier;

/** Envio de uma foto sem segurar conexão do banco enquanto o armazenamento responde. */
@ApplicationScoped
public class ImageUploadService {

    private static final Duration QUOTA_WINDOW = Duration.ofHours(1);
    /** Teto de memória da contagem: acima disso sai quem enviou foto há mais tempo. */
    private static final int MAX_TRACKED_USERS = 10_000;
    private static final int MAX_WAIT_SECONDS = 10;

    /** Resultado da gravação; {@code replacedUrl} é a foto que deixou de ser usada, se havia. */
    public record Saved<T>(T response, String replacedUrl) {
    }

    @FunctionalInterface
    public interface Sender {
        String send(InputStream data, long size);
    }

    @ConfigProperty(name = "media.uploads-per-hour")
    int uploadsPerHour;

    @ConfigProperty(name = "media.concurrent-uploads")
    int concurrentUploads;

    @Inject
    ObjectStorage storage;

    @Inject
    Clock clock;

    private Semaphore slots;

    private final Map<Long, Deque<Instant>> recentByUser = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Deque<Instant>> eldest) {
            return size() > MAX_TRACKED_USERS;
        }
    };

    @PostConstruct
    void init() {
        slots = new Semaphore(concurrentUploads, true);
    }

    /**
     * @param authorize confere a permissão numa transação própria e devolve o id de quem envia
     * @param sender    envia ao armazenamento, fora de transação, e devolve a URL
     * @param save      confere a permissão de novo e grava a URL, em outra transação
     */
    public <T> T upload(FileUpload file, LongSupplier authorize, Sender sender, Function<String, Saved<T>> save) {
        long userId = QuarkusTransaction.requiringNew().call(authorize::getAsLong);
        if (file == null || file.size() <= 0) {
            throw new BadRequestException("Envie um arquivo de imagem no campo file");
        }
        countUpload(userId);

        String url = send(file, sender);
        Saved<T> saved;
        try {
            saved = QuarkusTransaction.requiringNew().call(() -> save.apply(url));
        } catch (RuntimeException e) {
            storage.deleteObjectIfPresent(url);
            throw e;
        }
        storage.deleteObjectIfPresent(saved.replacedUrl());
        return saved.response();
    }

    /** Cada envio mantém a foto inteira na memória, então só alguns andam ao mesmo tempo; os demais esperam a vez. */
    private String send(FileUpload file, Sender sender) {
        try {
            if (!slots.tryAcquire(MAX_WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new ServiceUnavailableException("Muitas fotos sendo enviadas agora. Tente de novo em instantes");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ServiceUnavailableException("Envio interrompido. Tente de novo");
        }
        try (InputStream in = Files.newInputStream(file.uploadedFile())) {
            return sender.send(in, file.size());
        } catch (IOException e) {
            throw new BadRequestException("Não foi possível ler a imagem enviada");
        } finally {
            slots.release();
        }
    }

    private void countUpload(long userId) {
        Instant now = clock.instant();
        Instant windowStart = now.minus(QUOTA_WINDOW);
        synchronized (recentByUser) {
            Deque<Instant> recent = recentByUser.computeIfAbsent(userId, id -> new ArrayDeque<>());
            while (!recent.isEmpty() && !recent.peekFirst().isAfter(windowStart)) {
                recent.removeFirst();
            }
            if (recent.size() >= uploadsPerHour) {
                throw new BusinessRuleException("Você enviou muitas fotos na última hora. Tente de novo mais tarde");
            }
            recent.addLast(now);
        }
    }
}
