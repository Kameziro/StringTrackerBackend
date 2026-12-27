package br.com.stringtracker.service.job;

import br.com.stringtracker.model.Club;
import br.com.stringtracker.model.ClubPhoto;
import br.com.stringtracker.model.PlayerGroup;
import br.com.stringtracker.model.User;
import br.com.stringtracker.repository.ClubPhotoRepository;
import br.com.stringtracker.repository.ClubRepository;
import br.com.stringtracker.repository.PlayerGroupRepository;
import br.com.stringtracker.repository.UserRepository;
import br.com.stringtracker.service.ObjectStorage;
import br.com.stringtracker.service.S3TestServer;
import br.com.stringtracker.support.ScheduleFixtures;
import br.com.stringtracker.support.TestImages;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ServiceUnavailableException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.IOException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@QuarkusTest
class LegacyPhotoJobTest {

    private static S3TestServer server;

    @Inject
    LegacyPhotoJob job;

    @Inject
    ScheduleFixtures fixtures;

    @Inject
    UserRepository userRepository;

    @Inject
    PlayerGroupRepository groupRepository;

    @Inject
    ClubRepository clubRepository;

    @Inject
    ClubPhotoRepository photoRepository;

    private ObjectStorage storage;

    @BeforeAll
    static void start() {
        server = new S3TestServer();
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    @BeforeEach
    void installStorage() {
        storage = Mockito.spy(server.storage());
        QuarkusMock.installMockForType(storage, ObjectStorage.class);
    }

    /** Usuário novo com a foto no formato antigo, ainda sem o objeto. */
    private long userWithOldAvatar(String urlPrefix) {
        return QuarkusTransaction.requiringNew().call(() -> {
            User user = fixtures.user("kc-old-photo-" + UUID.randomUUID());
            user.setAvatarUrl(urlPrefix + "users/" + user.getId() + "/avatar.jpg?v=123");
            return user.getId();
        });
    }

    private String avatarUrl(long userId) {
        return QuarkusTransaction.requiringNew().call(() -> userRepository.findById(userId).getAvatarUrl());
    }

    private void assertConverted(String oldKey, String newUrl, String newFolder) throws IOException {
        assertTrue(newUrl.startsWith("/api/media/" + newFolder + "/"), newUrl);
        try (var data = storage.open(storage.extractObjectKey(newUrl)).data()) {
            assertFalse(TestImages.contains(data.readAllBytes(), TestImages.SECRET));
        }
        assertThrows(NotFoundException.class, () -> storage.open(oldKey));
    }

    @Test
    void oldPhotos_getANewKeyAndLoseTheMetadata_onlyOnce() throws Exception {
        long userId = userWithOldAvatar("/api/media/");
        long minioUserId = userWithOldAvatar("http://localhost:9000/padelmatch-avatars/");
        String photoKey = "clubs/7/photos/" + UUID.randomUUID() + ".webp";
        long[] ids = QuarkusTransaction.requiringNew().call(() -> {
            PlayerGroup group = PlayerGroup.create("Grupo " + UUID.randomUUID(), userRepository.findById(userId));
            groupRepository.persist(group);
            group.setAvatarUrl("/api/media/groups/%d/avatar.png?v=1".formatted(group.getId()));
            group.setBannerUrl("/api/media/groups/%d/banner.jpg?v=1".formatted(group.getId()));
            Club club = fixtures.club("Fotos antigas");
            club.setLogoUrl("/api/media/clubs/%d/logo.webp?v=1".formatted(club.getId()));
            ClubPhoto photo = ClubPhoto.create(club, "/api/media/" + photoKey + "?v=1", 0);
            photoRepository.persist(photo);
            return new long[]{group.getId(), club.getId(), photo.getId()};
        });
        long groupId = ids[0];
        long clubId = ids[1];
        server.put("users/%d/avatar.jpg".formatted(userId), TestImages.phoneJpeg(6), "image/jpeg");
        server.put("users/%d/avatar.jpg".formatted(minioUserId), TestImages.phoneJpeg(1), "image/jpeg");
        server.put("groups/%d/avatar.png".formatted(groupId), TestImages.taggedPng(), "image/png");
        server.put("groups/%d/banner.jpg".formatted(groupId), TestImages.phoneJpeg(1), "image/jpeg");
        server.put("clubs/%d/logo.webp".formatted(clubId), TestImages.taggedWebp(1), "image/webp");
        server.put(photoKey, TestImages.taggedWebp(1), "image/webp");

        assertEquals(6, job.convertAll());

        assertConverted("users/%d/avatar.jpg".formatted(userId), avatarUrl(userId), "users/%d/avatar".formatted(userId));
        assertConverted("users/%d/avatar.jpg".formatted(minioUserId), avatarUrl(minioUserId),
                "users/%d/avatar".formatted(minioUserId));
        PlayerGroup group = QuarkusTransaction.requiringNew().call(() -> groupRepository.findById(groupId));
        assertConverted("groups/%d/avatar.png".formatted(groupId), group.getAvatarUrl(), "groups/%d/avatar".formatted(groupId));
        assertConverted("groups/%d/banner.jpg".formatted(groupId), group.getBannerUrl(), "groups/%d/banner".formatted(groupId));
        Club club = QuarkusTransaction.requiringNew().call(() -> clubRepository.findById(clubId));
        assertConverted("clubs/%d/logo.webp".formatted(clubId), club.getLogoUrl(), "clubs/%d/logo".formatted(clubId));
        ClubPhoto photo = QuarkusTransaction.requiringNew().call(() -> photoRepository.findById(ids[2]));
        assertConverted(photoKey, photo.getUrl(), "clubs/%d/gallery".formatted(clubId));

        String converted = avatarUrl(userId);
        assertEquals(0, job.convertAll());
        assertEquals(converted, avatarUrl(userId));
    }

    @Test
    void moreRowsThanABatch_areAllConvertedInOneRun() throws Exception {
        for (int i = 0; i < 25; i++) {
            server.put("users/%d/avatar.jpg".formatted(userWithOldAvatar("/api/media/")), TestImages.jpeg(), "image/jpeg");
        }

        assertEquals(25, job.convertAll());
    }

    @Test
    void missingAndInvalidPhotos_stayAsTheyAre_andDoNotStopTheOthers() throws Exception {
        long missing = userWithOldAvatar("/api/media/");
        long invalid = userWithOldAvatar("/api/media/");
        long valid = userWithOldAvatar("/api/media/");
        String invalidKey = "users/%d/avatar.jpg".formatted(invalid);
        server.put(invalidKey, new byte[]{1, 2, 3}, "image/jpeg");
        server.put("users/%d/avatar.jpg".formatted(valid), TestImages.jpeg(), "image/jpeg");

        assertEquals(1, job.convertAll());
        assertEquals(0, job.convertAll());

        assertTrue(avatarUrl(missing).contains("/avatar.jpg"));
        assertTrue(avatarUrl(invalid).contains("/avatar.jpg"));
        assertTrue(avatarUrl(valid).contains("users/%d/avatar/".formatted(valid)));
        verify(storage, times(1)).open("users/%d/avatar.jpg".formatted(missing));
        verify(storage, times(1)).open(invalidKey);
        storage.open(invalidKey).data().close();
    }

    @Test
    void photoReplacedDuringTheConversion_isKept() throws Exception {
        long userId = userWithOldAvatar("/api/media/");
        String oldKey = "users/%d/avatar.jpg".formatted(userId);
        server.put(oldKey, TestImages.jpeg(), "image/jpeg");
        String[] copy = new String[1];
        doAnswer(call -> {
            assertFalse(QuarkusTransaction.isActive());
            copy[0] = (String) call.callRealMethod();
            QuarkusTransaction.requiringNew().run(() ->
                    userRepository.findById(userId).setAvatarUrl("/api/media/users/1/avatar/nova.jpg"));
            return copy[0];
        }).when(storage).uploadUserAvatar(anyLong(), any(), anyLong());

        assertEquals(0, job.convertAll());

        assertEquals("/api/media/users/1/avatar/nova.jpg", avatarUrl(userId));
        assertThrows(NotFoundException.class, () -> storage.open(storage.extractObjectKey(copy[0])));
        verify(storage, never()).deleteObjectIfPresent(Mockito.contains(oldKey));
    }

    @Test
    void storageDown_stopsTheRun_andTheNextOneContinues() throws Exception {
        for (int i = 0; i < 8; i++) {
            server.put("users/%d/avatar.jpg".formatted(userWithOldAvatar("/api/media/")), TestImages.jpeg(), "image/jpeg");
        }
        doThrow(new ServiceUnavailableException()).when(storage).open(anyString());

        assertEquals(0, job.convertAll());
        verify(storage, times(5)).open(anyString());

        installStorage();
        assertEquals(8, job.convertAll());
    }
}
