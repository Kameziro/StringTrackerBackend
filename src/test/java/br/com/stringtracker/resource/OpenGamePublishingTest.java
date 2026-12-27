package br.com.stringtracker.resource;

import br.com.stringtracker.model.Club;
import br.com.stringtracker.model.GameInterest;
import br.com.stringtracker.model.GroupMember;
import br.com.stringtracker.model.OpenGame;
import br.com.stringtracker.model.OpenGameStatus;
import br.com.stringtracker.model.PlayerGroup;
import br.com.stringtracker.model.User;
import br.com.stringtracker.repository.CityRepository;
import br.com.stringtracker.repository.ClubRepository;
import br.com.stringtracker.repository.GameInterestRepository;
import br.com.stringtracker.repository.GroupMemberRepository;
import br.com.stringtracker.repository.OpenGameRepository;
import br.com.stringtracker.repository.PlayerGroupRepository;
import br.com.stringtracker.service.ExpoPushService;
import br.com.stringtracker.support.ScheduleFixtures;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

/** Publicar um jogo (lugar, aviso e limites) e quem consegue ver o que foi publicado. */
@QuarkusTest
@TestSecurity(user = OpenGamePublishingTest.ME)
@JwtSecurity(claims = {@Claim(key = "sub", value = OpenGamePublishingTest.ME)})
class OpenGamePublishingTest {

    static final String ME = "kc-publish-me";
    private static final String NEIGHBOR = "kc-publish-neighbor";
    private static final String FAR_AWAY = "kc-publish-far-away";

    /** Categoria usada só por este teste nesta cidade, para a lista de abertos não trazer jogos de outros. */
    private static final int CATEGORY = 2;
    private static final long CITY_ID = 5564L;
    private static final long OTHER_CITY_ID = 5563L;

    @Inject
    ScheduleFixtures fixtures;

    @Inject
    CityRepository cityRepository;

    @Inject
    ClubRepository clubRepository;

    @Inject
    OpenGameRepository gameRepository;

    @Inject
    GameInterestRepository interestRepository;

    @Inject
    PlayerGroupRepository groupRepository;

    @Inject
    GroupMemberRepository memberRepository;

    @Inject
    EntityManagerFactory entityManagerFactory;

    private ExpoPushService push;

    @BeforeEach
    void seed() {
        push = Mockito.mock(ExpoPushService.class);
        Mockito.when(push.gameData(anyLong())).thenReturn(Map.of("gameId", "1"));
        QuarkusMock.installMockForType(push, ExpoPushService.class);
        QuarkusTransaction.requiringNew().run(() -> {
            player(ME, CITY_ID);
            player(NEIGHBOR, CITY_ID);
            player(FAR_AWAY, OTHER_CITY_ID);
            // Os jogos dos outros testes contam nos limites do organizador e aparecem na lista.
            gameRepository.update("status = ?1, registrationDate = ?2 where organizer.id in ?3", OpenGameStatus.CANCELLED,
                    Instant.now().minus(Duration.ofDays(30)),
                    List.of(fixtures.user(ME).getId(), fixtures.user(NEIGHBOR).getId(), fixtures.user(FAR_AWAY).getId()));
        });
    }

    private User player(String keycloakId, long cityId) {
        User user = fixtures.user(keycloakId);
        user.setCategory(CATEGORY);
        user.setCity(cityRepository.findById(cityId));
        return user;
    }

    private static Instant tomorrow() {
        return Instant.now().plus(Duration.ofDays(1)).truncatedTo(ChronoUnit.SECONDS);
    }

    private static ValidatableResponse publish(String place, Instant startsAt, Duration duration, Long groupId) {
        return given().contentType(ContentType.JSON).body("""
                        {"place":"%s","startsAt":"%s","endsAt":"%s","category":%d,"groupId":%s}
                        """.formatted(place, startsAt, startsAt.plus(duration), CATEGORY, groupId))
                .when().post("/api/games").then();
    }

    private static ValidatableResponse publish(String place) {
        return publish(place, tomorrow(), Duration.ofHours(2), null);
    }

    private long game(String organizer, OpenGameStatus status, Instant startsAt, PlayerGroup group, String... players) {
        return QuarkusTransaction.requiringNew().call(() -> {
            OpenGame game = OpenGame.create(fixtures.user(organizer), null, "Quadra", startsAt,
                    startsAt.plus(Duration.ofHours(2)), CATEGORY, 4, group);
            game.setStatus(status);
            gameRepository.persist(game);
            for (String player : players) {
                interestRepository.persist(GameInterest.create(game, fixtures.user(player)));
            }
            return game.getId();
        });
    }

    private static ValidatableResponse open(long gameId) {
        return given().when().get("/api/games/" + gameId).then();
    }

    private String pushText() {
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(push).notifyUsers(any(), eq("Jogo aberto"), body.capture(), any());
        return body.getValue();
    }

    // Lugar

    @Test
    void aTypedPlace_staysOnTheGame_andIsNotAClub() {
        String place = "Quadra do Zé " + UUID.randomUUID();

        publish("  " + place + " ").statusCode(201)
                .body("clubName", equalTo(place))
                .body("clubId", nullValue());

        given().when().get("/api/clubs").then().statusCode(200).body("name", not(hasItem(place)));
        assertTrue(QuarkusTransaction.requiringNew().call(() ->
                clubRepository.findByNameIgnoreCase(place).isEmpty()));
    }

    @Test
    void theNameOfARegisteredClub_linksTheGameToIt() {
        Club club = QuarkusTransaction.requiringNew().call(() -> fixtures.club("Clube Cadastrado", CITY_ID));

        publish(club.getName().toUpperCase(Locale.ROOT)).statusCode(201)
                .body("clubId", equalTo(club.getId().intValue()))
                .body("clubName", equalTo(club.getName()));

        assertTrue(pushText().contains(club.getName()));
    }

    @Test
    void aClubWithoutACity_isNotLinked() {
        Club club = QuarkusTransaction.requiringNew().call(() -> fixtures.club("Sem Cidade"));

        publish(club.getName()).statusCode(201)
                .body("clubId", nullValue())
                .body("clubName", equalTo(club.getName()));
    }

    @Test
    void clubsArePaged_byName() {
        QuarkusTransaction.requiringNew().run(() -> {
            fixtures.club("Paginado", CITY_ID);
            fixtures.club("Paginado", CITY_ID);
        });
        List<Integer> firstTwo = given().when().get("/api/clubs?size=2").then().statusCode(200)
                .extract().jsonPath().getList("id");
        assertEquals(2, firstTwo.size());
        given().when().get("/api/clubs?page=1&size=1").then().statusCode(200).body("id", contains(firstTwo.get(1)));
        given().when().get("/api/clubs?size=201").then().statusCode(400);
    }

    // Aviso

    @Test
    void theNewGamePush_carriesNothingTypedByUsers() {
        long groupId = QuarkusTransaction.requiringNew().call(() -> {
            PlayerGroup group = PlayerGroup.create("Texto do grupo " + UUID.randomUUID(), fixtures.user(ME));
            groupRepository.persist(group);
            memberRepository.persist(GroupMember.create(group, fixtures.user(ME)));
            memberRepository.persist(GroupMember.create(group, fixtures.user(NEIGHBOR)));
            return group.getId();
        });

        publish("Texto do lugar", tomorrow(), Duration.ofHours(2), groupId).statusCode(201);

        String city = QuarkusTransaction.requiringNew().call(() -> cityRepository.findById(CITY_ID).getName());
        String text = pushText();
        assertTrue(text.startsWith("No seu grupo · 2ª categoria · " + city + " · "), text);
        for (String typed : List.of("Texto", ME)) {
            assertFalse(text.contains(typed), text);
        }
    }

    @Test
    void namesInPushesToWhoIsInTheGame_areShortAndOnASingleLine() {
        long gameId = game(NEIGHBOR, OpenGameStatus.OPEN, tomorrow(), null);
        QuarkusTransaction.requiringNew().run(() -> fixtures.user(ME).setName("Ana\n\u2028 Lima " + "x".repeat(200)));
        try {
            given().contentType(ContentType.JSON).when().post("/api/games/%d/interest".formatted(gameId))
                    .then().statusCode(200);
        } finally {
            QuarkusTransaction.requiringNew().run(() -> fixtures.user(ME).setName(ME));
        }

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(push).notifyUser(anyLong(), eq("Interesse no seu jogo"), body.capture(), any());
        assertTrue(body.getValue().startsWith("Ana Lima xxx"), body.getValue());
        assertTrue(body.getValue().endsWith("x… quer jogar"), body.getValue());
        assertEquals(60 + " quer jogar".length(), body.getValue().length());
    }

    // Limites

    @Test
    void theOrganizerHasAtMostFiveOpenGames_andCancellingMakesRoom() {
        int first = publish("Quadra").statusCode(201).extract().jsonPath().getInt("id");
        for (int i = 0; i < 4; i++) {
            publish("Quadra").statusCode(201);
        }
        publish("Quadra").statusCode(422).body(containsString("5 jogos abertos"));

        given().contentType(ContentType.JSON).when().post("/api/games/%d/cancel".formatted(first)).then().statusCode(200);

        publish("Quadra").statusCode(201);
    }

    @Test
    void cancelledGamesCount_inTheDailyLimit() {
        for (int i = 0; i < 10; i++) {
            int id = publish("Quadra").statusCode(201).extract().jsonPath().getInt("id");
            given().contentType(ContentType.JSON).when().post("/api/games/%d/cancel".formatted(id)).then().statusCode(200);
        }

        publish("Quadra").statusCode(422).body(containsString("24 horas"));
    }

    @Test
    void datesInThePast_tooFarAway_orTooLong_areRefused() {
        publish("Quadra", Instant.now().minusSeconds(60), Duration.ofHours(2), null).statusCode(400);
        publish("Quadra", Instant.now().plus(Duration.ofDays(181)), Duration.ofHours(2), null).statusCode(400);
        publish("Quadra", tomorrow(), Duration.ofHours(25), null).statusCode(400);
    }

    // Quem vê

    @Test
    void theAudienceOpensTheGame_evenWhenItIsNoLongerInTheList() {
        for (OpenGameStatus status : OpenGameStatus.values()) {
            open(game(NEIGHBOR, status, tomorrow(), null)).statusCode(200);
        }
    }

    @Test
    void outsideTheOpenList_onlyWhoTakesPartSeesTheNamesOfThePlayers() {
        open(game(NEIGHBOR, OpenGameStatus.OPEN, tomorrow(), null, FAR_AWAY)).statusCode(200)
                .body("interests.userName", contains(FAR_AWAY));

        for (OpenGameStatus status : List.of(OpenGameStatus.FULL, OpenGameStatus.CONFIRMED)) {
            long gameId = game(NEIGHBOR, status, tomorrow(), null, FAR_AWAY);
            open(gameId).statusCode(200).body("interests", hasSize(0)).body("interestedCount", equalTo(1));
            given().when().post("/api/games/%d/decline".formatted(gameId)).then().statusCode(200)
                    .body("interests", hasSize(0));
            open(game(NEIGHBOR, status, tomorrow(), null, FAR_AWAY, ME)).body("interests", hasSize(2));
        }
        open(game(NEIGHBOR, OpenGameStatus.OPEN, Instant.now().minusSeconds(60), null, FAR_AWAY)).statusCode(200)
                .body("interests", hasSize(0));
    }

    @Test
    void theGameStaysInItsCity_whenTheOrganizerMoves() {
        long gameId = game(NEIGHBOR, OpenGameStatus.OPEN, tomorrow(), null);
        QuarkusTransaction.requiringNew().run(() -> player(NEIGHBOR, OTHER_CITY_ID));

        open(gameId).statusCode(200);
        given().when().get("/api/games").then().statusCode(200).body("id", hasItem((int) gameId));
        given().contentType(ContentType.JSON).when().post("/api/games/%d/interest".formatted(gameId))
                .then().statusCode(200);
    }

    @Test
    void whoIsNeitherInTheGameNorInItsAudience_gets404() {
        long gameId = game(FAR_AWAY, OpenGameStatus.OPEN, tomorrow(), null);

        open(gameId).statusCode(404);
        // Recusar também devolve o jogo, então segue a mesma regra.
        given().when().post("/api/games/%d/decline".formatted(gameId)).then().statusCode(404);
        open(gameId).statusCode(404);

        long mine = game(FAR_AWAY, OpenGameStatus.CONFIRMED, tomorrow(), null, ME);
        open(mine).statusCode(200);
    }

    @Test
    void aGroupGame_isOnlyForTheMembers() {
        PlayerGroup group = QuarkusTransaction.requiringNew().call(() -> {
            PlayerGroup created = PlayerGroup.create("Fechado " + UUID.randomUUID(), fixtures.user(NEIGHBOR));
            groupRepository.persist(created);
            return created;
        });
        long gameId = game(NEIGHBOR, OpenGameStatus.OPEN, tomorrow(), group);
        open(gameId).statusCode(404);

        given().contentType(ContentType.JSON).when().post("/api/groups/%d/join".formatted(group.getId()))
                .then().statusCode(200);

        open(gameId).statusCode(200);
    }

    @Test
    void aGameThatEnded_isOnlyForWhoWasInIt() {
        Instant lastWeek = Instant.now().minus(Duration.ofDays(7));

        open(game(NEIGHBOR, OpenGameStatus.CONFIRMED, lastWeek, null)).statusCode(404);
        open(game(NEIGHBOR, OpenGameStatus.CONFIRMED, lastWeek, null, ME)).statusCode(200);
        open(game(ME, OpenGameStatus.CONFIRMED, lastWeek, null)).statusCode(200);
    }

    // Listas

    @Test
    void listsArePaged_withAFixedNumberOfQueries() {
        long[] ids = new long[6];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = game(NEIGHBOR, OpenGameStatus.OPEN, tomorrow().plus(Duration.ofHours(i)), null, ME, FAR_AWAY);
        }

        given().when().get("/api/games?page=1&size=4").then().statusCode(200)
                .body("id", contains((int) ids[4], (int) ids[5]))
                .body("interestedCount", contains(2, 2))
                .body("[0].interests.userName", contains(ME, FAR_AWAY));
        given().when().get("/api/games?mine=true&size=2").then().statusCode(200).body("size()", equalTo(2));
        given().when().get("/api/games?size=101").then().statusCode(400);
        for (String list : List.of("/api/games?size=", "/api/games?mine=true&size=")) {
            assertEquals(queries(list + 1), queries(list + 6), list);
        }
    }

    private long queries(String url) {
        var statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        long before = statistics.getPrepareStatementCount();
        given().when().get(url).then().statusCode(200);
        return statistics.getPrepareStatementCount() - before;
    }
}
