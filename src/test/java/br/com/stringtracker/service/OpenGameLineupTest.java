package br.com.stringtracker.service;

import br.com.stringtracker.dto.OpenGameResponse;
import br.com.stringtracker.model.Club;
import br.com.stringtracker.model.GameInterestStatus;
import br.com.stringtracker.model.OpenGame;
import br.com.stringtracker.model.OpenGameStatus;
import br.com.stringtracker.model.User;
import br.com.stringtracker.repository.CityRepository;
import br.com.stringtracker.repository.ClubRepository;
import br.com.stringtracker.repository.GameInterestRepository;
import br.com.stringtracker.repository.OpenGameRepository;
import br.com.stringtracker.repository.UserRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Montagem do time de um jogo aberto: entrar, sair, confirmar e recompor depois de uma desistência. */
@QuarkusTest
class OpenGameLineupTest {

    private static final long CITY_ID = 5565L;
    private static final String ORG = "kc-lineup-org";
    private static final String ANA = "kc-lineup-ana";
    private static final String BRUNO = "kc-lineup-bruno";
    private static final String CAIO = "kc-lineup-caio";
    private static final String DUDA = "kc-lineup-duda";

    @Inject
    OpenGameService service;

    @Inject
    UserRepository userRepository;

    @Inject
    CityRepository cityRepository;

    @Inject
    ClubRepository clubRepository;

    @Inject
    OpenGameRepository openGameRepository;

    @Inject
    GameInterestRepository gameInterestRepository;

    private ExpoPushService push;

    @BeforeEach
    void setUp() {
        push = Mockito.mock(ExpoPushService.class);
        Mockito.when(push.gameData(anyLong())).thenReturn(Map.of("gameId", "1"));
        QuarkusMock.installMockForType(push, ExpoPushService.class);
        QuarkusTransaction.requiringNew().run(() -> {
            List.of(ORG, ANA, BRUNO, CAIO, DUDA).forEach(this::createIfMissing);
            // Os jogos dos outros testes contam no limite de jogos por jogador.
            openGameRepository.update("status = ?1 where organizer = ?2", OpenGameStatus.CANCELLED, user(ORG));
        });
    }

    private void createIfMissing(String keycloakId) {
        if (userRepository.findByKeycloakId(keycloakId).isPresent()) {
            return;
        }
        User user = new User();
        user.setKeycloakId(keycloakId);
        user.setName(keycloakId);
        user.setEmail(keycloakId + "@example.com");
        user.setCategory(5);
        user.setCity(cityRepository.findById(CITY_ID));
        userRepository.persist(user);
    }

    private User user(String keycloakId) {
        return userRepository.findByKeycloakId(keycloakId).orElseThrow();
    }

    private long idOf(String keycloakId) {
        return QuarkusTransaction.requiringNew().call(() -> user(keycloakId).getId());
    }

    private long game(Instant startsAt) {
        return QuarkusTransaction.requiringNew().call(() -> {
            Club club = Club.create("Quadra Time " + UUID.randomUUID());
            clubRepository.persist(club);
            OpenGame game = OpenGame.create(user(ORG), club, startsAt, startsAt.plus(Duration.ofHours(2)), 5, 4, null);
            openGameRepository.persist(game);
            return game.getId();
        });
    }

    private long futureGame() {
        return game(Instant.now().plus(Duration.ofDays(1)));
    }

    private OpenGameResponse join(String who, long gameId) {
        return QuarkusTransaction.requiringNew().call(() -> service.expressInterest(user(who), gameId));
    }

    private OpenGameResponse decline(String who, long gameId) {
        return QuarkusTransaction.requiringNew().call(() -> service.decline(user(who), gameId));
    }

    private OpenGameResponse confirm(long gameId) {
        return QuarkusTransaction.requiringNew().call(() -> service.confirm(user(ORG), gameId));
    }

    private OpenGameResponse remove(String organizer, long gameId, String player) {
        long playerId = idOf(player);
        return QuarkusTransaction.requiringNew().call(() -> service.removePlayer(user(organizer), gameId, playerId));
    }

    private OpenGameResponse cancel(long gameId) {
        return QuarkusTransaction.requiringNew().call(() -> service.cancel(user(ORG), gameId));
    }

    private OpenGameResponse get(long gameId) {
        return QuarkusTransaction.requiringNew().call(() -> service.get(user(ORG), gameId));
    }

    private long fullGame() {
        long gameId = futureGame();
        List.of(ANA, BRUNO, CAIO).forEach(who -> join(who, gameId));
        assertEquals(OpenGameStatus.FULL, get(gameId).getStatus());
        return gameId;
    }

    private static Set<Long> confirmedIn(OpenGameResponse game) {
        return game.getInterests().stream()
                .filter(i -> i.getStatus() == GameInterestStatus.CONFIRMED)
                .map(OpenGameResponse.InterestResponse::getUserId)
                .collect(Collectors.toSet());
    }

    @Test
    void declineFromSomeoneOutside_keepsTheFullGame_andTheOrganizerStillConfirms() {
        long gameId = fullGame();

        assertEquals(OpenGameStatus.FULL, decline(DUDA, gameId).getStatus());

        assertEquals(OpenGameStatus.CONFIRMED, confirm(gameId).getStatus());
    }

    @Test
    void fullGame_refusesAnotherPlayer_evenOneWhoDeclinedBefore() {
        long gameId = fullGame();
        decline(DUDA, gameId);

        assertEquals("Jogo já está completo", assertThrows(BadRequestException.class, () -> join(DUDA, gameId)).getMessage());
        assertEquals(3, get(gameId).getInterestedCount());
    }

    @Test
    void playerLeavesAFullGame_reopensTheSeat_forWhoDeclinedBefore() {
        long gameId = fullGame();
        decline(DUDA, gameId);

        assertEquals(OpenGameStatus.OPEN, decline(BRUNO, gameId).getStatus());
        assertEquals(OpenGameStatus.FULL, join(DUDA, gameId).getStatus());
    }

    @Test
    void afterAConfirmedPlayerLeaves_oneReplacementCompletesTheTeamAgain() {
        long gameId = fullGame();
        confirm(gameId);
        assertEquals(OpenGameStatus.OPEN, decline(BRUNO, gameId).getStatus());

        assertEquals("Ainda faltam jogadores (2/3)", assertThrows(BadRequestException.class, () -> confirm(gameId)).getMessage());
        assertEquals(OpenGameStatus.FULL, join(DUDA, gameId).getStatus());
        Mockito.clearInvocations(push);
        OpenGameResponse confirmed = confirm(gameId);

        Set<Long> team = Set.of(idOf(ANA), idOf(CAIO), idOf(DUDA));
        assertEquals(OpenGameStatus.CONFIRMED, confirmed.getStatus());
        assertEquals(team, confirmedIn(confirmed));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Long>> recipients = ArgumentCaptor.forClass(List.class);
        verify(push).notifyUsers(recipients.capture(), eq("Jogo confirmado"), anyString(), any());
        assertEquals(team, Set.copyOf(recipients.getValue()));
    }

    @Test
    void cancelledConfirmedOrStartedGame_cannotBeConfirmed() {
        long cancelled = fullGame();
        cancel(cancelled);
        assertEquals("Este jogo foi cancelado",
                assertThrows(BusinessRuleException.class, () -> confirm(cancelled)).getMessage());
        assertEquals(OpenGameStatus.CANCELLED, get(cancelled).getStatus());

        long confirmed = fullGame();
        confirm(confirmed);
        assertEquals("Este jogo já foi confirmado",
                assertThrows(BusinessRuleException.class, () -> confirm(confirmed)).getMessage());

        long started = game(Instant.now().minus(Duration.ofMinutes(5)));
        assertEquals("O jogo já começou",
                assertThrows(BusinessRuleException.class, () -> confirm(started)).getMessage());
    }

    @Test
    void joiningAStartedGame_isRefused() {
        long gameId = game(Instant.now().minus(Duration.ofMinutes(5)));

        assertEquals("O jogo já começou",
                assertThrows(BusinessRuleException.class, () -> join(ANA, gameId)).getMessage());
        verify(push, never()).notifyUser(anyLong(), anyString(), anyString(), any());
    }

    @Test
    void joiningTwice_pushesTheOrganizerOnce() {
        long gameId = futureGame();
        join(ANA, gameId);

        assertEquals(1, join(ANA, gameId).getInterestedCount());

        verify(push, times(1)).notifyUser(eq(idOf(ORG)), eq("Interesse no seu jogo"), anyString(), any());
    }

    @Test
    void joiningAndLeavingRepeatedly_stopsPushingTheOrganizer() {
        long gameId = futureGame();
        for (int i = 0; i < 5; i++) {
            join(ANA, gameId);
            decline(ANA, gameId);
        }

        verify(push, times(4)).notifyUser(eq(idOf(ORG)), anyString(), anyString(), any());
        // O vaivém de um jogador não cala os avisos sobre os outros.
        join(BRUNO, gameId);
        verify(push).notifyUser(eq(idOf(ORG)), eq("Interesse no seu jogo"), eq(BRUNO + " quer jogar"), any());
    }

    @Test
    void organizerRemovesAPlayer_reopensTheSeat_andThatPlayerCannotComeBack() {
        long gameId = fullGame();

        OpenGameResponse after = remove(ORG, gameId, BRUNO);

        assertEquals(OpenGameStatus.OPEN, after.getStatus());
        assertEquals(2, after.getInterestedCount());
        assertEquals(2, after.getInterests().size());
        verify(push).notifyUser(eq(idOf(BRUNO)), eq("Você saiu do jogo"), anyString(), any());
        assertEquals("O organizador retirou você deste jogo",
                assertThrows(BusinessRuleException.class, () -> join(BRUNO, gameId)).getMessage());
        // Recusar o jogo não apaga a retirada.
        decline(BRUNO, gameId);
        assertThrows(BusinessRuleException.class, () -> join(BRUNO, gameId));

        assertEquals(OpenGameStatus.FULL, join(DUDA, gameId).getStatus());
        assertEquals(Set.of(idOf(ANA), idOf(CAIO), idOf(DUDA)), confirmedIn(confirm(gameId)));
    }

    @Test
    void removingAConfirmedPlayer_reopensTheConfirmedGame() {
        long gameId = fullGame();
        confirm(gameId);

        assertEquals(OpenGameStatus.OPEN, remove(ORG, gameId, ANA).getStatus());
        join(DUDA, gameId);
        assertEquals(Set.of(idOf(BRUNO), idOf(CAIO), idOf(DUDA)), confirmedIn(confirm(gameId)));
    }

    @Test
    void onlyTheOrganizerRemoves_andOnlyWhoIsInAGameThatCanStillChange() {
        long gameId = futureGame();
        join(ANA, gameId);

        assertThrows(ForbiddenException.class, () -> remove(BRUNO, gameId, ANA));
        assertThrows(NotFoundException.class, () -> remove(ORG, gameId, DUDA));
        cancel(gameId);
        assertThrows(BusinessRuleException.class, () -> remove(ORG, gameId, ANA));
        long started = game(Instant.now().minus(Duration.ofMinutes(5)));
        assertThrows(BusinessRuleException.class, () -> remove(ORG, started, ANA));
    }

    @Test
    void aPlayerIsInAtMostTenUpcomingGames() {
        List<Long> games = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            games.add(futureGame());
            join(ANA, games.get(i));
        }
        long another = futureGame();

        assertThrows(BusinessRuleException.class, () -> join(ANA, another));

        decline(ANA, games.get(0));
        assertEquals(1, join(ANA, another).getInterestedCount());
    }

    @Test
    void simultaneousJoins_neverExceedTheSeats() throws Exception {
        long gameId = futureGame();
        join(ANA, gameId);
        join(BRUNO, gameId);

        // Uma vaga, dois jogadores ao mesmo tempo.
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Boolean>> joins = new ArrayList<>();
            for (String who : List.of(CAIO, DUDA)) {
                joins.add(pool.submit(() -> {
                    start.await();
                    try {
                        join(who, gameId);
                        return true;
                    } catch (BadRequestException e) {
                        return false;
                    }
                }));
            }
            start.countDown();
            int joined = 0;
            for (Future<Boolean> result : joins) {
                joined += result.get(30, TimeUnit.SECONDS) ? 1 : 0;
            }
            assertEquals(1, joined);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(3, get(gameId).getInterestedCount());
        assertEquals(OpenGameStatus.FULL, get(gameId).getStatus());
    }
}
