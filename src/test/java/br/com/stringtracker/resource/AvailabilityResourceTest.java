package br.com.stringtracker.resource;

import br.com.stringtracker.support.ScheduleFixtures;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class AvailabilityResourceTest {

    private static final String PLAYER = "kc-availability-player";

    @Inject
    ScheduleFixtures fixtures;

    @Inject
    EntityManagerFactory entityManagerFactory;

    private long[] clubs(int count) {
        return QuarkusTransaction.requiringNew()
                .call(() -> IntStream.range(0, count).mapToLong(i -> fixtures.club("Disponivel").getId()).toArray());
    }

    private static String slot(Object clubId) {
        return "{\"dayOfWeek\":1,\"startTime\":\"08:00\",\"endTime\":\"10:00\",\"clubId\":%s}".formatted(clubId);
    }

    private static ValidatableResponse put(List<String> slots) {
        return given().contentType(ContentType.JSON).body("{\"slots\":[%s]}".formatted(String.join(",", slots)))
                .when().put("/api/me/availability").then();
    }

    @Test
    @TestSecurity(user = PLAYER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = PLAYER)})
    void fiftySlotsAreAccepted_andOneMoreIsRefusedWithoutChangingAnything() {
        put(IntStream.range(0, 50).mapToObj(i -> slot(null)).toList()).statusCode(200).body("$", hasSize(50));

        put(IntStream.range(0, 51).mapToObj(i -> slot(null)).toList()).statusCode(400);

        given().when().get("/api/me/availability").then().statusCode(200).body("$", hasSize(50));
    }

    @Test
    @TestSecurity(user = PLAYER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = PLAYER)})
    void slotsKeepTheirClubs_whichAreReadInOneQuery() {
        long[] ids = clubs(8);
        put(List.of(slot(ids[0]), slot(ids[1]), slot(null))).statusCode(200)
                .body("clubId", containsInAnyOrder((int) ids[0], (int) ids[1], null));

        List<String> withoutClub = IntStream.range(0, 8).mapToObj(i -> slot(null)).toList();
        List<String> withClubs = LongStream.of(ids).mapToObj(AvailabilityResourceTest::slot).toList();
        assertEquals(statementsOf(withoutClub) + 1, statementsOf(withClubs));
    }

    @Test
    @TestSecurity(user = PLAYER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = PLAYER)})
    void unknownOrInactiveClub_returns404_andANullSlotReturns400() {
        long inactive = QuarkusTransaction.requiringNew().call(() -> {
            var club = fixtures.club("Desativado");
            club.setActive(false);
            return club.getId();
        });

        put(List.of(slot(clubs(1)[0]), slot(inactive))).statusCode(404).body(equalTo("Club not found"));
        put(List.of(slot(999999999))).statusCode(404);
        put(List.of(slot(null), "null")).statusCode(400);
    }

    private long statementsOf(List<String> slots) {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        put(slots).statusCode(200);
        return statistics.getPrepareStatementCount();
    }
}
