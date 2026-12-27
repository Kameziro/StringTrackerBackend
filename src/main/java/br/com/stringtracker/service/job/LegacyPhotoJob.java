package br.com.stringtracker.service.job;

import br.com.stringtracker.service.ObjectStorage;
import br.com.stringtracker.service.ObjectStorage.ClubImageKind;
import br.com.stringtracker.service.ObjectStorage.GroupImageKind;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Passa as fotos antigas para o formato atual: sem metadados e com chave nova. A URL no banco diz o que falta, então dá
 * para interromper e continuar depois. Quando não houver mais nenhuma, este job pode ser removido.
 */
@ApplicationScoped
public class LegacyPhotoJob {

    private static final Logger LOG = Logger.getLogger(LegacyPhotoJob.class);
    private static final int BATCH = 20;
    /** Falhas seguidas que indicam o armazenamento ou o banco fora do ar: o resto fica para a próxima vez. */
    private static final int MAX_CONSECUTIVE_FAILURES = 5;

    private interface Uploader {
        String upload(long ownerId, InputStream data, long size);
    }

    /** Onde há fotos antigas; {@code owner} é o id que entra na chave. */
    private record Source(String entity, String field, String owner, String oldUrl, String filter, Uploader uploader) {
    }

    private record Photo(long id, long ownerId, String url) {
    }

    @Inject
    ObjectStorage storage;

    @Inject
    EntityManager em;

    /** Fotos que não existem mais ou não são imagens: avisa uma vez e não tenta de novo até a API reiniciar. */
    private final Set<String> skipped = ConcurrentHashMap.newKeySet();

    // A espera inicial deixa a API terminar de subir.
    @Scheduled(every = "{media.legacy-conversion.every}", delayed = "1m",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP, identity = "legacy-photos")
    void scheduled() {
        convertAll();
    }

    /** Devolve quantas fotos converteu. */
    public int convertAll() {
        List<Source> sources = List.of(
                new Source("User", "avatarUrl", "id", "%/avatar.%", "", storage::uploadUserAvatar),
                new Source("PlayerGroup", "avatarUrl", "id", "%/avatar.%", "",
                        (id, data, size) -> storage.uploadGroupImage(id, GroupImageKind.AVATAR, data, size)),
                new Source("PlayerGroup", "bannerUrl", "id", "%/banner.%", "",
                        (id, data, size) -> storage.uploadGroupImage(id, GroupImageKind.BANNER, data, size)),
                new Source("Club", "logoUrl", "id", "%/logo.%", "",
                        (id, data, size) -> storage.uploadClubImage(id, ClubImageKind.LOGO, data, size)),
                // O objeto de uma foto removida da galeria já foi apagado.
                new Source("ClubPhoto", "url", "club.id", "%/photos/%", " and active = true",
                        (id, data, size) -> storage.uploadClubImage(id, ClubImageKind.PHOTO, data, size)));
        int converted = 0;
        int failures = 0;
        for (Source source : sources) {
            long lastId = 0;
            List<Photo> batch;
            // Avança pelo id: uma foto que falha não volta nesta rodada.
            while (!(batch = nextBatch(source, lastId)).isEmpty()) {
                for (Photo photo : batch) {
                    lastId = photo.id();
                    try {
                        converted += convert(source, photo) ? 1 : 0;
                        failures = 0;
                    } catch (RuntimeException e) {
                        LOG.errorf(e, "Foto antiga não pôde ser convertida agora: %s", photo.url());
                        if (++failures >= MAX_CONSECUTIVE_FAILURES) {
                            return converted;
                        }
                    }
                }
            }
        }
        return converted;
    }

    private List<Photo> nextBatch(Source source, long lastId) {
        return QuarkusTransaction.requiringNew().call(() -> em.createQuery(
                        "select id, " + source.owner() + ", " + source.field() + " from " + source.entity()
                                + " where id > :lastId and " + source.field() + " like :oldUrl" + source.filter()
                                + " order by id", Object[].class)
                .setParameter("lastId", lastId)
                .setParameter("oldUrl", source.oldUrl())
                .setMaxResults(BATCH)
                .getResultStream()
                .map(row -> new Photo((Long) row[0], (Long) row[1], (String) row[2]))
                .toList());
    }

    private boolean convert(Source source, Photo photo) {
        if (skipped.contains(photo.url())) {
            return false;
        }
        String newUrl;
        try {
            byte[] data = read(photo.url());
            newUrl = source.uploader().upload(photo.ownerId(), new ByteArrayInputStream(data), data.length);
        } catch (NotFoundException | BadRequestException e) {
            skipped.add(photo.url());
            LOG.warnf("Foto antiga mantida como está (%s): %s", e.getMessage(), photo.url());
            return false;
        }

        int updated;
        try {
            updated = QuarkusTransaction.requiringNew().call(() -> em.createQuery(
                            "update " + source.entity() + " set " + source.field() + " = :newUrl where id = :id and "
                                    + source.field() + " = :oldUrl" + source.filter())
                    .setParameter("newUrl", newUrl)
                    .setParameter("id", photo.id())
                    .setParameter("oldUrl", photo.url())
                    .executeUpdate());
        } catch (RuntimeException e) {
            storage.deleteObjectIfPresent(newUrl);
            throw e;
        }
        // Se a foto foi trocada ou removida nesse meio-tempo, quem sobra é a cópia.
        storage.deleteObjectIfPresent(updated == 0 ? newUrl : photo.url());
        return updated > 0;
    }

    private byte[] read(String url) {
        String key = storage.extractObjectKey(url);
        if (key == null) {
            throw new NotFoundException("Arquivo não encontrado");
        }
        try (InputStream data = storage.open(key).data()) {
            return data.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
