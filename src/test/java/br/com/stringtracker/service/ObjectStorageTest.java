package br.com.stringtracker.service;

import br.com.stringtracker.service.ObjectStorage.ClubImageKind;
import br.com.stringtracker.service.ObjectStorage.StoredImage;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ServiceUnavailableException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Contra um servidor S3 de verdade (S3Mock, o mesmo do desenvolvimento), sem subir o Quarkus. */
class ObjectStorageTest {

    private static final GenericContainer<?> S3 = new GenericContainer<>("adobe/s3mock:5.2.3")
            .withEnv("COM_ADOBE_TESTING_S3MOCK_STORE_INITIAL_BUCKETS", "fotos")
            .withExposedPorts(9090)
            .waitingFor(Wait.forHttp("/favicon.ico").forStatusCodeMatching(status -> status < 500));

    private static ObjectStorage storage;

    @BeforeAll
    static void start() {
        S3.start();
        storage = storageAt("http://" + S3.getHost() + ":" + S3.getMappedPort(9090));
    }

    @AfterAll
    static void stop() {
        storage.close();
        S3.stop();
    }

    private static ObjectStorage storageAt(String endpoint) {
        ObjectStorage created = new ObjectStorage();
        created.endpoint = endpoint;
        created.region = "auto";
        created.bucket = "fotos";
        created.accessKeyId = "local";
        created.secretAccessKey = "local";
        created.init();
        return created;
    }

    private static byte[] bytes(int size) {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        return bytes;
    }

    @Test
    void uploadedPhoto_comesBackIdenticalWithItsType() throws IOException {
        byte[] photo = bytes(3 * 1024 * 1024);

        String url = storage.uploadClubImage(7, ClubImageKind.PHOTO, new ByteArrayInputStream(photo), photo.length, "image/webp");

        StoredImage stored = storage.open(storage.extractObjectKey(url));
        assertEquals("image/webp", stored.contentType());
        try (var data = stored.data()) {
            assertArrayEquals(photo, data.readAllBytes());
        }
    }

    @Test
    void newAvatar_replacesThePreviousOneAtTheSameKey() throws IOException {
        storage.uploadUserAvatar(9, new ByteArrayInputStream(bytes(10)), 10, "image/png");
        String url = storage.uploadUserAvatar(9, new ByteArrayInputStream(bytes(20)), 20, "image/png");

        assertEquals("users/9/avatar.png", storage.extractObjectKey(url));
        try (var data = storage.open("users/9/avatar.png").data()) {
            assertArrayEquals(bytes(20), data.readAllBytes());
        }
    }

    @Test
    void deletedPhoto_isGone_andDeletingItAgainIsHarmless() {
        String url = storage.uploadUserAvatar(10, new ByteArrayInputStream(bytes(10)), 10, "image/jpeg");

        storage.deleteObjectIfPresent(url);

        assertThrows(NotFoundException.class, () -> storage.open("users/10/avatar.jpg"));
        assertDoesNotThrow(() -> storage.deleteObjectIfPresent(url));
    }

    @Test
    void storageDown_isNotReportedAsAMissingPhoto() {
        ObjectStorage down = storageAt("http://localhost:1");

        assertThrows(ServiceUnavailableException.class, () -> down.open("users/1/avatar.jpg"));
        assertDoesNotThrow(() -> down.deleteObjectIfPresent("/api/media/users/1/avatar.jpg"));
        down.close();
    }

    @Test
    void urlsSavedInTheMinioDays_stillPointToTheSameKey() {
        assertEquals("users/1/avatar.png",
                storage.extractObjectKey("http://localhost:9000/padelmatch-avatars/users/1/avatar.png?v=1"));
        assertEquals("/api/media/users/1/avatar.png?v=1",
                storage.toClientMediaUrl("http://localhost:9000/padelmatch-avatars/users/1/avatar.png?v=1"));
    }
}
