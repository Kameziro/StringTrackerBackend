package br.com.stringtracker.resource;

import br.com.stringtracker.client.KeycloakAdminClient;
import br.com.stringtracker.client.KeycloakTokenClient;
import br.com.stringtracker.model.AccountTokenPurpose;
import br.com.stringtracker.model.DeviceToken;
import br.com.stringtracker.model.User;
import br.com.stringtracker.repository.AccountTokenRepository;
import br.com.stringtracker.repository.DeviceTokenRepository;
import br.com.stringtracker.repository.UserRepository;
import br.com.stringtracker.service.AuthService;
import br.com.stringtracker.support.AccountMailbox;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Confirmação do e-mail e nova senha pelas páginas da API. O Keycloak é simulado; o banco e a fila de e-mail, reais. */
@QuarkusTest
class AccountPageResourceTest {

    private static final String CONFIRMATION = "email-confirmation";
    private static final String RESET = "password-reset";
    private static final String RESENDER = "kc-account-resend";

    @Inject
    AuthService authService;

    @Inject
    UserRepository userRepository;

    @Inject
    AccountTokenRepository tokenRepository;

    @Inject
    DeviceTokenRepository deviceTokenRepository;

    @Inject
    EntityManager entityManager;

    @Inject
    AccountMailbox mailbox;

    private final AtomicBoolean calledInsideTransaction = new AtomicBoolean();
    private KeycloakAdminClient admin;
    private String keycloakId;
    private String email;

    @BeforeEach
    void mockKeycloak() {
        keycloakId = "kc-account-" + UUID.randomUUID();
        email = "conta." + UUID.randomUUID() + "@example.com";
        admin = mock(KeycloakAdminClient.class);
        KeycloakTokenClient tokens = mock(KeycloakTokenClient.class);
        when(admin.adminPasswordGrant(anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(call -> outsideTransaction(new KeycloakAdminClient.AdminTokenResponse("admin-token")));
        when(admin.createUser(anyString(), anyString(), any()))
                .thenAnswer(call -> outsideTransaction(Response.created(URI.create("http://kc/users/" + keycloakId)).build()));
        when(admin.resetPassword(anyString(), anyString(), anyString(), any()))
                .thenAnswer(call -> outsideTransaction(Response.noContent().build()));
        when(admin.endSessions(anyString(), anyString(), anyString()))
                .thenAnswer(call -> outsideTransaction(Response.noContent().build()));
        when(tokens.passwordGrant(anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(call -> outsideTransaction(new KeycloakTokenClient.TokenResponse(
                        fakeJwt(keycloakId), 300, "refresh-token", 1800, "Bearer")));
        QuarkusMock.installMockForType(admin, KeycloakAdminClient.class, RestClient.LITERAL);
        QuarkusMock.installMockForType(tokens, KeycloakTokenClient.class, RestClient.LITERAL);
    }

    private <T> T outsideTransaction(T result) {
        if (QuarkusTransaction.isActive()) {
            calledInsideTransaction.set(true);
        }
        return result;
    }

    @Test
    void register_createsAnUnconfirmedAccount_andSendsOneLink() {
        register();

        String token = mailbox.awaitToken(email, CONFIRMATION);

        assertFalse(user().isEmailVerified());
        verify(admin, never()).updateUser(anyString(), anyString(), anyString(), any());
        long stored = QuarkusTransaction.requiringNew().call(() -> tokenRepository.count("tokenHash", token));
        assertEquals(0, stored);
        assertEquals(1, mailbox.received(email, CONFIRMATION).size());
    }

    @Test
    void register_sendsThePasswordTogetherWithTheAccount() {
        register();

        // Em duas chamadas, uma falha entre elas deixaria uma conta sem senha, que ninguém consegue retomar.
        ArgumentCaptor<KeycloakAdminClient.CreateUserPayload> payload =
                ArgumentCaptor.forClass(KeycloakAdminClient.CreateUserPayload.class);
        verify(admin).createUser(anyString(), anyString(), payload.capture());
        assertEquals(List.of(KeycloakAdminClient.Credential.password("segredo1")), payload.getValue().credentials());
        verify(admin, never()).resetPassword(anyString(), anyString(), anyString(), any());
    }

    @Test
    void confirmation_survivesAProfileUpdateThatStartedBeforeIt() {
        register();
        String token = mailbox.awaitToken(email, CONFIRMATION);

        QuarkusTransaction.requiringNew().run(() -> {
            User loadedBefore = userRepository.findByEmail(email).orElseThrow();
            given().contentType(ContentType.URLENC).formParam("token", token)
                    .post("/api/auth/" + CONFIRMATION).then().statusCode(200);
            loadedBefore.setName("Ana Souza");
        });

        assertEquals("Ana Souza", user().getName());
        assertTrue(user().isEmailVerified());
    }

    @Test
    void newPassword_stopsPushesToTheDevicesOfTheClosedSessions() {
        register();
        long userId = user().getId();
        QuarkusTransaction.requiringNew().run(() -> deviceTokenRepository.persist(
                DeviceToken.create(userRepository.findById(userId), "ExponentPushToken[" + UUID.randomUUID() + "]", "ios")));
        requestRecovery(email);

        submitPassword(mailbox.awaitToken(email, RESET), "nova-senha", "nova-senha").statusCode(200);

        assertEquals(List.of(), QuarkusTransaction.requiringNew().call(() ->
                deviceTokenRepository.findByUserIds(List.of(userId))));
    }

    @Test
    void identityProviderCalls_neverRunInsideATransaction() {
        register();
        requestRecovery(email);
        submitPassword(mailbox.awaitToken(email, RESET), "nova-senha", "nova-senha").statusCode(200);

        assertFalse(calledInsideTransaction.get());
    }

    @Test
    void confirmation_openingTheLinkChangesNothing_andTheButtonWorksOnce() {
        register();
        String token = mailbox.awaitToken(email, CONFIRMATION);

        for (int i = 0; i < 2; i++) {
            open(CONFIRMATION, token).statusCode(200).body(containsString(email));
        }
        assertFalse(user().isEmailVerified());

        // Origin "null": é o que o navegador manda no formulário de uma página com Referrer-Policy no-referrer.
        given().contentType(ContentType.URLENC).header("Origin", "null").formParam("token", token)
                .post("/api/auth/" + CONFIRMATION).then().statusCode(200).body(containsString("E-mail confirmado"));
        assertTrue(user().isEmailVerified());
        given().contentType(ContentType.URLENC).formParam("token", token)
                .post("/api/auth/" + CONFIRMATION).then().statusCode(410);
        open(CONFIRMATION, token).statusCode(410);
    }

    @Test
    void confirmation_expiredLinkOrLinkOfAnotherKindOrAddress_isRefused() {
        register();
        String token = mailbox.awaitToken(email, CONFIRMATION);
        requestRecovery(email);
        String reset = mailbox.awaitToken(email, RESET);

        open(CONFIRMATION, reset).statusCode(410);
        open(RESET, token).statusCode(410);

        QuarkusTransaction.requiringNew().run(() ->
                userRepository.update("email = ?1 where keycloakId = ?2", "novo." + email, keycloakId));
        open(CONFIRMATION, token).statusCode(410);
        QuarkusTransaction.requiringNew().run(() ->
                userRepository.update("email = ?1 where keycloakId = ?2", email, keycloakId));
        open(CONFIRMATION, token).statusCode(200);
        long userId = user().getId();
        QuarkusTransaction.requiringNew().run(() ->
                tokenRepository.update("expiresAt = ?1 where user.id = ?2", Instant.now().minusSeconds(1), userId));
        open(CONFIRMATION, token).statusCode(410);
        assertFalse(user().isEmailVerified());
    }

    @Test
    void pages_escapeWhatComesFromTheUrl_andAreNotCachedOrFramed() {
        open(RESET, "\"><script>alert(1)</script>").statusCode(410).body(not(containsString("<script")));
        // O e-mail aceita caracteres de HTML; na página eles aparecem como texto.
        email = "o'brien&b." + UUID.randomUUID() + "@example.com";
        QuarkusTransaction.requiringNew().run(() -> persistUser(keycloakId, true));
        given().contentType(ContentType.URLENC).formParam("email", email)
                .post("/api/auth/password-recovery").then().statusCode(200).body(containsString("Confira seu e-mail"));
        open(RESET, mailbox.awaitToken(email, RESET)).statusCode(200)
                .body(containsString("o&#39;brien&amp;b."))
                .header("Content-Type", containsString("text/html"))
                .header("Cache-Control", "no-store")
                .header("Referrer-Policy", "no-referrer")
                .header("X-Frame-Options", "DENY")
                .header("Content-Security-Policy", containsString("default-src 'none'"))
                .header("Content-Security-Policy", containsString("frame-ancestors 'none'"));
    }

    @Test
    void recovery_answersTheSameWithOrWithoutAnAccount() {
        register();

        String known = requestRecovery(email);
        String unknown = requestRecovery("ninguem." + UUID.randomUUID() + "@example.com");

        assertEquals(known, unknown);
        mailbox.awaitToken(email, RESET);
        given().contentType(ContentType.JSON).body("{\"email\":\"sem-arroba\"}")
                .post("/api/auth/password-recovery").then().statusCode(400);
        given().contentType(ContentType.JSON).post("/api/auth/password-recovery").then().statusCode(400);
    }

    @Test
    void recovery_secondRequestRightAfterTheFirst_sendsNothing() throws InterruptedException {
        register();
        for (int i = 0; i < 4; i++) {
            requestRecovery(email);
        }
        mailbox.awaitToken(email, RESET);
        Thread.sleep(500);
        assertEquals(1, mailbox.received(email, RESET).size());
    }

    @Test
    void newPassword_changesItInTheIdentityProvider_endsSessions_andConfirmsTheEmail() {
        register();
        requestRecovery(email);
        String token = mailbox.awaitToken(email, RESET);
        open(RESET, token).statusCode(200);
        submitPassword(token, "curta", "curta").statusCode(400);
        submitPassword(token, "nova-senha", "outra-senha").statusCode(400).body(containsString("não são iguais"));
        verify(admin, never()).resetPassword(anyString(), anyString(), anyString(), any());

        submitPassword(token, "nova-senha", "nova-senha").statusCode(200).body(containsString("Senha alterada"));

        verify(admin).resetPassword(anyString(), eq(keycloakId), anyString(),
                eq(KeycloakAdminClient.Credential.password("nova-senha")));
        verify(admin).endSessions(anyString(), eq(keycloakId), anyString());
        verify(admin, never()).updateUser(anyString(), anyString(), anyString(), any());
        assertTrue(user().isEmailVerified());
        submitPassword(token, "terceira-senha", "terceira-senha").statusCode(410);
    }

    @Test
    void newPassword_identityProviderDown_keepsTheLinkUsable() {
        register();
        requestRecovery(email);
        String token = mailbox.awaitToken(email, RESET);
        when(admin.endSessions(anyString(), anyString(), anyString()))
                .thenThrow(new ProcessingException("keycloak fora do ar"))
                .thenAnswer(call -> Response.noContent().build());

        submitPassword(token, "nova-senha", "nova-senha").statusCode(502);
        assertFalse(user().isEmailVerified());
        submitPassword(token, "nova-senha", "nova-senha").statusCode(200);
    }

    @Test
    void newPassword_deactivatedAccount_isRefused() {
        register();
        requestRecovery(email);
        String token = mailbox.awaitToken(email, RESET);
        QuarkusTransaction.requiringNew().run(() -> userRepository.update("active = false where keycloakId = ?1", keycloakId));

        open(RESET, token).statusCode(410);
        submitPassword(token, "nova-senha", "nova-senha").statusCode(410);
        verify(admin, never()).endSessions(anyString(), anyString(), anyString());
    }

    @Test
    void login_olderAccount_receivesTheLinkOnlyOnce() throws InterruptedException {
        QuarkusTransaction.requiringNew().run(() -> persistUser(keycloakId, false));

        authService.login(email, "segredo1");
        mailbox.awaitToken(email, CONFIRMATION);
        Thread.sleep(300);
        QuarkusTransaction.requiringNew().run(() -> tokenRepository.update(
                "registrationDate = ?1, expiresAt = ?1 where user.id = ?2",
                Instant.now().minus(30, ChronoUnit.DAYS), user().getId()));
        authService.login(email, "segredo1");
        Thread.sleep(500);

        assertEquals(1, mailbox.received(email, CONFIRMATION).size());
    }

    @Test
    @TestSecurity(user = RESENDER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = RESENDER)})
    void resend_waitsBetweenLinks_andStopsOnceConfirmed() {
        QuarkusTransaction.requiringNew().run(() -> persistUser(RESENDER, true));
        given().get("/api/me/profile").then().statusCode(200).body("emailVerified", equalTo(false));

        resend().statusCode(202);
        String token = mailbox.awaitToken(email, CONFIRMATION);
        resend().statusCode(429);

        given().contentType(ContentType.URLENC).formParam("token", token)
                .post("/api/auth/" + CONFIRMATION).then().statusCode(200);
        resend().statusCode(204);
        given().get("/api/me/profile").then().statusCode(200).body("emailVerified", equalTo(true));
    }

    @Test
    void resend_withoutLogin_isRefused() {
        resend().statusCode(401);
        verifyNoInteractions(admin);
    }

    @Test
    void newAccounts_requireTheConfirmationByDefaultInTheDatabase() {
        String key = "kc-default-" + UUID.randomUUID();
        Object required = QuarkusTransaction.requiringNew().call(() -> {
            entityManager.createNativeQuery("insert into users (keycloak_id, name, email, active, registration_date, "
                    + "update_date) values (?1, 'Padrão', ?1, true, now(), now())").setParameter(1, key).executeUpdate();
            return entityManager.createNativeQuery("select email_verification_required from users where keycloak_id = ?1")
                    .setParameter(1, key).getSingleResult();
        });
        assertEquals(true, required);
    }

    private void register() {
        authService.register(email, "segredo1", "Ana Silva", 3, 1L);
    }

    private void persistUser(String id, boolean confirmationRequired) {
        User user = new User();
        user.setKeycloakId(id);
        user.setEmail(email);
        user.setName("Ana Silva");
        user.setEmailVerificationRequired(confirmationRequired);
        userRepository.persist(user);
    }

    private User user() {
        return QuarkusTransaction.requiringNew().call(() -> userRepository.findByEmail(email).orElseThrow());
    }

    private String requestRecovery(String address) {
        return given().contentType(ContentType.JSON).body("{\"email\":\"" + address + "\"}")
                .post("/api/auth/password-recovery").then().statusCode(202).extract().asString();
    }

    private ValidatableResponse open(String page, String token) {
        return given().queryParam("token", token).get("/api/auth/" + page).then();
    }

    private ValidatableResponse submitPassword(String token, String password, String confirmation) {
        return given().contentType(ContentType.URLENC).formParam("token", token)
                .formParam("password", password).formParam("confirmation", confirmation)
                .post("/api/auth/" + RESET).then();
    }

    private ValidatableResponse resend() {
        return given().post("/api/me/email-confirmation").then();
    }

    private static String fakeJwt(String subject) {
        return "e30." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("{\"sub\":\"" + subject + "\"}").getBytes(StandardCharsets.UTF_8)) + ".assinatura";
    }
}
