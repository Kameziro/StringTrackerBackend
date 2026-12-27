package br.com.stringtracker.service.payment;

import br.com.stringtracker.client.MercadoPagoClient;
import br.com.stringtracker.client.MercadoPagoClient.CreateOrderRequest;
import br.com.stringtracker.client.MercadoPagoClient.Order;
import br.com.stringtracker.client.MercadoPagoClient.OrderPaymentMethod;
import br.com.stringtracker.client.MercadoPagoClient.Payer;
import br.com.stringtracker.client.MercadoPagoClient.PaymentMethodRequest;
import br.com.stringtracker.client.MercadoPagoClient.PaymentRequest;
import br.com.stringtracker.client.MercadoPagoClient.Transactions;
import br.com.stringtracker.client.MercadoPagoOAuthClient;
import br.com.stringtracker.client.MercadoPagoOAuthClient.TokenResponse;
import br.com.stringtracker.model.Club;
import br.com.stringtracker.model.ClubPaymentStatus;
import br.com.stringtracker.model.schedule.PaymentStatus;
import br.com.stringtracker.repository.ClubRepository;
import br.com.stringtracker.service.BusinessRuleException;
import br.com.stringtracker.service.PaymentProviderException;
import br.com.stringtracker.service.PaymentProviderUnavailableException;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.rest.client.inject.RestClient;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Pix pela Orders API do Mercado Pago, em nome do clube (spike T1). Valores trafegam como string de reais
 * convertida dos centavos; nenhum campo de comissão é enviado.
 */
@ApplicationScoped
public class MercadoPagoGateway implements PaymentGateway {

    private static final Duration TOKEN_RENEWAL_MARGIN = Duration.ofMinutes(5);
    /** Quanto um pedido espera a renovação de token já em curso no mesmo clube: um pouco mais que o timeout do provedor. */
    private static final Duration RENEWAL_WAIT = Duration.ofSeconds(20);
    private static final String NOT_CONNECTED_MESSAGE = "O clube não tem conta de recebimento conectada";
    private static final String UNAVAILABLE_MESSAGE = "O Mercado Pago não respondeu. Tente novamente";

    private final ConcurrentMap<Long, ReentrantLock> renewals = new ConcurrentHashMap<>();

    @Inject
    @RestClient
    MercadoPagoClient client;

    @Inject
    @RestClient
    MercadoPagoOAuthClient oauthClient;

    @Inject
    ClubRepository clubRepository;

    @Inject
    TokenCipher tokenCipher;

    @Inject
    Clock clock;

    @ConfigProperty(name = "mp.client-id")
    String clientId;

    @ConfigProperty(name = "mp.client-secret")
    String clientSecret;

    /** Só para o sandbox (ex.: "APRO", que aprova o Pix de teste); vazio em produção. */
    @ConfigProperty(name = "mp.sandbox.payer-first-name")
    Optional<String> sandboxPayerFirstName;

    @Override
    public PixCharge createPix(ClubCredentials credentials, long amountCents, String description, String payerEmail,
                               String externalReference, Duration expiresIn, String idempotencyKey) {
        String amount = reais(amountCents);
        CreateOrderRequest request = new CreateOrderRequest("online", externalReference, "automatic", amount,
                description, new Payer(payerEmail, sandboxPayerFirstName.filter(name -> !name.isBlank()).orElse(null)),
                new Transactions(List.of(new PaymentRequest(amount, new PaymentMethodRequest("pix", "bank_transfer"),
                        expiresIn.toString()))));
        Order order = call("Não foi possível gerar o Pix. Tente novamente",
                () -> client.createOrder(bearer(credentials), idempotencyKey, request));
        OrderPaymentMethod pix = pixOf(order);
        if (pix == null || pix.qrCode() == null) {
            throw new PaymentProviderException("O Mercado Pago não devolveu o QR Code do Pix", null);
        }
        return new PixCharge(order.id(), pix.qrCode(), pix.qrCodeBase64(), pix.ticketUrl());
    }

    @Override
    public ProviderPayment getOrder(ClubCredentials credentials, String providerOrderId) {
        Order order = call("Não foi possível consultar o pagamento. Tente novamente",
                () -> client.getOrder(bearer(credentials), providerOrderId));
        return new ProviderPayment(order.id(), toStatus(order));
    }

    @Override
    public void refund(ClubCredentials credentials, String providerOrderId, String idempotencyKey) {
        call("Não foi possível reembolsar o pagamento. Tente novamente",
                () -> client.refund(bearer(credentials), idempotencyKey, providerOrderId));
    }

    @Override
    public void cancel(ClubCredentials credentials, String providerOrderId, String idempotencyKey) {
        call("Não foi possível cancelar o Pix. Tente novamente",
                () -> client.cancel(bearer(credentials), idempotencyKey, providerOrderId));
    }

    @Override
    public void requireConnected(Club club) {
        if (club.getPaymentStatus() != ClubPaymentStatus.CONNECTED || club.getMpAccessTokenEnc() == null) {
            throw new BusinessRuleException(NOT_CONNECTED_MESSAGE);
        }
    }

    @Override
    public ClubCredentials refreshIfNeeded(Club club) {
        requireConnected(club);
        if (!expiresSoon(club)) {
            return new ClubCredentials(tokenCipher.decrypt(club.getMpAccessTokenEnc()));
        }
        // O refresh token vale uma vez: as renovações do mesmo clube vão em fila, sem segurar conexão com o banco.
        ReentrantLock renewal = renewals.computeIfAbsent(club.getId(), id -> new ReentrantLock());
        if (!acquire(renewal)) {
            throw new PaymentProviderUnavailableException(UNAVAILABLE_MESSAGE, null);
        }
        try {
            return new ClubCredentials(renew(club.getId()));
        } finally {
            renewal.unlock();
        }
    }

    private static boolean acquire(ReentrantLock renewal) {
        try {
            return renewal.tryLock(RENEWAL_WAIT.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Token vigente do clube, renovado se preciso. Se o provedor recusa a renovação, o clube é desconectado. */
    private String renew(long clubId) {
        Club club = QuarkusTransaction.requiringNew().call(() -> clubRepository.findById(clubId));
        requireConnected(club);
        if (!expiresSoon(club)) {
            return tokenCipher.decrypt(club.getMpAccessTokenEnc());
        }
        String usedRefreshToken = club.getMpRefreshTokenEnc();
        TokenResponse tokens;
        try {
            tokens = oauthClient.refreshToken("refresh_token", clientId, clientSecret,
                    tokenCipher.decrypt(usedRefreshToken));
        } catch (WebApplicationException | ProcessingException e) {
            if (isUnavailable(e)) {
                throw new PaymentProviderUnavailableException(UNAVAILABLE_MESSAGE, e);
            }
            return storeRenewal(clubId, usedRefreshToken, stored -> stored.setPaymentStatus(ClubPaymentStatus.NOT_CONNECTED))
                    .orElseThrow(() -> new PaymentProviderException(
                            "A conta de recebimento do clube foi desconectada. Reconecte-a", null));
        }
        return storeRenewal(clubId, usedRefreshToken, stored -> {
            stored.setMpAccessTokenEnc(tokenCipher.encrypt(tokens.accessToken()));
            stored.setMpRefreshTokenEnc(tokenCipher.encrypt(tokens.refreshToken()));
            stored.setMpTokenExpiresAt(clock.instant().plusSeconds(tokens.expiresIn()));
        }).orElseThrow(() -> new BusinessRuleException(NOT_CONNECTED_MESSAGE));
    }

    /**
     * Grava o resultado da renovação, salvo se os tokens mudaram durante a chamada (conta reconectada): aí valem os
     * novos. Devolve o token de acesso que ficou, ou vazio se o clube está desconectado.
     */
    private Optional<String> storeRenewal(long clubId, String usedRefreshToken, Consumer<Club> change) {
        return QuarkusTransaction.requiringNew().call(() -> {
            Club stored = clubRepository.findById(clubId, LockModeType.PESSIMISTIC_WRITE);
            if (usedRefreshToken.equals(stored.getMpRefreshTokenEnc())) {
                change.accept(stored);
            }
            return stored.getPaymentStatus() == ClubPaymentStatus.CONNECTED
                    ? Optional.of(tokenCipher.decrypt(stored.getMpAccessTokenEnc())) : Optional.empty();
        });
    }

    private boolean expiresSoon(Club club) {
        Instant expiresAt = club.getMpTokenExpiresAt();
        return expiresAt == null || expiresAt.isBefore(clock.instant().plus(TOKEN_RENEWAL_MARGIN));
    }

    private static String bearer(ClubCredentials credentials) {
        return "Bearer " + credentials.accessToken();
    }

    private static String reais(long cents) {
        return BigDecimal.valueOf(cents, 2).toPlainString();
    }

    private static OrderPaymentMethod pixOf(Order order) {
        if (order.transactions() == null || order.transactions().payments() == null
                || order.transactions().payments().isEmpty()) {
            return null;
        }
        return order.transactions().payments().get(0).paymentMethod();
    }

    // Tabela do spike T1. `action_required` é Pix ainda não pago; `processed` só vale como aprovado se acreditado.
    private static PaymentStatus toStatus(Order order) {
        String status = order.status() == null ? "" : order.status();
        return switch (status) {
            case "action_required" -> PaymentStatus.PENDING;
            case "processed" -> {
                if ("accredited".equals(order.statusDetail())) {
                    yield PaymentStatus.APPROVED;
                }
                throw unknownState(order);
            }
            case "canceled" -> PaymentStatus.EXPIRED;
            case "refunded" -> PaymentStatus.REFUNDED;
            default -> throw unknownState(order);
        };
    }

    private static PaymentProviderException unknownState(Order order) {
        return new PaymentProviderException(
                "Estado de pedido desconhecido no Mercado Pago: %s/%s".formatted(order.status(), order.statusDetail()),
                null);
    }

    /** Chama o provedor: timeout, falha de rede e 5xx/408/429 viram "indisponível" (503); outros erros, recusa (502). */
    private static <T> T call(String unavailableMessage, Supplier<T> request) {
        try {
            return request.get();
        } catch (WebApplicationException | ProcessingException e) {
            if (isUnavailable(e)) {
                throw new PaymentProviderUnavailableException(unavailableMessage, e);
            }
            throw new PaymentProviderException("O Mercado Pago recusou a operação", e);
        }
    }

    private static boolean isUnavailable(RuntimeException error) {
        if (error instanceof WebApplicationException web) {
            int status = web.getResponse().getStatus();
            return status >= 500 || status == 408 || status == 429;
        }
        return true;
    }
}
