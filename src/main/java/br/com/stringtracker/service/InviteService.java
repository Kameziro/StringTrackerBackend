package br.com.stringtracker.service;

import br.com.stringtracker.dto.InviteAcceptedResponse;
import br.com.stringtracker.dto.InviteInfoResponse;
import br.com.stringtracker.dto.InviteRegisterRequest;
import br.com.stringtracker.dto.InviteResponse;
import br.com.stringtracker.dto.LoginResponse;
import br.com.stringtracker.model.Club;
import br.com.stringtracker.model.ClubAdmin;
import br.com.stringtracker.model.ClubCoach;
import br.com.stringtracker.model.Coach;
import br.com.stringtracker.model.Invite;
import br.com.stringtracker.model.InviteKind;
import br.com.stringtracker.model.User;
import br.com.stringtracker.repository.ClubAdminRepository;
import br.com.stringtracker.repository.ClubCoachRepository;
import br.com.stringtracker.repository.ClubRepository;
import br.com.stringtracker.repository.CoachRepository;
import br.com.stringtracker.repository.InviteRepository;
import br.com.stringtracker.repository.UserRepository;
import io.quarkus.mailer.Mail;
import io.quarkus.mailer.reactive.ReactiveMailer;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.vertx.core.json.JsonObject;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.NotFoundException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.hibernate.exception.ConstraintViolationException;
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

/**
 * Convites de admin e de professor por e-mail. O token tem 32 bytes aleatórios (Base64 URL-safe)
 * e só o hash SHA-256 fica no banco. Reemitir um convite para o mesmo clube, e-mail e tipo
 * invalida o anterior. Só aceita quem tem conta com o e-mail convidado, e enquanto quem convidou ainda pode convidar.
 * O e-mail sai depois do commit e pode falhar: o convite continua valendo e quem convidou recebe o link para enviar.
 */
@ApplicationScoped
public class InviteService {

    private static final Duration VALIDITY = Duration.ofDays(7);
    private static final int TOKEN_BYTES = 32;
    /** Todos os clubes dividem a mesma conta de e-mail: um só não pode esgotá-la nem insistir com um endereço. */
    private static final int MAX_PER_CLUB = 30;
    private static final Duration LIMIT_WINDOW = Duration.ofHours(24);
    private static final Duration RESEND_WAIT = Duration.ofMinutes(1);
    private static final Logger LOG = Logger.getLogger(InviteService.class);

    @Inject
    InviteRepository inviteRepository;

    @Inject
    ClubRepository clubRepository;

    @Inject
    ClubAdminRepository clubAdminRepository;

    @Inject
    CoachRepository coachRepository;

    @Inject
    ClubCoachRepository clubCoachRepository;

    @Inject
    UserRepository userRepository;

    @Inject
    CurrentUserService currentUserService;

    @Inject
    AuthService authService;

    @Inject
    ReactiveMailer mailer;

    /** Espera máxima pelo servidor de e-mail: sem ela, uma porta bloqueada seguraria a resposta a quem convidou. */
    @ConfigProperty(name = "invite.email-timeout")
    Duration emailTimeout;

    @ConfigProperty(name = "invite.club-admin-url-template")
    String clubAdminUrlTemplate;

    @ConfigProperty(name = "invite.coach-url-template")
    String coachUrlTemplate;

    private final SecureRandom random = new SecureRandom();

    public InviteResponse inviteClubAdmin(long clubId, String email) {
        return issue(clubId, email, InviteKind.CLUB_ADMIN, clubAdminUrlTemplate);
    }

    public InviteResponse inviteCoach(long clubId, String email) {
        return issue(clubId, email, InviteKind.COACH, coachUrlTemplate);
    }

    @Transactional
    public InviteInfoResponse describe(String token) {
        Invite invite = findUsable(token);
        Club club = invite.getClub();
        return new InviteInfoResponse(invite.getKind(), club.getId(), club.getName(), invite.getExpiresAt());
    }

    @Transactional
    public InviteAcceptedResponse accept(String token) {
        User user = currentUserService.requireCurrentUser();
        return complete(lockUsable(token), user);
    }

    /** Cancela um convite pendente do clube. Quem chama já conferiu o acesso. */
    @Transactional
    public void cancel(long clubId, long inviteId) {
        inviteRepository.lockInvitesOfClub(clubId);
        orNotFound(inviteRepository.findPendingById(clubId, inviteId)).markExcluded();
    }

    /**
     * Cadastro e aceite de uma vez, para quem ainda não tem conta. A conta nasce com o e-mail do convite
     * (nunca um valor do cliente) e o convite é validado antes de qualquer chamada ao Keycloak, então token
     * inválido não cria conta. Nenhuma transação fica aberta durante o Keycloak, que pode demorar: o convite é
     * travado e validado de novo depois. Se o aceite falhar com a conta já criada, repetir com a mesma senha o retoma.
     */
    public LoginResponse registerAndAccept(String token, InviteRegisterRequest request) {
        String email = QuarkusTransaction.requiringNew().call(() -> findUsable(token).getEmail());
        Account account = createOrResumeAccount(email, request);
        QuarkusTransaction.requiringNew().run(() ->
                complete(lockUsable(token), userRepository.findById(account.userId())));
        return account.tokens();
    }

    private record Account(LoginResponse tokens, long userId) {
    }

    private Account createOrResumeAccount(String email, InviteRegisterRequest request) {
        try {
            AuthService.Registration created = authService.registerInvitee(
                    email, request.password(), request.name(), request.category(), request.cityId());
            return new Account(created.tokens(), created.user().getId());
        } catch (UserAlreadyExistsException | ConstraintViolationException e) {
            // A conta pode ser de uma tentativa anterior, ou de outra simultânea: a senha certa prova que é a mesma pessoa.
            return existingAccount(email, request.password())
                    .orElseThrow(() -> new UserAlreadyExistsException("Já existe uma conta com este e-mail"));
        }
    }

    private Optional<Account> existingAccount(String email, String password) {
        LoginResponse tokens;
        try {
            tokens = authService.login(email, password);
        } catch (InvalidCredentialsException e) {
            return Optional.empty();
        }
        return QuarkusTransaction.requiringNew().call(() ->
                userRepository.findByKeycloakId(subjectOf(tokens.getAccessToken()))
                        .filter(user -> user.isActive() && hasEmail(user, email))
                        .map(user -> new Account(tokens, user.getId())));
    }

    private static String subjectOf(String accessToken) {
        byte[] payload = Base64.getUrlDecoder().decode(accessToken.split("\\.")[1]);
        return new JsonObject(new String(payload, StandardCharsets.UTF_8)).getString("sub");
    }

    private Invite findUsable(String token) {
        return requireUsable(orNotFound(inviteRepository.findByTokenHash(hash(token))));
    }

    /** Trava os convites do clube antes de ler o convite, para ler o estado que valer depois da espera. */
    private Invite lockUsable(String token) {
        String tokenHash = hash(token);
        inviteRepository.findClubIdByTokenHash(tokenHash).ifPresent(inviteRepository::lockInvitesOfClub);
        return requireUsable(orNotFound(inviteRepository.findByTokenHashForUpdate(tokenHash)));
    }

    private InviteAcceptedResponse complete(Invite invite, User user) {
        if (!hasEmail(user, invite.getEmail())) {
            // 422 e não 403: o painel troca o texto de todo 403 por um aviso genérico, e aqui a pessoa precisa saber o que fazer.
            throw new BusinessRuleException("Este convite foi enviado para outro e-mail. "
                    + "Entre com a conta do e-mail convidado ou peça um novo convite ao clube");
        }
        Club club = invite.getClub();
        switch (invite.getKind()) {
            case CLUB_ADMIN -> linkAdmin(club, user);
            case COACH -> linkCoach(club, user);
        }
        invite.setAcceptedAt(Instant.now());
        invite.setAcceptedBy(user);
        return new InviteAcceptedResponse(invite.getKind(), club.getId(), club.getName());
    }

    private InviteResponse issue(long clubId, String rawEmail, InviteKind kind, String urlTemplate) {
        Issued issued = QuarkusTransaction.requiringNew().call(() -> store(clubId, rawEmail, kind, urlTemplate));
        return new InviteResponse(issued.email(), kind, issued.expiresAt(), issued.link(), sendEmail(issued, kind));
    }

    private record Issued(long inviteId, String email, String clubName, Instant expiresAt, String link) {
    }

    /** Devolve se o servidor de e-mail aceitou a mensagem. */
    private boolean sendEmail(Issued issued, InviteKind kind) {
        try {
            mailer.send(Mail.withText(issued.email(), subject(kind, issued.clubName()),
                    body(kind, issued.clubName(), issued.link()))).await().atMost(emailTimeout);
            return true;
        } catch (RuntimeException e) {
            // Sem o link nem o endereço no log: o link dá acesso ao clube.
            LOG.warnf("E-mail do convite %d não foi enviado: %s", issued.inviteId(), e);
            return false;
        }
    }

    private Issued store(long clubId, String rawEmail, InviteKind kind, String urlTemplate) {
        // Antes de contar: pedidos simultâneos do mesmo clube passariam juntos pelo limite.
        inviteRepository.lockInvitesOfClub(clubId);
        Club club = clubRepository.findActiveById(clubId)
                .orElseThrow(() -> new NotFoundException("Clube não encontrado"));
        String email = rawEmail.trim().toLowerCase(Locale.ROOT);
        User inviter = currentUserService.requireCurrentUser();
        requireWithinLimits(clubId, email, inviter);
        inviteRepository.findPending(clubId, email, kind).forEach(Invite::markExcluded);

        byte[] raw = new byte[TOKEN_BYTES];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        Instant expiresAt = Instant.now().plus(VALIDITY);
        Invite invite = Invite.create(
                hash(token), email, kind, club, inviter, expiresAt);
        inviteRepository.persist(invite);
        return new Issued(invite.getId(), email, singleLine(club.getName()), expiresAt, urlTemplate.replace("{token}", token));
    }

    private void requireWithinLimits(long clubId, String email, User inviter) {
        Instant now = Instant.now();
        if (inviteRepository.wasIssuedSince(clubId, email, now.minus(RESEND_WAIT))) {
            throw new BusinessRuleException("Este e-mail acabou de receber um convite. Aguarde 1 minuto para reenviar");
        }
        // A plataforma fica fora do limite: ela precisa convidar um novo admin mesmo que o clube já o tenha esgotado.
        if (!inviter.isPlatformAdmin()
                && inviteRepository.countIssuedSince(clubId, now.minus(LIMIT_WINDOW)) >= MAX_PER_CLUB) {
            throw new BusinessRuleException(
                    "O clube chegou ao limite de " + MAX_PER_CLUB + " convites em 24 horas. Tente novamente mais tarde");
        }
    }

    private void linkAdmin(Club club, User user) {
        clubAdminRepository.findLink(club.getId(), user.getId()).ifPresentOrElse(
                ClubAdmin::reactivate,
                () -> clubAdminRepository.persist(ClubAdmin.create(club, user)));
    }

    private void linkCoach(Club club, User user) {
        Coach coach = coachRepository.findByUserId(user.getId()).orElseGet(() -> {
            Coach created = Coach.create(user);
            coachRepository.persist(created);
            return created;
        });
        // Reconvite depois de desvincular: reativa o vínculo antigo, a restrição única impede um segundo.
        clubCoachRepository.findByClubAndCoach(club.getId(), coach.getId()).ifPresentOrElse(
                ClubCoach::reactivate,
                () -> clubCoachRepository.persist(ClubCoach.create(club, coach)));
    }

    private static Invite orNotFound(Optional<Invite> invite) {
        return invite.orElseThrow(() -> new NotFoundException("Convite não encontrado"));
    }

    private Invite requireUsable(Invite invite) {
        if (invite.getAcceptedAt() != null) {
            throw new InviteUnavailableException("Este convite já foi aceito");
        }
        if (invite.getExpiresAt().isBefore(Instant.now())) {
            throw new InviteUnavailableException("Convite expirado. Peça um novo ao clube");
        }
        if (!invite.getClub().isActive() || !inviterStillAllowed(invite)) {
            throw new InviteUnavailableException("Este convite não vale mais. Peça um novo ao clube");
        }
        return invite;
    }

    /** Quem convidou ainda pode convidar para este clube. Convites sem autor registrado continuam valendo. */
    private boolean inviterStillAllowed(Invite invite) {
        User inviter = invite.getInvitedBy();
        return inviter == null || inviter.isActive()
                && (inviter.isPlatformAdmin() || clubAdminRepository.isAdmin(invite.getClub().getId(), inviter.getId()));
    }

    private static boolean hasEmail(User user, String email) {
        return user.getEmail().trim().equalsIgnoreCase(email.trim());
    }

    /** Clubes antigos podem ter quebra de linha no nome, que no e-mail viraria outro cabeçalho ou parágrafo. */
    private static String singleLine(String name) {
        return name.replaceAll("[\\p{Cc}\\u2028\\u2029]+", " ").trim();
    }

    private static String subject(InviteKind kind, String clubName) {
        return switch (kind) {
            case CLUB_ADMIN -> "Convite para administrar o " + clubName + " no Bandeja Clube";
            case COACH -> "Convite para dar aulas no " + clubName;
        };
    }

    private static String body(InviteKind kind, String clubName, String link) {
        String role = kind == InviteKind.CLUB_ADMIN ? "administrador do" : "professor no";
        return "Você foi convidado para ser " + role + " " + clubName + ".\n\n"
                + "Aceite o convite em: " + link + "\n\n"
                + "O convite vale por 7 dias.";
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
