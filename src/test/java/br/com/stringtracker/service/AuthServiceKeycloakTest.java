package br.com.stringtracker.service;

import br.com.stringtracker.dto.LoginResponse;
import br.com.stringtracker.model.User;
import br.com.stringtracker.repository.UserRepository;
import br.com.stringtracker.support.AccountMailbox;
import br.com.stringtracker.support.KeycloakResource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.builder.RequestSpecBuilder;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Login, cadastro e nova senha contra o Keycloak de verdade: o que ele aceita e recusa não dá para simular. */
@QuarkusTest
@QuarkusTestResource(value = KeycloakResource.class, restrictToAnnotatedClass = true)
class AuthServiceKeycloakTest {

    private static final String PASSWORD = "segredo1";

    @Inject
    AuthService authService;

    @Inject
    AccountEmailService accountEmails;

    @Inject
    UserRepository userRepository;

    @Inject
    AccountMailbox mailbox;

    @ConfigProperty(name = "quarkus.rest-client.keycloak-admin.url")
    String keycloakUrl;

    @ConfigProperty(name = "auth.keycloak.admin-username")
    String adminUsername;

    @ConfigProperty(name = "auth.keycloak.admin-password")
    String adminPassword;

    private String email;
    private String adminToken;

    @BeforeEach
    void newEmail() {
        email = "kc." + UUID.randomUUID() + "@example.com";
    }

    @Test
    void newAccount_logsInWithTheEmailStillUnconfirmed() {
        LoginResponse tokens = authService.register(email.toUpperCase(), PASSWORD, "Ana Silva", 3, 1L);

        assertFalse(tokens.getAccessToken().isBlank());
        assertFalse(authService.login(email, PASSWORD).getAccessToken().isBlank());
        JsonPath account = account();
        assertFalse(account.getBoolean("emailVerified"));
        assertEquals("Ana", account.getString("firstName"));
        assertEquals("Silva", account.getString("lastName"));
        assertFalse(localUser().isEmailVerified());
    }

    @Test
    void login_completesOnlyTheMissingName() {
        createAccount("""
                {"username":"%1$s","email":"%1$s","enabled":true,"emailVerified":false,"firstName":"Antigo"}""");

        assertNotNull(authService.login(email, PASSWORD).getAccessToken());

        JsonPath account = account();
        assertEquals("Antigo", account.getString("firstName"));
        assertFalse(account.getString("lastName").isBlank());
        assertEquals(email, account.getString("email"));
        assertFalse(account.getBoolean("emailVerified"));
        assertEquals(List.of(), account.getList("requiredActions"));
    }

    @Test
    void login_keepsAPendingPasswordChange() {
        createAccount("""
                {"username":"%1$s","email":"%1$s","enabled":true,"firstName":"Ana","lastName":"Silva",
                 "requiredActions":["UPDATE_PASSWORD"]}""");

        assertThrows(InvalidCredentialsException.class, () -> authService.login(email, PASSWORD));

        assertEquals(List.of("UPDATE_PASSWORD"), account().getList("requiredActions"));
    }

    @Test
    void login_withAMissingName_stillKeepsAPendingPasswordChange() {
        createAccount("""
                {"username":"%1$s","email":"%1$s","enabled":true,"firstName":"Ana",
                 "requiredActions":["UPDATE_PASSWORD","VERIFY_PROFILE"]}""");

        assertThrows(InvalidCredentialsException.class, () -> authService.login(email, PASSWORD));

        assertEquals(List.of("UPDATE_PASSWORD"), account().getList("requiredActions"));
    }

    @Test
    void register_overAnExistingAccount_withTheWrongPassword_changesNothing() {
        createAccount("""
                {"username":"%1$s","email":"%1$s","enabled":true,"firstName":"Dona"}""");

        assertThrows(UserAlreadyExistsException.class,
                () -> authService.register(email, "outra-senha", "Outra Pessoa", 3, 1L));

        assertEquals("Dona", account().getString("firstName"));
        assertNull(account().getString("lastName"));
    }

    @Test
    void register_overAnInterruptedOne_withTheRightPassword_resumesIt() {
        createAccount("""
                {"username":"%1$s","email":"%1$s","enabled":true}""");

        assertNotNull(authService.register(email, PASSWORD, "Ana Silva", 3, 1L).getAccessToken());

        assertEquals("Silva", account().getString("lastName"));
        assertEquals("Ana Silva", localUser().getName());
    }

    @Test
    void register_overADisabledAccount_doesNotEnableIt() {
        createAccount("""
                {"username":"%1$s","email":"%1$s","enabled":false}""");

        assertThrows(UserAlreadyExistsException.class,
                () -> authService.register(email, PASSWORD, "Ana Silva", 3, 1L));

        assertFalse(account().getBoolean("enabled"));
        assertTrue(userRepository.findByEmail(email).isEmpty());
    }

    @Test
    void newPassword_endsTheOpenSessions_andConfirmsTheEmail() {
        LoginResponse before = authService.register(email, PASSWORD, "Ana Silva", 3, 1L);

        assertTrue(authService.resetPassword(resetToken(), "nova-senha"));

        assertThrows(InvalidCredentialsException.class, () -> authService.refresh(before.getRefreshToken()));
        assertThrows(InvalidCredentialsException.class, () -> authService.login(email, PASSWORD));
        assertNotNull(authService.login(email, "nova-senha").getAccessToken());
        assertTrue(localUser().isEmailVerified());
    }

    @Test
    void newPassword_doesNotEnableADisabledAccount() {
        authService.register(email, PASSWORD, "Ana Silva", 3, 1L);
        admin().body("{\"enabled\":false}").put("/users/" + account().getString("id")).then().statusCode(204);

        assertTrue(authService.resetPassword(resetToken(), "nova-senha"));

        assertFalse(account().getBoolean("enabled"));
        assertThrows(InvalidCredentialsException.class, () -> authService.login(email, "nova-senha"));
    }

    private String resetToken() {
        accountEmails.requestPasswordReset(email);
        return mailbox.awaitToken(email, "password-reset");
    }

    private User localUser() {
        return QuarkusTransaction.requiringNew().call(() -> userRepository.findByEmail(email).orElseThrow());
    }

    /** Conta que já existe no Keycloak, sem perfil local. */
    private void createAccount(String json) {
        admin().body(json.formatted(email)).post("/users").then().statusCode(201);
        String id = account().getString("id");
        String actions = account().getList("requiredActions", String.class).stream()
                .map(action -> "\"" + action + "\"").toList().toString();
        admin().body("{\"type\":\"password\",\"value\":\"" + PASSWORD + "\",\"temporary\":false}")
                .put("/users/" + id + "/reset-password").then().statusCode(204);
        // Definir a senha tira a ação de trocá-la: volta a pendência que o teste pediu.
        admin().body("{\"requiredActions\":" + actions + "}").put("/users/" + id).then().statusCode(204);
    }

    private JsonPath account() {
        String id = admin().queryParam("username", email).queryParam("exact", true).get("/users")
                .then().statusCode(200).extract().path("[0].id");
        return admin().get("/users/" + id).then().statusCode(200).extract().jsonPath();
    }

    private RequestSpecification admin() {
        if (adminToken == null) {
            adminToken = fetchAdminToken();
        }
        return RestAssured.given()
                .spec(new RequestSpecBuilder().setBaseUri(keycloakUrl).setBasePath("/admin/realms/stringtracker").build())
                .header("Authorization", "Bearer " + adminToken)
                .contentType(ContentType.JSON);
    }

    private String fetchAdminToken() {
        return RestAssured.given().spec(new RequestSpecBuilder().setBaseUri(keycloakUrl).build())
                .contentType(ContentType.URLENC)
                .formParam("grant_type", "password").formParam("client_id", "admin-cli")
                .formParam("username", adminUsername).formParam("password", adminPassword)
                .post("/realms/master/protocol/openid-connect/token")
                .then().statusCode(200).extract().path("access_token");
    }
}
