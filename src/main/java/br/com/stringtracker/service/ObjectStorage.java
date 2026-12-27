package br.com.stringtracker.service;

import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ServiceUnavailableException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** Fotos num serviço compatível com S3: Cloudflare R2 em produção, S3Mock (docker-compose.yml) em desenvolvimento. */
@ApplicationScoped
public class ObjectStorage {

    private static final Logger LOG = Logger.getLogger(ObjectStorage.class);

    private static final Set<String> ALLOWED_CONTENT_TYPES = Set.of(
            "image/jpeg",
            "image/jpg",
            "image/png",
            "image/webp"
    );

    private static final long MAX_BYTES = 5L * 1024 * 1024;

    /** Prefixo relativo servido por {@code MediaResource}. */
    public static final String MEDIA_PREFIX = "/api/media/";
    /** Prefixo legado (user avatars antes do proxy unificado). */
    private static final String LEGACY_AVATAR_PREFIX = "/api/media/avatars/";
    /** URLs antigas apontavam direto para o bucket do MinIO; o nome do bucket atual pode ser outro. */
    private static final String LEGACY_BUCKET_MARKER = "/padelmatch-avatars/";

    private static final String UUID_PATTERN = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final String CURRENT_KEY =
            "(users/\\d{1,19}/avatar|groups/\\d{1,19}/(avatar|banner)|clubs/\\d{1,19}/(logo|gallery))/"
                    + UUID_PATTERN + "\\.(jpg|png|webp)";
    /** Formato anterior, lido até o {@code LegacyPhotoJob} converter as fotos. */
    private static final String LEGACY_KEY =
            "(users/\\d{1,19}/avatar|groups/\\d{1,19}/(avatar|banner)|clubs/\\d{1,19}/(logo|photos/" + UUID_PATTERN + "))"
                    + "\\.(jpg|jpeg|png|webp)";
    /** Só as chaves que os métodos de upload abaixo gravam ou já gravaram. */
    private static final Pattern OBJECT_KEY = Pattern.compile(CURRENT_KEY + "|" + LEGACY_KEY);

    public enum GroupImageKind {
        AVATAR("avatar"),
        BANNER("banner");

        private final String folder;

        GroupImageKind(String folder) {
            this.folder = folder;
        }

        public String folder() {
            return folder;
        }
    }

    public enum ClubImageKind {
        LOGO("logo"),
        PHOTO("gallery");

        private final String folder;

        ClubImageKind(String folder) {
            this.folder = folder;
        }

        public String folder() {
            return folder;
        }
    }

    /** Foto aberta para leitura; quem recebe fecha {@code data}. */
    public record StoredImage(InputStream data, String contentType) {
    }

    @ConfigProperty(name = "storage.s3.endpoint")
    String endpoint;

    @ConfigProperty(name = "storage.s3.access-key-id")
    String accessKeyId;

    @ConfigProperty(name = "storage.s3.secret-access-key")
    String secretAccessKey;

    @ConfigProperty(name = "storage.s3.bucket")
    String bucket;

    @ConfigProperty(name = "storage.s3.region")
    String region;

    private static final int MAX_PENDING_DELETES = 1_000;

    private S3Client client;

    /** Objetos que ninguém mais usa e o armazenamento não apagou. Fica em memória: o log guarda as chaves. */
    private final Set<String> pendingDeletes = ConcurrentHashMap.newKeySet();

    @PostConstruct
    void init() {
        client = S3Client.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.of(region))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(accessKeyId, secretAccessKey)))
                // O R2 não aceita o envio em blocos assinados nem os checksums que o SDK acrescenta por padrão.
                .serviceConfiguration(s3 -> s3.pathStyleAccessEnabled(true).chunkedEncodingEnabled(false))
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClientBuilder(UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(5))
                        .socketTimeout(Duration.ofSeconds(15)))
                .overrideConfiguration(o -> o.apiCallTimeout(Duration.ofSeconds(30)))
                .build();
    }

    @PreDestroy
    void close() {
        client.close();
    }

    public String uploadUserAvatar(long userId, InputStream data, long size) {
        return upload("users/" + userId + "/avatar", data, size);
    }

    public String uploadGroupImage(long groupId, GroupImageKind kind, InputStream data, long size) {
        return upload("groups/" + groupId + "/" + kind.folder(), data, size);
    }

    public String uploadClubImage(long clubId, ClubImageKind kind, InputStream data, long size) {
        return upload("clubs/" + clubId + "/" + kind.folder(), data, size);
    }

    /** 404 se a foto não existe ou a chave não é de foto; 503 se o armazenamento não respondeu (a foto pode existir). */
    public StoredImage open(String objectKey) {
        if (!OBJECT_KEY.matcher(objectKey).matches()) {
            throw new NotFoundException("Arquivo não encontrado");
        }
        try {
            ResponseInputStream<GetObjectResponse> object = client.getObject(get -> get.bucket(bucket).key(objectKey));
            String type = object.response().contentType();
            return new StoredImage(object,
                    type != null && ALLOWED_CONTENT_TYPES.contains(type) ? type : typeByExtension(objectKey));
        } catch (NoSuchKeyException e) {
            throw new NotFoundException("Arquivo não encontrado");
        } catch (SdkException e) {
            LOG.errorf(e, "Falha ao ler do armazenamento: %s", objectKey);
            throw new ServiceUnavailableException("Imagem indisponível no momento");
        }
    }

    private static String typeByExtension(String objectKey) {
        String lower = objectKey.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".webp")) {
            return "image/webp";
        }
        return "image/jpeg";
    }

    public void deleteObjectIfPresent(String storedUrl) {
        String objectKey = extractObjectKey(storedUrl);
        if (objectKey != null) {
            delete(objectKey);
        }
    }

    private boolean delete(String objectKey) {
        try {
            client.deleteObject(delete -> delete.bucket(bucket).key(objectKey));
            pendingDeletes.remove(objectKey);
            return true;
        } catch (SdkException e) {
            LOG.warnf(e, "Não foi possível remover objeto antigo: %s", objectKey);
            deleteLater(objectKey);
            return false;
        }
    }

    /** Pode repetir sem risco: nenhum envio reaproveita uma chave. */
    private void deleteLater(String objectKey) {
        if (pendingDeletes.size() < MAX_PENDING_DELETES) {
            pendingDeletes.add(objectKey);
        }
    }

    @Scheduled(every = "10m", delayed = "10m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
            identity = "pending-photo-deletes")
    void retryPendingDeletes() {
        for (String objectKey : pendingDeletes) {
            // Se o armazenamento continua fora do ar, o resto fica para a próxima vez.
            if (!delete(objectKey)) {
                return;
            }
        }
    }

    public String extractObjectKey(String storedUrl) {
        if (storedUrl == null || storedUrl.isBlank()) {
            return null;
        }
        String value = stripQuery(storedUrl);

        if (value.startsWith(LEGACY_AVATAR_PREFIX)) {
            return value.substring(LEGACY_AVATAR_PREFIX.length());
        }
        if (value.startsWith(MEDIA_PREFIX)) {
            return value.substring(MEDIA_PREFIX.length());
        }

        int idx = value.indexOf(LEGACY_BUCKET_MARKER);
        if (idx >= 0) {
            return value.substring(idx + LEGACY_BUCKET_MARKER.length());
        }
        return null;
    }

    public String toClientMediaUrl(String storedUrl) {
        if (storedUrl == null || storedUrl.isBlank()) {
            return null;
        }
        if (storedUrl.startsWith(LEGACY_AVATAR_PREFIX)) {
            return MEDIA_PREFIX + storedUrl.substring(LEGACY_AVATAR_PREFIX.length());
        }
        if (storedUrl.startsWith(MEDIA_PREFIX)) {
            return storedUrl;
        }
        String key = extractObjectKey(storedUrl);
        if (key == null) {
            return storedUrl;
        }
        int query = storedUrl.indexOf('?');
        String suffix = query >= 0 ? storedUrl.substring(query) : "";
        return MEDIA_PREFIX + key + suffix;
    }

    /** Cada envio ganha uma chave nova, que não dá para adivinhar pelo id. */
    private String upload(String folder, InputStream data, long size) {
        if (size <= 0 || size > MAX_BYTES) {
            throw new BadRequestException("A imagem deve ter no máximo 5 MB");
        }
        ImageCleaner.CleanImage image = ImageCleaner.clean(read(data, (int) size));
        String objectKey = folder + "/" + UUID.randomUUID() + "." + image.extension();
        putObject(objectKey, image);
        return MEDIA_PREFIX + objectKey + "?v=" + System.currentTimeMillis();
    }

    private static byte[] read(InputStream data, int size) {
        try {
            return data.readNBytes(size);
        } catch (IOException e) {
            throw new BadRequestException("Não foi possível ler a imagem enviada");
        }
    }

    private void putObject(String objectKey, ImageCleaner.CleanImage image) {
        try {
            // Em memória (até MAX_BYTES), para o SDK poder repetir o envio se a conexão cair.
            RequestBody body = RequestBody.fromContentProvider(
                    () -> new ByteArrayInputStream(image.data()), image.data().length, image.contentType());
            client.putObject(put -> put.bucket(bucket).key(objectKey).contentType(image.contentType()), body);
        } catch (SdkException e) {
            LOG.errorf(e, "Falha ao enviar ao armazenamento: %s", objectKey);
            // Depois de uma demora, o objeto pode ter sido gravado mesmo sem a resposta.
            deleteLater(objectKey);
            throw new InternalServerErrorException("Falha ao salvar a imagem");
        }
    }

    private static String stripQuery(String value) {
        int query = value.indexOf('?');
        return query >= 0 ? value.substring(0, query) : value;
    }
}
