package br.com.stringtracker.resource;

import br.com.stringtracker.model.DeviceToken;
import br.com.stringtracker.repository.DeviceTokenRepository;
import br.com.stringtracker.support.ScheduleFixtures;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestSecurity(user = DeviceTokenResourceTest.USER)
@JwtSecurity(claims = {@Claim(key = "sub", value = DeviceTokenResourceTest.USER),
        @Claim(key = "email", value = "device.token@example.com"), @Claim(key = "name", value = "Aparelho")})
class DeviceTokenResourceTest {

    static final String USER = "kc-device-token";

    @Inject
    DeviceTokenRepository repository;

    @Inject
    ScheduleFixtures fixtures;

    private static String token() {
        return "ExponentPushToken[" + UUID.randomUUID() + "]";
    }

    private static int register(String token, String platform) {
        return given().contentType(ContentType.JSON)
                .body("{\"expoPushToken\":\"%s\",\"platform\":\"%s\"}".formatted(token, platform))
                .when().post("/api/me/device-token").statusCode();
    }

    private static int remove(String token) {
        return given().contentType(ContentType.JSON).body("{\"expoPushToken\":\"%s\"}".formatted(token))
                .when().delete("/api/me/device-token").statusCode();
    }

    private boolean isActive(String token) {
        return QuarkusTransaction.requiringNew().call(() -> repository.findByToken(token).isPresent());
    }

    @ParameterizedTest
    @CsvSource({
            "ExponentPushToken[abcDEF123_-xyz], ios, 204",
            "ExpoPushToken[abcDEF123_-xyz], android, 204",
            "qualquer texto, ios, 400",
            "ExponentPushToken[], ios, 400",
            "ExponentPushToken[a b], ios, 400",
            "ExponentPushToken[abc]x, ios, 400",
            "ExponentPushToken[abcDEF123_-xyz], geladeira, 400",
    })
    void onlyExpoTokensOfKnownPlatforms_areAccepted(String token, String platform, int status) {
        assertEquals(status, register(token, platform));
    }

    @Test
    void registeringMoreThanTenDevices_dropsTheOneSeenLongestAgo() {
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tokens.add(token());
            register(tokens.get(i), "ios");
        }
        // O primeiro aparelho abriu o app de novo: deixa de ser o mais antigo.
        register(tokens.get(0), "ios");
        register(token(), "ios");

        assertTrue(isActive(tokens.get(0)));
        assertFalse(isActive(tokens.get(1)));
        assertTrue(isActive(tokens.get(2)));
        assertEquals(10, (int) QuarkusTransaction.requiringNew().call(() ->
                repository.findByUser(fixtures.user(USER)).size()));
    }

    @Test
    void removingTheToken_isIdempotent_andTheDeviceCanRegisterAgain() {
        String token = token();
        register(token, "ios");

        assertEquals(204, remove(token));
        assertFalse(isActive(token));
        assertEquals(204, remove(token));

        assertEquals(204, register(token, "ios"));
        assertTrue(isActive(token));
    }

    @Test
    void removingSomeoneElsesToken_changesNothing() {
        String token = token();
        QuarkusTransaction.requiringNew().run(() ->
                repository.persist(DeviceToken.create(fixtures.user("kc-device-token-other"), token, "ios")));

        assertEquals(204, remove(token));

        assertTrue(isActive(token));
    }

    @Test
    void removingWithoutAToken_returns400() {
        assertEquals(400, remove(" "));
        assertEquals(400, given().contentType(ContentType.JSON).when().delete("/api/me/device-token").statusCode());
    }
}
