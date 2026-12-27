package br.com.stringtracker.service;

import br.com.stringtracker.client.ExpoPushClient;
import br.com.stringtracker.client.ExpoPushClient.ExpoPushMessage;
import br.com.stringtracker.client.ExpoPushClient.ExpoPushResponse;
import br.com.stringtracker.client.ExpoPushClient.ExpoPushTicket;
import br.com.stringtracker.model.DeviceToken;
import br.com.stringtracker.model.User;
import br.com.stringtracker.repository.DeviceTokenRepository;
import br.com.stringtracker.support.ScheduleFixtures;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.quarkus.arc.ClientProxy;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Envio ao Expo: depois do commit, em lotes, sem que um token ou um lote ruim impeça os outros. */
@QuarkusTest
class ExpoPushServiceTest {

    @InjectMock
    @RestClient
    ExpoPushClient client;

    @Inject
    ExpoPushService service;

    @Inject
    AfterCommitExecutor afterCommit;

    @Inject
    ScheduleFixtures fixtures;

    @Inject
    DeviceTokenRepository deviceTokenRepository;

    /** Tokens de cada requisição que o Expo aceitou. */
    private final List<List<String>> delivered = new ArrayList<>();
    private long userId;

    @BeforeEach
    void setUp() {
        userId = QuarkusTransaction.requiringNew().call(() -> fixtures.user("kc-push-" + UUID.randomUUID()).getId());
        when(client.send(anyList())).thenAnswer(call -> accept(call.getArgument(0)));
    }

    private ExpoPushResponse accept(List<ExpoPushMessage> messages) {
        delivered.add(messages.stream().map(ExpoPushMessage::to).toList());
        return new ExpoPushResponse(messages.stream().map(message -> new ExpoPushTicket("ok", null)).toList());
    }

    private static String token() {
        return "ExponentPushToken[" + UUID.randomUUID() + "]";
    }

    private List<String> register(List<String> tokens) {
        QuarkusTransaction.requiringNew().run(() -> {
            User user = deviceTokenRepository.getEntityManager().find(User.class, userId);
            tokens.forEach(token -> deviceTokenRepository.persist(DeviceToken.create(user, token, "ios")));
        });
        return tokens;
    }

    private List<String> register(int howMany) {
        return register(IntStream.range(0, howMany).mapToObj(i -> token()).toList());
    }

    private void push() {
        service.notifyUser(userId, "Título", "Texto", Map.of("type", "open_game"));
    }

    private boolean isActive(String token) {
        return QuarkusTransaction.requiringNew().call(() -> deviceTokenRepository.findByToken(token).isPresent());
    }

    @Test
    void sendsOnlyAfterTheCommit() {
        register(1);

        QuarkusTransaction.requiringNew().run(() -> {
            push();
            verify(client, never()).send(anyList());
        });

        assertEquals(1, delivered.size());
    }

    /** Como em produção: a requisição não espera o Expo. */
    @Test
    void theRequestThreadDoesNotWaitForExpo_andNoTransactionIsOpenDuringTheCall() throws Exception {
        register(1);
        CountDownLatch expoAnswers = new CountDownLatch(1);
        CompletableFuture<Boolean> inTransaction = new CompletableFuture<>();
        when(client.send(anyList())).thenAnswer(call -> {
            expoAnswers.await(10, TimeUnit.SECONDS);
            inTransaction.complete(QuarkusTransaction.isActive());
            return new ExpoPushResponse(List.of());
        });
        AfterCommitExecutor bean = ClientProxy.unwrap(afterCommit);
        bean.async = true;
        try {
            QuarkusTransaction.requiringNew().run(this::push);
            assertFalse(inTransaction.isDone());
            expoAnswers.countDown();
            assertFalse(inTransaction.get(10, TimeUnit.SECONDS));
        } finally {
            bean.async = false;
        }
    }

    @Test
    void rolledBackTransaction_sendsNothing() {
        register(1);

        assertThrows(IllegalStateException.class, () -> QuarkusTransaction.requiringNew().run(() -> {
            push();
            throw new IllegalStateException("desfaz");
        }));

        verify(client, never()).send(anyList());
    }

    @Test
    void moreThanAHundredDevices_goInSeveralRequests() {
        List<String> tokens = register(250);

        push();

        assertEquals(List.of(100, 100, 50), delivered.stream().map(List::size).toList());
        assertEquals(tokens.stream().sorted().toList(), delivered.stream().flatMap(List::stream).sorted().toList());
    }

    @Test
    void failedRequest_doesNotStopTheNextOnes() {
        register(250);
        when(client.send(anyList()))
                .thenThrow(new IllegalStateException("fora do ar"))
                .thenAnswer(call -> accept(call.getArgument(0)));
        delivered.clear();

        push();

        assertEquals(List.of(100, 50), delivered.stream().map(List::size).toList());
    }

    @Test
    void tokenThatMakesTheWholeRequestBeRefused_isIsolated() {
        List<String> tokens = register(20);
        String refused = tokens.get(7);
        when(client.send(anyList())).thenAnswer(call -> {
            List<ExpoPushMessage> messages = call.getArgument(0);
            if (messages.stream().anyMatch(message -> message.to().equals(refused))) {
                throw new WebApplicationException(400);
            }
            return accept(messages);
        });

        push();

        assertEquals(tokens.stream().filter(token -> !token.equals(refused)).sorted().toList(),
                delivered.stream().flatMap(List::stream).sorted().toList());
    }

    /** Com o cliente HTTP de verdade, para a leitura do corpo do erro também ser conferida. */
    @Test
    void devicesOfAnotherProject_goInTheirOwnRequest() throws Exception {
        List<String> tokens = register(40);
        List<String> foreign = IntStream.range(0, 40).filter(i -> i % 5 == 0).mapToObj(tokens::get).toList();
        List<String> own = tokens.stream().filter(token -> !foreign.contains(token)).toList();
        ObjectMapper json = new ObjectMapper();
        AtomicInteger requests = new AtomicInteger();
        HttpServer expo = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        expo.createContext("/", exchange -> {
            requests.incrementAndGet();
            List<String> sent = new ArrayList<>();
            json.readTree(exchange.getRequestBody()).forEach(message -> sent.add(message.get("to").asText()));
            boolean mixed = sent.stream().anyMatch(own::contains) && sent.stream().anyMatch(foreign::contains);
            if (!mixed) {
                delivered.add(sent);
            }
            byte[] body = json.writeValueAsBytes(mixed
                    ? Map.of("errors", List.of(Map.of("code", "PUSH_TOO_MANY_EXPERIENCE_IDS", "message", "m",
                            "details", Map.of("@a/app", own, "@b/app", foreign))))
                    : Map.of("data", sent.stream().map(token -> Map.of("status", "ok", "id", "1")).toList()));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(mixed ? 400 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        expo.start();
        ExpoPushService bean = ClientProxy.unwrap(service);
        ExpoPushClient injected = bean.expoPushClient;
        bean.expoPushClient = QuarkusRestClientBuilder.newBuilder()
                .baseUri(URI.create("http://localhost:" + expo.getAddress().getPort())).build(ExpoPushClient.class);
        try {
            push();
        } finally {
            bean.expoPushClient = injected;
            expo.stop(0);
        }

        assertEquals(3, requests.get());
        assertEquals(tokens.stream().sorted().toList(), delivered.stream().flatMap(List::stream).sorted().toList());
    }

    @Test
    void malformedTokensAlreadyStored_areSkipped() {
        String good = token();
        register(List.of("qualquer coisa " + UUID.randomUUID(), good));

        push();

        assertEquals(List.of(List.of(good)), delivered);
    }

    @Test
    void deviceThatExpoReportsAsUnregistered_isDeactivated() {
        List<String> tokens = register(3);
        when(client.send(anyList())).thenAnswer(call -> {
            List<ExpoPushMessage> messages = call.getArgument(0);
            return new ExpoPushResponse(messages.stream().map(message -> new ExpoPushTicket("error", Map.of("error",
                    message.to().equals(tokens.get(1)) ? "DeviceNotRegistered" : "MessageRateExceeded"))).toList());
        });

        push();

        assertTrue(isActive(tokens.get(0)));
        assertFalse(isActive(tokens.get(1)));
        assertTrue(isActive(tokens.get(2)));
    }
}
