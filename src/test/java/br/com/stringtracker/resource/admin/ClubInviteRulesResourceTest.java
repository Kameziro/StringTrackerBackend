package br.com.stringtracker.resource.admin;

import br.com.stringtracker.model.Club;
import br.com.stringtracker.model.Coach;
import br.com.stringtracker.model.Invite;
import br.com.stringtracker.model.InviteKind;
import br.com.stringtracker.model.User;
import br.com.stringtracker.repository.ClubAdminRepository;
import br.com.stringtracker.repository.ClubRepository;
import br.com.stringtracker.repository.InviteRepository;
import br.com.stringtracker.support.ScheduleFixtures;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Limites, cancelamento e validade dos convites, e remoção de admins do clube. */
@QuarkusTest
class ClubInviteRulesResourceTest {

    private static final String PLATFORM = "kc-rules-platform";
    private static final String ADMIN = "kc-rules-admin";
    private static final String GUEST = "kc-rules-guest";
    private static final String GUEST_EMAIL = GUEST + "@example.com";

    @Inject
    ScheduleFixtures fixtures;

    @Inject
    InviteRepository inviteRepository;

    @Inject
    ClubRepository clubRepository;

    @Inject
    ClubAdminRepository clubAdminRepository;

    private long clubId;
    private long adminId;
    private long guestId;

    @BeforeEach
    void seed() {
        QuarkusTransaction.requiringNew().run(() -> {
            fixtures.user(PLATFORM).setPlatformAdmin(true);
            Club club = fixtures.club("Regras Convite");
            User admin = fixtures.user(ADMIN);
            admin.setActive(true);
            fixtures.admin(club, admin);
            clubId = club.getId();
            adminId = admin.getId();
            guestId = fixtures.user(GUEST).getId();
        });
    }

    // --- aceite ---

    @Test
    @TestSecurity(user = GUEST)
    @JwtSecurity(claims = {@Claim(key = "sub", value = GUEST)})
    void accept_withAnotherEmail_explainsWhatToDoAndKeepsTheInvite() {
        String token = invite("outra.pessoa@example.com", InviteKind.CLUB_ADMIN, null);

        accept(token).statusCode(422).body(containsString("enviado para outro e-mail"));

        assertFalse(isAdmin(guestId));
        given().when().get("/api/invites/" + token).then().statusCode(200);
    }

    @Test
    @TestSecurity(user = GUEST)
    @JwtSecurity(claims = {@Claim(key = "sub", value = GUEST)})
    void accept_worksWhileTheInviterIsAnAdminOfTheClubOrOfThePlatform() {
        accept(invite(GUEST_EMAIL, InviteKind.COACH, ADMIN)).statusCode(200);
        accept(invite(GUEST_EMAIL, InviteKind.CLUB_ADMIN, PLATFORM)).statusCode(200);

        assertTrue(isAdmin(guestId));
    }

    @Test
    @TestSecurity(user = GUEST)
    @JwtSecurity(claims = {@Claim(key = "sub", value = GUEST)})
    void inviteFromSomeoneWhoNoLongerAdministersTheClub_isUnavailable() {
        String token = invite(GUEST_EMAIL, InviteKind.CLUB_ADMIN, ADMIN);
        QuarkusTransaction.requiringNew().run(() ->
                clubAdminRepository.findLink(clubId, adminId).orElseThrow().markExcluded());

        assertUnavailable(token);
    }

    @Test
    @TestSecurity(user = GUEST)
    @JwtSecurity(claims = {@Claim(key = "sub", value = GUEST)})
    void inviteFromADeactivatedAccount_orToAClosedClub_isUnavailable() {
        String fromDeactivated = invite(GUEST_EMAIL, InviteKind.CLUB_ADMIN, ADMIN);
        QuarkusTransaction.requiringNew().run(() -> fixtures.user(ADMIN).setActive(false));
        assertUnavailable(fromDeactivated);

        String toClosedClub = invite(GUEST_EMAIL, InviteKind.CLUB_ADMIN, null);
        QuarkusTransaction.requiringNew().run(() -> clubRepository.findById(clubId).markExcluded());
        assertUnavailable(toClosedClub);
    }

    private void assertUnavailable(String token) {
        accept(token).statusCode(410).body(equalTo("Este convite não vale mais. Peça um novo ao clube"));
        given().when().get("/api/invites/" + token).then().statusCode(410);
        given().contentType(ContentType.JSON).body("{\"name\":\"Guest\",\"password\":\"segredo1\",\"cityId\":1}")
                .when().post("/api/invites/" + token + "/register").then().statusCode(410);
        assertFalse(isAdmin(guestId));
    }

    // --- limites ---

    @Test
    @TestSecurity(user = ADMIN)
    @JwtSecurity(claims = {@Claim(key = "sub", value = ADMIN)})
    void resendingToTheSameAddress_waitsOneMinute() {
        String email = "reenvio." + UUID.randomUUID() + "@example.com";
        send("coach-invites", email).statusCode(201);

        send("coach-invites", email.toUpperCase()).statusCode(422)
                .body(equalTo("Este e-mail acabou de receber um convite. Aguarde 1 minuto para reenviar"));

        QuarkusTransaction.requiringNew().run(() -> inviteRepository.findPending(clubId, email, InviteKind.COACH)
                .forEach(invite -> invite.setRegistrationDate(Instant.now().minus(Duration.ofSeconds(61)))));
        send("coach-invites", email).statusCode(201);
    }

    @Test
    @TestSecurity(user = ADMIN)
    @JwtSecurity(claims = {@Claim(key = "sub", value = ADMIN)})
    void theClubLimitOfThirtyInvitesInADay_holdsForSimultaneousRequests() throws Exception {
        seedIssued(28, Duration.ofHours(23));
        seedIssued(5, Duration.ofHours(25));

        List<Integer> statuses = together(IntStream.range(0, 6).<Callable<Integer>>mapToObj(i -> () ->
                send("coach-invites", "simultaneo" + i + "@example.com").extract().statusCode()).toList());

        assertEquals(2, statuses.stream().filter(status -> status == 201).count(), statuses.toString());
        assertEquals(4, statuses.stream().filter(status -> status == 422).count(), statuses.toString());
        send("admin-invites", "mais.um@example.com").statusCode(422).body(containsString("limite de 30 convites"));
    }

    @Test
    @TestSecurity(user = PLATFORM)
    @JwtSecurity(claims = {@Claim(key = "sub", value = PLATFORM)})
    void platformAdmin_stillInvitesAnAdminWhenTheClubUsedUpItsLimit() {
        seedIssued(30, Duration.ofHours(1));
        String body = "{\"email\":\"novo.admin@example.com\"}";

        given().contentType(ContentType.JSON).body(body)
                .when().post("/api/platform/clubs/" + clubId + "/admin-invites").then().statusCode(201);
        given().contentType(ContentType.JSON).body(body)
                .when().post("/api/platform/clubs/" + clubId + "/admin-invites").then().statusCode(422)
                .body(containsString("Aguarde 1 minuto"));
    }

    // --- cancelamento ---

    @Test
    @TestSecurity(user = ADMIN)
    @JwtSecurity(claims = {@Claim(key = "sub", value = ADMIN)})
    void clubAdmin_cancelsAPendingInviteOfTheirClub() {
        String token = invite("cancelar@example.com", InviteKind.COACH, ADMIN);
        int inviteId = given().when().get("/api/admin/clubs/" + clubId + "/coaches")
                .then().statusCode(200).body("pendingInvites", hasSize(1)).extract().path("pendingInvites[0].id");

        given().when().delete("/api/admin/clubs/" + clubId + "/invites/" + inviteId).then().statusCode(204);

        given().when().get("/api/invites/" + token).then().statusCode(404);
        given().when().delete("/api/admin/clubs/" + clubId + "/invites/" + inviteId).then().statusCode(404);
    }

    @Test
    @TestSecurity(user = ADMIN)
    @JwtSecurity(claims = {@Claim(key = "sub", value = ADMIN)})
    void clubAdmin_cannotCancelAnInviteOfAnotherClub_norRemoveAdmins() {
        long own = clubId;
        long other = QuarkusTransaction.requiringNew().call(() -> fixtures.club("Regras Outro").getId());
        clubId = other;
        long inviteId = idOf(invite("de.outro@example.com", InviteKind.COACH, null));

        given().when().delete("/api/admin/clubs/" + other + "/invites/" + inviteId).then().statusCode(403);
        given().when().delete("/api/admin/clubs/" + own + "/invites/" + inviteId).then().statusCode(404);
        given().when().delete("/api/platform/clubs/" + other + "/invites/" + inviteId).then().statusCode(403);
        given().when().get("/api/platform/clubs/" + own + "/admins").then().statusCode(403);
        given().when().delete("/api/platform/clubs/" + own + "/admins/" + adminId).then().statusCode(403);
    }

    @Test
    @TestSecurity(user = PLATFORM)
    @JwtSecurity(claims = {@Claim(key = "sub", value = PLATFORM)})
    void platformAdmin_seesTheAdminsAndCancelsInvitesOfAnyClub() {
        long inviteId = idOf(invite("cancelar@example.com", InviteKind.CLUB_ADMIN, null));
        given().when().get("/api/platform/clubs/" + clubId + "/admins")
                .then().statusCode(200)
                .body("admins.userId", contains((int) adminId))
                .body("pendingInvites.id", contains((int) inviteId));

        given().when().delete("/api/platform/clubs/" + clubId + "/invites/" + inviteId).then().statusCode(204);

        given().when().get("/api/platform/clubs/" + clubId + "/admins")
                .then().statusCode(200).body("pendingInvites", empty());
        given().when().get("/api/platform/clubs/999999999/admins").then().statusCode(404);
    }

    // --- saída de admins e professores ---

    @Test
    @TestSecurity(user = PLATFORM)
    @JwtSecurity(claims = {@Claim(key = "sub", value = PLATFORM)})
    void removingAnAdmin_endsTheirAccessAndTheirPendingAdminInvites() {
        String spare = invite(ADMIN.toUpperCase() + "@example.com", InviteKind.CLUB_ADMIN, PLATFORM);
        String asCoach = invite(ADMIN + "@example.com", InviteKind.COACH, PLATFORM);
        given().when().delete("/api/platform/clubs/" + clubId + "/admins/" + adminId)
                .then().statusCode(422).body(containsString("único administrador"));
        QuarkusTransaction.requiringNew().run(() ->
                fixtures.admin(clubRepository.findById(clubId), fixtures.user(GUEST)));

        given().when().delete("/api/platform/clubs/" + clubId + "/admins/" + adminId).then().statusCode(204);

        assertFalse(isAdmin(adminId));
        assertTrue(isAdmin(guestId));
        given().when().get("/api/invites/" + spare).then().statusCode(404);
        given().when().get("/api/invites/" + asCoach).then().statusCode(200);
        given().when().delete("/api/platform/clubs/" + clubId + "/admins/" + adminId).then().statusCode(404);
    }

    @Test
    @TestSecurity(user = PLATFORM)
    @JwtSecurity(claims = {@Claim(key = "sub", value = PLATFORM)})
    void removingTheLastTwoAdminsAtOnce_leavesOne() throws Exception {
        QuarkusTransaction.requiringNew().run(() ->
                fixtures.admin(clubRepository.findById(clubId), fixtures.user(GUEST)));

        List<Integer> statuses = together(List.of(adminId, guestId).stream().<Callable<Integer>>map(userId -> () ->
                given().when().delete("/api/platform/clubs/" + clubId + "/admins/" + userId)
                        .then().extract().statusCode()).toList());

        assertEquals(List.of(204, 422), statuses.stream().sorted().toList());
    }

    @Test
    @TestSecurity(user = ADMIN)
    @JwtSecurity(claims = {@Claim(key = "sub", value = ADMIN)})
    void unlinkingACoach_endsTheirPendingCoachInvites() {
        long coachId = QuarkusTransaction.requiringNew().call(() -> {
            Coach coach = fixtures.coach(fixtures.user(GUEST));
            fixtures.link(clubRepository.findById(clubId), coach, null, null);
            return coach.getId();
        });
        String spare = invite(GUEST_EMAIL, InviteKind.COACH, ADMIN);
        String someoneElse = invite("outro.professor@example.com", InviteKind.COACH, ADMIN);

        given().when().delete("/api/admin/clubs/" + clubId + "/coaches/" + coachId).then().statusCode(200);
        given().when().get("/api/invites/" + spare).then().statusCode(200);
        given().when().delete("/api/admin/clubs/" + clubId + "/coaches/" + coachId + "?confirm=true")
                .then().statusCode(200);

        given().when().get("/api/invites/" + spare).then().statusCode(404);
        given().when().get("/api/invites/" + someoneElse).then().statusCode(200);
    }

    private ValidatableResponse accept(String token) {
        return given().when().post("/api/invites/" + token + "/accept").then();
    }

    private ValidatableResponse send(String route, String email) {
        return given().contentType(ContentType.JSON).body("{\"email\":\"" + email + "\"}")
                .when().post("/api/admin/clubs/" + clubId + "/" + route).then();
    }

    /** Dispara tudo de uma vez e devolve os resultados na ordem dos pedidos. */
    private static <T> List<T> together(List<Callable<T>> calls) throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(calls.size())) {
            List<T> results = new java.util.ArrayList<>();
            for (Future<T> result : pool.invokeAll(calls)) {
                results.add(result.get());
            }
            return results;
        }
    }

    private boolean isAdmin(long userId) {
        return QuarkusTransaction.requiringNew().call(() -> clubAdminRepository.isAdmin(clubId, userId));
    }

    private void seedIssued(int howMany, Duration ago) {
        QuarkusTransaction.requiringNew().run(() -> IntStream.range(0, howMany).forEach(i -> {
            Invite invite = Invite.create(sha256Hex(UUID.randomUUID().toString()), "antigo" + i + "@example.com",
                    InviteKind.COACH, clubRepository.findById(clubId), null, Instant.now().plus(Duration.ofDays(6)));
            invite.setRegistrationDate(Instant.now().minus(ago));
            invite.markExcluded();
            inviteRepository.persist(invite);
        }));
    }

    /** Grava um convite direto no banco e devolve o token cru; {@code inviter} nulo é um convite sem autor registrado. */
    private String invite(String email, InviteKind kind, String inviter) {
        String token = "tok-" + UUID.randomUUID();
        QuarkusTransaction.requiringNew().run(() -> inviteRepository.persist(Invite.create(sha256Hex(token), email, kind,
                clubRepository.findById(clubId), inviter == null ? null : fixtures.user(inviter),
                Instant.now().plus(Duration.ofDays(1)))));
        return token;
    }

    private long idOf(String token) {
        return QuarkusTransaction.requiringNew().call(() ->
                inviteRepository.findByTokenHash(sha256Hex(token)).orElseThrow().getId());
    }

    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
