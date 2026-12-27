package br.com.stringtracker.service;

import br.com.stringtracker.service.ObjectStorage.ClubImageKind;
import br.com.stringtracker.service.ObjectStorage.GroupImageKind;
import br.com.stringtracker.support.TestImages;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ServiceUnavailableException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertLinesMatch;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Contra um servidor S3 de verdade (S3Mock, o mesmo do desenvolvimento), sem subir o Quarkus. */
class ObjectStorageTest {

    private static final String UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

    private static S3TestServer server;
    private static ObjectStorage storage;

    @BeforeAll
    static void start() {
        server = new S3TestServer();
        storage = server.storage();
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    private static String uploadAvatar(long userId, byte[] image) {
        return storage.uploadUserAvatar(userId, new ByteArrayInputStream(image), image.length);
    }

    private static byte[] stored(String url) throws IOException {
        try (var data = storage.open(storage.extractObjectKey(url)).data()) {
            return data.readAllBytes();
        }
    }

    @Test
    void uploadedPhoto_comesBackWithTheTypeOfItsContentAndWithoutMetadata() throws IOException {
        byte[] photo = TestImages.phoneJpeg(6);

        String url = storage.uploadClubImage(7, ClubImageKind.PHOTO, new ByteArrayInputStream(photo), photo.length);

        assertEquals("image/jpeg", storage.open(storage.extractObjectKey(url)).contentType());
        byte[] stored = stored(url);
        assertFalse(TestImages.contains(stored, TestImages.SECRET));
        assertArrayEquals(ImageCleaner.clean(photo).data(), stored);
    }

    @Test
    void largePhoto_comesBackComplete() throws IOException {
        byte[] pixels = new byte[4 * 1024 * 1024];
        new Random(1).nextBytes(pixels);
        byte[] photo = TestImages.riff(TestImages.webpChunk("VP8 ", pixels));

        assertArrayEquals(photo, stored(uploadAvatar(8, photo)));
    }

    @Test
    void eachUpload_getsItsOwnKey() throws IOException {
        byte[] png = TestImages.png();
        String first = uploadAvatar(9, png);
        String second = uploadAvatar(9, png);

        assertNotEquals(storage.extractObjectKey(first), storage.extractObjectKey(second));
        assertLinesMatch(
                List.of("users/9/avatar/" + UUID_PATTERN + "\\.png",
                        "groups/9/avatar/" + UUID_PATTERN + "\\.png",
                        "groups/9/banner/" + UUID_PATTERN + "\\.png",
                        "clubs/9/logo/" + UUID_PATTERN + "\\.png",
                        "clubs/9/gallery/" + UUID_PATTERN + "\\.png"),
                Stream.of(first,
                        storage.uploadGroupImage(9, GroupImageKind.AVATAR, new ByteArrayInputStream(png), png.length),
                        storage.uploadGroupImage(9, GroupImageKind.BANNER, new ByteArrayInputStream(png), png.length),
                        storage.uploadClubImage(9, ClubImageKind.LOGO, new ByteArrayInputStream(png), png.length),
                        storage.uploadClubImage(9, ClubImageKind.PHOTO, new ByteArrayInputStream(png), png.length))
                        .map(storage::extractObjectKey).toList());
        assertArrayEquals(png, stored(second));
    }

    @Test
    void contentThatIsNotAnImage_orIsTooLarge_isRefused() {
        assertThrows(BadRequestException.class, () -> uploadAvatar(11, new byte[]{1, 2, 3}));
        assertThrows(BadRequestException.class, () -> uploadAvatar(11, new byte[5 * 1024 * 1024 + 1]));
        assertThrows(BadRequestException.class, () -> uploadAvatar(11, new byte[0]));
    }

    @Test
    void deletedPhoto_isGone_andDeletingItAgainIsHarmless() {
        String url = uploadAvatar(10, TestImages.jpeg());

        storage.deleteObjectIfPresent(url);

        assertThrows(NotFoundException.class, () -> storage.open(storage.extractObjectKey(url)));
        assertDoesNotThrow(() -> storage.deleteObjectIfPresent(url));
    }

    @Test
    void photoThatCouldNotBeDeleted_isDeletedLater() {
        String url = uploadAvatar(12, TestImages.jpeg());
        ObjectStorage unstable = S3TestServer.storageAt("http://localhost:1");
        unstable.deleteObjectIfPresent(url);
        unstable.retryPendingDeletes();
        assertDoesNotThrow(() -> storage.open(storage.extractObjectKey(url)).data().close());

        unstable.close();
        unstable.endpoint = storage.endpoint;
        unstable.init();
        unstable.retryPendingDeletes();

        assertThrows(NotFoundException.class, () -> storage.open(storage.extractObjectKey(url)));
        unstable.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "users/1/avatar.gif",
            "users/1/other.jpg",
            "users/1/../2/avatar.jpg",
            "users/1\n2026-01-01 INFO entrada forjada/avatar.jpg",
            "users/1/avatar.jpg\n",
            "groups/1/logo.png",
            "clubs/1/photos/1.png",
            "clubs/1/photos/------------------------------------.png",
            "users/1/avatar/1.jpg",
            "users/1/avatar/0B6F7A52-5A0E-4D5E-9D0E-3F1F6C1B2A34.jpg",
            "users/1/avatar/0b6f7a52-5a0e-4d5e-9d0e-3f1f6c1b2a34.jpg/x.jpg",
            "users/1/avatar/0b6f7a52-5a0e-4d5e-9d0e-3f1f6c1b2a34.gif",
            "users/1/banner/0b6f7a52-5a0e-4d5e-9d0e-3f1f6c1b2a34.jpg",
            "clubs/1/gallery.jpg",
            "outros/1/avatar.jpg"
    })
    void keysTheApiNeverWrites_areNotFoundWithoutAskingTheStorage(String objectKey) {
        // Com o armazenamento fora do ar, uma chave que chegasse até ele daria 503.
        ObjectStorage down = S3TestServer.storageAt("http://localhost:1");

        assertThrows(NotFoundException.class, () -> down.open(objectKey));
        down.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "users/1/avatar.jpg",
            "groups/22/avatar.png",
            "groups/22/banner.webp",
            "clubs/333/logo.jpeg",
            "users/1/avatar/0b6f7a52-5a0e-4d5e-9d0e-3f1f6c1b2a34.jpg",
            "groups/22/avatar/0b6f7a52-5a0e-4d5e-9d0e-3f1f6c1b2a34.png",
            "groups/22/banner/0b6f7a52-5a0e-4d5e-9d0e-3f1f6c1b2a34.webp",
            "clubs/333/logo/0b6f7a52-5a0e-4d5e-9d0e-3f1f6c1b2a34.jpg",
            "clubs/333/gallery/0b6f7a52-5a0e-4d5e-9d0e-3f1f6c1b2a34.jpg",
            "clubs/333/photos/0b6f7a52-5a0e-4d5e-9d0e-3f1f6c1b2a34.webp"
    })
    void keysTheApiWrites_reachTheStorage(String objectKey) {
        ObjectStorage down = S3TestServer.storageAt("http://localhost:1");

        assertThrows(ServiceUnavailableException.class, () -> down.open(objectKey));
        down.close();
    }

    @Test
    void storageDown_isNotReportedAsAMissingPhoto() {
        ObjectStorage down = S3TestServer.storageAt("http://localhost:1");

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
