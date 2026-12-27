package br.com.stringtracker.service;

import br.com.stringtracker.model.Club;
import br.com.stringtracker.model.ClubPhoto;
import br.com.stringtracker.model.GroupMember;
import br.com.stringtracker.model.GroupRole;
import br.com.stringtracker.model.PlayerGroup;
import br.com.stringtracker.model.User;
import br.com.stringtracker.repository.ClubPhotoRepository;
import br.com.stringtracker.repository.ClubRepository;
import br.com.stringtracker.repository.GroupMemberRepository;
import br.com.stringtracker.repository.PlayerGroupRepository;
import br.com.stringtracker.repository.UserRepository;
import br.com.stringtracker.support.ScheduleFixtures;
import br.com.stringtracker.support.TestImages;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class ImageUploadTest {

    private static final String PLAYER = "kc-image-upload";
    private static final String BUSY_PLAYER = "kc-image-upload-busy";
    private static final String PARALLEL_PLAYER = "kc-image-upload-parallel";
    private static final String CLUB_ADMIN = "kc-image-upload-club";

    @Inject
    UserRepository userRepository;

    @Inject
    ClubRepository clubRepository;

    @Inject
    ClubPhotoRepository photoRepository;

    @Inject
    PlayerGroupRepository groupRepository;

    @Inject
    GroupMemberRepository memberRepository;

    @Inject
    ScheduleFixtures fixtures;

    @Inject
    EntityManager em;

    @ConfigProperty(name = "media.uploads-per-hour")
    int uploadsPerHour;

    @ConfigProperty(name = "media.concurrent-uploads")
    int concurrentUploads;

    private MemoryStorage storage;

    /** Guarda as fotos em memória e deixa o teste agir enquanto um envio está em andamento. */
    private static class MemoryStorage extends ObjectStorage {

        final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        volatile Runnable duringUpload = () -> {
        };

        private String store(String folder, InputStream data) {
            duringUpload.run();
            String key = folder + "/" + UUID.randomUUID() + ".jpg";
            try {
                objects.put(key, data.readAllBytes());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return MEDIA_PREFIX + key + "?v=1";
        }

        @Override
        public String uploadUserAvatar(long userId, InputStream data, long size) {
            return store("users/" + userId + "/avatar", data);
        }

        @Override
        public String uploadGroupImage(long groupId, GroupImageKind kind, InputStream data, long size) {
            return store("groups/" + groupId + "/" + kind.folder(), data);
        }

        @Override
        public String uploadClubImage(long clubId, ClubImageKind kind, InputStream data, long size) {
            return store("clubs/" + clubId + "/" + kind.folder(), data);
        }

        @Override
        public StoredImage open(String objectKey) {
            return new StoredImage(new ByteArrayInputStream(objects.get(objectKey)), "image/jpeg");
        }

        @Override
        public void deleteObjectIfPresent(String storedUrl) {
            if (storedUrl != null) {
                objects.remove(extractObjectKey(storedUrl));
            }
        }
    }

    @BeforeEach
    void setUp() {
        storage = new MemoryStorage();
        QuarkusMock.installMockForType(storage, ObjectStorage.class);
    }

    private long userId(String keycloakId) {
        return QuarkusTransaction.requiringNew().call(() -> fixtures.user(keycloakId).getId());
    }

    private long clubOfAdmin() {
        return QuarkusTransaction.requiringNew().call(() -> {
            Club club = fixtures.club("Envio Clube");
            fixtures.admin(club, fixtures.user(CLUB_ADMIN));
            return club.getId();
        });
    }

    private long groupWith(GroupRole role) {
        return QuarkusTransaction.requiringNew().call(() -> {
            User user = fixtures.user(PLAYER);
            PlayerGroup group = PlayerGroup.create("Grupo " + UUID.randomUUID(), user);
            groupRepository.persist(group);
            memberRepository.persist(GroupMember.create(group, user, role));
            return group.getId();
        });
    }

    private static ValidatableResponse send(String path) {
        return given().multiPart("file", "foto.jpg", TestImages.jpeg(), "image/jpeg").when().post(path).then();
    }

    private void runInTransaction(String hql, Object id) {
        QuarkusTransaction.requiringNew().run(() ->
                assertEquals(1, em.createQuery(hql).setParameter("id", id).executeUpdate()));
    }

    @Test
    @TestSecurity(user = PLAYER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = PLAYER)})
    void newAvatar_getsANewUrlAndThePreviousObjectIsDeleted() {
        long userId = userId(PLAYER);

        String first = send("/api/me/profile/avatar").statusCode(200)
                .body("avatarUrl", startsWith("/api/media/users/" + userId + "/avatar/")).extract().path("avatarUrl");
        String second = send("/api/me/profile/avatar").statusCode(200).extract().path("avatarUrl");

        assertFalse(storage.objects.containsKey(storage.extractObjectKey(first)));
        assertEquals(1, storage.objects.size());
        given().when().get(second).then().statusCode(200).contentType("image/jpeg");
    }

    @Test
    @TestSecurity(user = PLAYER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = PLAYER)})
    void upload_holdsNoTransactionWhileTheStorageAnswers() {
        userId(PLAYER);
        long groupId = groupWith(GroupRole.ADMIN);
        List<Object> openTransactions = new ArrayList<>();
        storage.duringUpload = () -> {
            assertFalse(QuarkusTransaction.isActive());
            openTransactions.add(QuarkusTransaction.requiringNew().call(() -> em.createNativeQuery("""
                    select count(*) from pg_stat_activity
                    where state like 'idle in transaction%' and pid <> pg_backend_pid()
                    """, Long.class).getSingleResult()));
        };

        send("/api/me/profile/avatar").statusCode(200);
        send("/api/groups/" + groupId + "/banner").statusCode(200);

        assertEquals(List.<Object>of(0L, 0L), openTransactions);
    }

    @Test
    @TestSecurity(user = PLAYER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = PLAYER)})
    void avatarUpload_keepsWhatChangedInTheAccountMeanwhile() {
        long userId = userId(PLAYER);
        runInTransaction("update User set platformAdmin = true where id = :id", userId);
        storage.duringUpload = () -> runInTransaction("update User set platformAdmin = false where id = :id", userId);

        send("/api/me/profile/avatar").statusCode(200);

        assertFalse(QuarkusTransaction.requiringNew().call(() -> userRepository.findById(userId).isPlatformAdmin()));
    }

    @Test
    @TestSecurity(user = PLAYER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = PLAYER)})
    void avatarUpload_ofAnAccountDeactivatedMeanwhile_isDeniedAndLeavesNoObject() {
        long userId = userId(PLAYER);
        storage.duringUpload = () -> runInTransaction("update User set active = false where id = :id", userId);
        try {
            send("/api/me/profile/avatar").statusCode(403);

            assertTrue(storage.objects.isEmpty());
            assertFalse(QuarkusTransaction.requiringNew().call(() -> userRepository.findById(userId).isActive()));
        } finally {
            runInTransaction("update User set active = true where id = :id", userId);
        }
    }

    @Test
    void savingAnEntityReadBefore_writesOnlyTheChangedColumns() {
        long userId = userId(PLAYER);
        long clubId = clubOfAdmin();
        QuarkusTransaction.requiringNew().run(() -> {
            User user = userRepository.findById(userId);
            Club club = clubRepository.findById(clubId);
            runInTransaction("update User set platformAdmin = true where id = :id", userId);
            runInTransaction("update Club set mpUserId = 'novo', active = false where id = :id", clubId);
            user.setAvatarUrl("/api/media/x.jpg");
            club.setLogoUrl("/api/media/y.jpg");
        });

        QuarkusTransaction.requiringNew().run(() -> {
            assertTrue(userRepository.findById(userId).isPlatformAdmin());
            assertEquals("/api/media/x.jpg", userRepository.findById(userId).getAvatarUrl());
            assertEquals("novo", clubRepository.findById(clubId).getMpUserId());
            assertFalse(clubRepository.findById(clubId).isActive());
            assertEquals("/api/media/y.jpg", clubRepository.findById(clubId).getLogoUrl());
            userRepository.findById(userId).setPlatformAdmin(false);
        });
    }

    @Test
    @TestSecurity(user = PLAYER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = PLAYER)})
    void groupImages_areReplacedIndependently() {
        long groupId = groupWith(GroupRole.MODERATOR);

        String avatar = send("/api/groups/" + groupId + "/avatar").statusCode(200).extract().path("avatarUrl");
        send("/api/groups/" + groupId + "/banner").statusCode(200);
        String banner = send("/api/groups/" + groupId + "/banner").statusCode(200)
                .body("avatarUrl", equalTo(avatar)).extract().path("bannerUrl");

        assertEquals(Set.of(storage.extractObjectKey(avatar), storage.extractObjectKey(banner)),
                storage.objects.keySet());
    }

    @Test
    @TestSecurity(user = PLAYER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = PLAYER)})
    void groupImage_byAPlainMember_isDeniedWithoutUploading() {
        long groupId = groupWith(GroupRole.MEMBER);
        storage.duringUpload = () -> {
            throw new AssertionError("não deveria enviar");
        };

        send("/api/groups/" + groupId + "/avatar").statusCode(403);
    }

    @Test
    @TestSecurity(user = PLAYER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = PLAYER)})
    void groupImage_whenTheRoleIsLostDuringTheUpload_isNotSaved() {
        long groupId = groupWith(GroupRole.ADMIN);
        storage.duringUpload = () -> runInTransaction(
                "update GroupMember set role = br.com.stringtracker.model.GroupRole.MEMBER where group.id = :id", groupId);

        send("/api/groups/" + groupId + "/avatar").statusCode(403);

        assertTrue(storage.objects.isEmpty());
        assertNull(QuarkusTransaction.requiringNew().call(() -> groupRepository.findById(groupId).getAvatarUrl()));
    }

    @Test
    @TestSecurity(user = CLUB_ADMIN)
    @JwtSecurity(claims = {@Claim(key = "sub", value = CLUB_ADMIN)})
    void simultaneousPhotos_neverPassTheGalleryLimit() throws Exception {
        long clubId = clubOfAdmin();
        QuarkusTransaction.requiringNew().run(() -> {
            Club club = clubRepository.findById(clubId);
            for (int i = 0; i < 8; i++) {
                photoRepository.persist(ClubPhoto.create(club, "/api/media/clubs/x/%d.jpg".formatted(i), i));
            }
        });
        int requests = 6;
        CyclicBarrier allUploading = new CyclicBarrier(requests);
        storage.duringUpload = () -> {
            try {
                allUploading.await(20, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };

        List<Integer> statuses = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(requests)) {
            List<Future<Integer>> sent = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                sent.add(pool.submit(() -> send("/api/admin/clubs/" + clubId + "/photos").extract().statusCode()));
            }
            for (Future<Integer> status : sent) {
                statuses.add(status.get());
            }
        }

        assertEquals(List.of(201, 201, 422, 422, 422, 422), statuses.stream().sorted().toList());
        assertEquals(2, storage.objects.size());
        List<Integer> positions = QuarkusTransaction.requiringNew().call(() ->
                photoRepository.listByClub(clubId).stream().map(ClubPhoto::getPosition).toList());
        assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), positions);
    }

    @Test
    @TestSecurity(user = PARALLEL_PLAYER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = PARALLEL_PLAYER)})
    void uploadsAboveTheParallelLimit_waitForTheirTurn() throws Exception {
        userId(PARALLEL_PLAYER);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        storage.duringUpload = () -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            } finally {
                running.decrementAndGet();
            }
        };
        int requests = concurrentUploads * 2;

        try (var pool = Executors.newFixedThreadPool(requests)) {
            List<Future<Integer>> sent = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                sent.add(pool.submit(() -> send("/api/me/profile/avatar").extract().statusCode()));
            }
            for (Future<Integer> status : sent) {
                assertEquals(200, status.get());
            }
        }

        assertEquals(concurrentUploads, most.get());
        assertEquals(1, storage.objects.size());
    }

    @Test
    @TestSecurity(user = BUSY_PLAYER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = BUSY_PLAYER)})
    void uploadsAboveTheHourlyLimit_areRefusedWithAClearMessage() {
        for (int i = 0; i < uploadsPerHour; i++) {
            send("/api/me/profile/avatar").statusCode(200);
        }

        send("/api/me/profile/avatar").statusCode(422)
                .body(containsString("Você enviou muitas fotos na última hora"));
        assertEquals(1, storage.objects.size());
    }
}
