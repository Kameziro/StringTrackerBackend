package br.com.stringtracker.service;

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

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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

    private static final Map<String, String> EXT_BY_TYPE = Map.of(
            "image/jpeg", "jpg",
            "image/jpg", "jpg",
            "image/png", "png",
            "image/webp", "webp"
    );

    private static final long MAX_BYTES = 5L * 1024 * 1024;

    /** Prefixo relativo servido por {@code MediaResource}. */
    public static final String MEDIA_PREFIX = "/api/media/";
    /** Prefixo legado (user avatars antes do proxy unificado). */
    private static final String LEGACY_AVATAR_PREFIX = "/api/media/avatars/";
    /** URLs antigas apontavam direto para o bucket do MinIO; o nome do bucket atual pode ser outro. */
    private static final String LEGACY_BUCKET_MARKER = "/padelmatch-avatars/";

    /** Só as chaves que os métodos de upload abaixo gravam. */
    private static final Pattern OBJECT_KEY = Pattern.compile(
            "(users/\\d{1,19}/avatar|groups/\\d{1,19}/(avatar|banner)|clubs/\\d{1,19}/(logo|photos/[0-9a-f-]{36}))"
                    + "\\.(jpg|jpeg|png|webp)");

    public enum GroupImageKind {
        AVATAR("avatar"),
        BANNER("banner");

        private final String fileStem;

        GroupImageKind(String fileStem) {
            this.fileStem = fileStem;
        }

        public String fileStem() {
            return fileStem;
        }
    }

    public enum ClubImageKind {
        LOGO,
        PHOTO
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

    private S3Client client;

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

    public String uploadUserAvatar(long userId, InputStream data, long size, String contentType) {
        String ext = validateAndExt(contentType, size);
        String objectKey = "users/" + userId + "/avatar." + ext;
        putObject(objectKey, data, size, normalizeContentType(contentType));
        return MEDIA_PREFIX + objectKey + "?v=" + System.currentTimeMillis();
    }

    public String uploadGroupImage(
            long groupId,
            GroupImageKind kind,
            InputStream data,
            long size,
            String contentType
    ) {
        String ext = validateAndExt(contentType, size);
        String objectKey = "groups/" + groupId + "/" + kind.fileStem() + "." + ext;
        putObject(objectKey, data, size, normalizeContentType(contentType));
        return MEDIA_PREFIX + objectKey + "?v=" + System.currentTimeMillis();
    }

    /** O logo tem chave fixa por clube; cada foto da galeria ganha uma chave nova. */
    public String uploadClubImage(
            long clubId,
            ClubImageKind kind,
            InputStream data,
            long size,
            String contentType
    ) {
        String ext = validateAndExt(contentType, size);
        String objectKey = switch (kind) {
            case LOGO -> "clubs/" + clubId + "/logo." + ext;
            case PHOTO -> "clubs/" + clubId + "/photos/" + UUID.randomUUID() + "." + ext;
        };
        putObject(objectKey, data, size, normalizeContentType(contentType));
        return MEDIA_PREFIX + objectKey + "?v=" + System.currentTimeMillis();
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
        if (objectKey == null) {
            return;
        }
        try {
            client.deleteObject(delete -> delete.bucket(bucket).key(objectKey));
        } catch (SdkException e) {
            LOG.warnf(e, "Não foi possível remover objeto antigo: %s", storedUrl);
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

    private void putObject(String objectKey, InputStream data, long size, String contentType) {
        try {
            // Em memória (até MAX_BYTES), para o SDK poder repetir o envio se a conexão cair.
            RequestBody body = RequestBody.fromBytes(data.readNBytes((int) size));
            client.putObject(put -> put.bucket(bucket).key(objectKey).contentType(contentType), body);
        } catch (IOException | SdkException e) {
            LOG.errorf(e, "Falha ao enviar ao armazenamento: %s", objectKey);
            throw new InternalServerErrorException("Falha ao salvar a imagem");
        }
    }

    private static String stripQuery(String value) {
        int query = value.indexOf('?');
        return query >= 0 ? value.substring(0, query) : value;
    }

    private static String normalizeContentType(String contentType) {
        return contentType.toLowerCase(Locale.ROOT).split(";")[0].trim();
    }

    private static String validateAndExt(String contentType, long size) {
        if (contentType == null || contentType.isBlank()) {
            throw new BadRequestException("Content-Type da imagem é obrigatório");
        }
        String normalized = normalizeContentType(contentType);
        if (!ALLOWED_CONTENT_TYPES.contains(normalized)) {
            throw new BadRequestException("Use JPEG, PNG ou WebP");
        }
        if (size <= 0 || size > MAX_BYTES) {
            throw new BadRequestException("A imagem deve ter no máximo 5 MB");
        }
        return EXT_BY_TYPE.get(normalized);
    }
}
