package br.com.stringtracker.service;

import br.com.stringtracker.model.AccountToken;
import br.com.stringtracker.model.AccountTokenPurpose;
import br.com.stringtracker.model.User;
import br.com.stringtracker.repository.AccountTokenRepository;
import br.com.stringtracker.repository.DeviceTokenRepository;
import br.com.stringtracker.repository.UserRepository;
import io.quarkus.mailer.Mail;
import io.quarkus.mailer.reactive.ReactiveMailer;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static br.com.stringtracker.model.AccountTokenPurpose.EMAIL_CONFIRMATION;
import static br.com.stringtracker.model.AccountTokenPurpose.PASSWORD_RESET;

/**
 * Links de confirmação do e-mail e de nova senha. O token tem 32 bytes aleatórios (Base64 URL-safe), vale uma vez e só
 * o hash SHA-256 fica no banco. Os e-mails saem numa fila à parte: quem pediu não espera, e uma falha só é registrada,
 * porque nada na conta depende de o e-mail estar confirmado (o servidor de e-mail pode nem estar configurado).
 */
@ApplicationScoped
public class AccountEmailService {

    private static final Logger LOG = Logger.getLogger(AccountEmailService.class);
    private static final int TOKEN_BYTES = 32;

    private static final Duration CONFIRMATION_VALIDITY = Duration.ofDays(3);
    private static final Duration CONFIRMATION_COOLDOWN = Duration.ofMinutes(5);
    /** Depois de um envio que falhou, o login só tenta de novo no dia seguinte. */
    private static final Duration LOGIN_RETRY = Duration.ofDays(1);

    private static final Duration RESET_VALIDITY = Duration.ofHours(1);
    private static final Duration RESET_COOLDOWN = Duration.ofMinutes(15);

    /** Poucas threads, para o servidor de e-mail lento não ocupar as da API nem as conexões do banco. */
    private static final int THREADS = 2;
    private static final int MAX_QUEUED = 500;

    @Inject
    UserRepository userRepository;

    @Inject
    AccountTokenRepository tokenRepository;

    @Inject
    DeviceTokenRepository deviceTokenRepository;

    @Inject
    ReactiveMailer mailer;

    @ConfigProperty(name = "account.public-base-url")
    String publicBaseUrl;

    @ConfigProperty(name = "account.email-timeout")
    Duration emailTimeout;

    private final SecureRandom random = new SecureRandom();
    private ThreadPoolExecutor executor;

    @PostConstruct
    void start() {
        ClassLoader classLoader = Thread.currentThread().getContextClassLoader();
        executor = new ThreadPoolExecutor(THREADS, THREADS, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(MAX_QUEUED),
                task -> {
                    Thread thread = new Thread(task, "account-email");
                    thread.setDaemon(true);
                    thread.setContextClassLoader(classLoader);
                    return thread;
                });
    }

    @PreDestroy
    void stop() {
        executor.shutdown();
    }

    /** Conta recém-criada. Chame depois do commit do cadastro. */
    public void sendConfirmation(long userId) {
        submit(() -> issue(userId, EMAIL_CONFIRMATION, CONFIRMATION_COOLDOWN).ifPresent(this::deliver));
    }

    /** Conta que nunca recebeu o link (as anteriores à confirmação, ou se o envio no cadastro falhou): recebe um só. */
    public void sendFirstConfirmationOnLogin(String keycloakId) {
        submit(() -> QuarkusTransaction.requiringNew().call(() -> userRepository.findByKeycloakId(keycloakId)
                        .filter(user -> !user.isEmailVerified())
                        .map(User::getId)
                        .filter(userId -> !tokenRepository.everSent(userId, EMAIL_CONFIRMATION)))
                .flatMap(userId -> issue(userId, EMAIL_CONFIRMATION, LOGIN_RETRY))
                .ifPresent(this::deliver));
    }

    /** Reenvio pedido pelo dono da conta. Falso se o último link acabou de sair. */
    public boolean resendConfirmation(long userId) {
        Optional<Issued> issued = issue(userId, EMAIL_CONFIRMATION, CONFIRMATION_COOLDOWN);
        issued.ifPresent(link -> submit(() -> deliver(link)));
        return issued.isPresent();
    }

    /**
     * Pedido de nova senha, sem login. A conta é procurada já fora do pedido: a resposta e o tempo dela são os mesmos
     * exista a conta ou não.
     */
    public void requestPasswordReset(String email) {
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        submit(() -> QuarkusTransaction.requiringNew().call(() -> userRepository.findByEmail(normalized).map(User::getId))
                .flatMap(userId -> issue(userId, PASSWORD_RESET, RESET_COOLDOWN))
                .ifPresent(this::deliver));
    }

    /** E-mail da conta do link, para a página mostrar. Vazio se o link já foi usado, venceu ou não existe. */
    public Optional<String> findEmail(String token, AccountTokenPurpose purpose) {
        return QuarkusTransaction.requiringNew().call(() ->
                tokenRepository.findUsable(hash(token), purpose).map(AccountToken::getEmail));
    }

    /** Falso se o link já foi usado, venceu ou não existe. */
    public boolean confirmEmail(String token) {
        return QuarkusTransaction.requiringNew().call(() -> {
            Optional<Long> userId = tokenRepository.findUsableForUpdate(hash(token), EMAIL_CONFIRMATION)
                    .map(found -> found.getUser().getId());
            userId.ifPresent(this::markVerified);
            return userId.isPresent();
        });
    }

    /** Link de nova senha reservado para um uso, enquanto a senha é trocada no Keycloak. */
    record PasswordReset(long tokenId, long userId, String keycloakId) {
    }

    /** Gasta o link numa transação própria, para não segurar o banco durante as chamadas ao Keycloak. */
    Optional<PasswordReset> claimPasswordReset(String token) {
        return QuarkusTransaction.requiringNew().call(() ->
                tokenRepository.findUsableForUpdate(hash(token), PASSWORD_RESET).map(found -> {
                    found.setUsedAt(Instant.now());
                    return new PasswordReset(found.getId(), found.getUser().getId(), found.getUser().getKeycloakId());
                }));
    }

    /** O Keycloak falhou: o link volta a valer, para a pessoa tentar de novo. */
    void releasePasswordReset(PasswordReset reset) {
        QuarkusTransaction.requiringNew().run(() ->
                tokenRepository.update("usedAt = null where id = ?1", reset.tokenId()));
    }

    /** Quem trocou a senha recebeu o link no endereço, então o e-mail também fica confirmado. */
    void completePasswordReset(PasswordReset reset) {
        QuarkusTransaction.requiringNew().run(() -> {
            tokenRepository.useAll(reset.userId(), PASSWORD_RESET, Instant.now());
            markVerified(reset.userId());
            // As sessões foram encerradas: os aparelhos delas param de receber avisos até o próximo login.
            deviceTokenRepository.update(
                    "active = false, exclusionDate = ?1, updateDate = ?1 where user.id = ?2 and active = true",
                    Instant.now(), reset.userId());
        });
    }

    private void markVerified(long userId) {
        Instant now = Instant.now();
        tokenRepository.useAll(userId, EMAIL_CONFIRMATION, now);
        // Só esta coluna: gravar a entidade inteira desfaria uma mudança simultânea nas outras.
        userRepository.update("emailVerifiedAt = ?1 where id = ?2 and emailVerifiedAt is null", now, userId);
    }

    private record Issued(long tokenId, long userId, AccountTokenPurpose purpose, String email, String link) {
    }

    /** Vazio se não há o que enviar: conta desativada, e-mail já confirmado ou link pedido há pouco. */
    private Optional<Issued> issue(long userId, AccountTokenPurpose purpose, Duration cooldown) {
        return QuarkusTransaction.requiringNew().call(() -> {
            // A trava faz dois pedidos simultâneos respeitarem o intervalo.
            User user = userRepository.find("id = ?1 and active = true", userId)
                    .withLock(LockModeType.PESSIMISTIC_WRITE).firstResult();
            if (user == null
                    || (purpose == EMAIL_CONFIRMATION && user.isEmailVerified())
                    || tokenRepository.issuedSince(userId, purpose, Instant.now().minus(cooldown))) {
                return Optional.<Issued>empty();
            }
            byte[] raw = new byte[TOKEN_BYTES];
            random.nextBytes(raw);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
            Duration validity = purpose == PASSWORD_RESET ? RESET_VALIDITY : CONFIRMATION_VALIDITY;
            AccountToken stored = AccountToken.create(user, purpose, hash(token), Instant.now().plus(validity));
            tokenRepository.persist(stored);
            return Optional.of(new Issued(stored.getId(), userId, purpose, user.getEmail(), link(purpose, token)));
        });
    }

    private void deliver(Issued issued) {
        try {
            mailer.send(message(issued)).await().atMost(emailTimeout);
        } catch (RuntimeException e) {
            LOG.warnf("E-mail %s do usuário %d não foi enviado: %s", issued.purpose(), issued.userId(), describe(e));
            return;
        }
        QuarkusTransaction.requiringNew().run(() -> tokenRepository.markSent(issued.tokenId(), Instant.now()));
    }

    private void submit(Runnable task) {
        try {
            executor.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    LOG.warnf("E-mail de conta não foi enviado: %s", describe(e));
                }
            });
        } catch (RejectedExecutionException e) {
            LOG.warn("Fila de e-mails de conta cheia: pedido descartado");
        }
    }

    /** O erro do servidor de e-mail pode repetir o endereço ou o link, que não podem ir para o log. */
    static String describe(Throwable error) {
        return error.toString().replaceAll("\\S*(@|://)\\S*", "***");
    }

    private String link(AccountTokenPurpose purpose, String token) {
        String page = purpose == PASSWORD_RESET ? "password-reset" : "email-confirmation";
        return publicBaseUrl + "/api/auth/" + page + "?token=" + token;
    }

    private Mail message(Issued issued) {
        // Sem o nome da conta: ele é texto livre de quem se cadastrou, que pode não ser o dono do endereço.
        return switch (issued.purpose()) {
            case EMAIL_CONFIRMATION -> Mail.withText(issued.email(), "Confirme seu e-mail no Padel Match",
                    "Este e-mail está numa conta do Padel Match.\n\n"
                            + "Se a conta é sua, confirme o endereço em: " + issued.link() + "\n\n"
                            + "O link vale por 3 dias.\n\n"
                            + "Se você não criou essa conta, não confirme. Para ficar com ela, crie uma nova senha em: "
                            + publicBaseUrl + "/api/auth/password-recovery");
            case PASSWORD_RESET -> Mail.withText(issued.email(), "Nova senha no Padel Match",
                    "Recebemos um pedido de nova senha para a sua conta no Padel Match.\n\n"
                            + "Crie a nova senha em: " + issued.link() + "\n\n"
                            + "O link vale por 1 hora e só funciona uma vez.\n\n"
                            + "Se não foi você que pediu, ignore este e-mail: a senha atual continua valendo.");
        };
    }

    private static String hash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponível", e);
        }
    }
}
