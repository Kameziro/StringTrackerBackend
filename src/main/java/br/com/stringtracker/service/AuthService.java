package br.com.stringtracker.service;

import br.com.stringtracker.client.KeycloakAdminClient;
import br.com.stringtracker.client.KeycloakTokenClient;
import br.com.stringtracker.dto.LoginResponse;
import br.com.stringtracker.model.City;
import br.com.stringtracker.model.User;
import br.com.stringtracker.repository.CityRepository;
import br.com.stringtracker.repository.UserRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

@ApplicationScoped
public class AuthService {

    private static final Logger LOG = Logger.getLogger(AuthService.class);

    @Inject
    @RestClient
    KeycloakTokenClient keycloakTokenClient;

    @Inject
    @RestClient
    KeycloakAdminClient keycloakAdminClient;

    @Inject
    UserRepository userRepository;

    @Inject
    CityRepository cityRepository;

    @Inject
    AccountEmailService accountEmails;

    @ConfigProperty(name = "auth.keycloak.client-id")
    String clientId;

    @ConfigProperty(name = "auth.keycloak.realm")
    String realm;

    @ConfigProperty(name = "auth.keycloak.admin-username")
    String adminUsername;

    @ConfigProperty(name = "auth.keycloak.admin-password")
    String adminPassword;

    public LoginResponse login(String username, String password) {
        LoginResponse tokens = authenticate(username, password, null);
        accountEmails.sendFirstConfirmationOnLogin(extractJwtSubject(tokens.getAccessToken()));
        return tokens;
    }

    /** {@code displayName} completa o cadastro antigo sem nome no Keycloak; nulo usa o nome do perfil local. */
    private LoginResponse authenticate(String username, String password, String displayName) {
        try {
            return passwordGrant(username, password);
        } catch (IncompleteIdentityProfileException incomplete) {
            // O Keycloak só responde isto depois de conferir a senha. Pode ser um cadastro antigo sem lastName
            // (VERIFY_PROFILE) ou outra ação pendente, como a troca de senha, que não cabe à API dispensar.
            if (completeMissingName(username.trim().toLowerCase(), displayName)) {
                try {
                    return passwordGrant(username, password);
                } catch (IncompleteIdentityProfileException stillPending) {
                    // Sobrou outra ação além do nome.
                }
            }
            throw new InvalidCredentialsException(
                    "Sua conta tem uma pendência de acesso. Crie uma nova senha ou fale com o suporte.");
        }
    }

    private LoginResponse passwordGrant(String username, String password) {
        final KeycloakTokenClient.TokenResponse token;
        try {
            token = keycloakTokenClient.passwordGrant("password", clientId, username, password);
        } catch (WebApplicationException e) {
            int status = e.getResponse() != null ? e.getResponse().getStatus() : 0;
            String body = readErrorBody(e);
            LOG.warnf("Keycloak password grant failed status=%d body=%s", status, body);
            if (status == 400 || status == 401) {
                if (body != null && body.contains("Account is not fully set up")) {
                    throw new IncompleteIdentityProfileException();
                }
                throw new InvalidCredentialsException("Usuário ou senha inválidos");
            }
            throw new IdentityProviderUnavailableException(
                    "Provedor de identidade indisponível", e);
        } catch (ProcessingException e) {
            throw new IdentityProviderUnavailableException(
                    "Não foi possível contactar o provedor de identidade", e);
        }

        if (token == null || token.accessToken() == null || token.accessToken().isBlank()) {
            throw new IdentityProviderUnavailableException(
                    "Provedor de identidade não retornou access_token");
        }
        return toLoginResponse(token);
    }

    public LoginResponse refresh(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw new InvalidCredentialsException("Sessão expirada. Faça login novamente.");
        }
        final KeycloakTokenClient.TokenResponse token;
        try {
            token = keycloakTokenClient.refreshGrant("refresh_token", clientId, refreshToken);
        } catch (WebApplicationException e) {
            int status = e.getResponse() != null ? e.getResponse().getStatus() : 0;
            String body = readErrorBody(e);
            LOG.warnf("Keycloak refresh grant failed status=%d body=%s", status, body);
            if (status == 400 || status == 401) {
                throw new InvalidCredentialsException("Sessão expirada. Faça login novamente.");
            }
            throw new IdentityProviderUnavailableException(
                    "Provedor de identidade indisponível", e);
        } catch (ProcessingException e) {
            throw new IdentityProviderUnavailableException(
                    "Não foi possível contactar o provedor de identidade", e);
        }

        if (token == null || token.accessToken() == null || token.accessToken().isBlank()) {
            throw new IdentityProviderUnavailableException(
                    "Provedor de identidade não retornou access_token");
        }
        return toLoginResponse(token);
    }

    /**
     * Revoga o refresh token no Keycloak. Falhas de rede/IdP não impedem o logout local.
     */
    public void logout(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            return;
        }
        try (Response response = keycloakAdminClient.logout(realm, clientId, refreshToken)) {
            int status = response.getStatus();
            if (status >= 400) {
                LOG.warnf("Keycloak logout returned status=%d", status);
            }
        } catch (WebApplicationException | ProcessingException e) {
            LOG.warnf(e, "Keycloak logout failed — local session still cleared by client");
        }
    }

    private static LoginResponse toLoginResponse(KeycloakTokenClient.TokenResponse token) {
        long expiresIn = token.expiresIn() > 0 ? token.expiresIn() : 300;
        long refreshExpiresIn = token.refreshExpiresIn() > 0 ? token.refreshExpiresIn() : 0;
        String refresh = token.refreshToken() != null ? token.refreshToken() : "";
        return LoginResponse.bearer(token.accessToken(), expiresIn, refresh, refreshExpiresIn);
    }

    /** Preenche o nome que falta na conta do Keycloak. Falso, sem mudar nada, se ele já está completo. */
    private boolean completeMissingName(String emailOrUsername, String displayName) {
        String authorization = "Bearer " + fetchAdminToken();
        KeycloakAdminClient.KeycloakUser kcUser;
        try {
            List<KeycloakAdminClient.KeycloakUser> users =
                    keycloakAdminClient.findUsersByEmail(realm, authorization, emailOrUsername, true);
            if (users == null || users.isEmpty()) {
                users = keycloakAdminClient.findUsersByUsername(realm, authorization, emailOrUsername, true);
            }
            kcUser = users == null || users.isEmpty() ? null : users.get(0);
        } catch (WebApplicationException | ProcessingException e) {
            throw new IdentityProviderUnavailableException(
                    "Não foi possível completar o perfil no provedor de identidade", e);
        }
        if (kcUser == null || kcUser.id() == null || !kcUser.hasIncompleteName()) {
            return false;
        }
        LOG.infof("Completing incomplete IdP profile id=%s", kcUser.id());
        String name = displayName != null ? displayName : QuarkusTransaction.requiringNew().call(() ->
                userRepository.findByKeycloakId(kcUser.id()).map(User::getName).orElse(null));
        updateKeycloakUser(authorization, kcUser.id(),
                KeycloakAdminClient.UpdateUserPayload.missingName(kcUser, name));
        return true;
    }

    /**
     * Indica se o e-mail pode ser usado no cadastro (não existe no Postgres nem no Keycloak).
     */
    public boolean isEmailAvailable(String email) {
        String normalizedEmail = email == null ? "" : email.trim().toLowerCase();
        if (normalizedEmail.isBlank()) {
            return false;
        }
        if (hasLocalUser(normalizedEmail)) {
            return false;
        }
        String adminToken = fetchAdminToken();
        String authorization = "Bearer " + adminToken;
        try {
            List<KeycloakAdminClient.KeycloakUser> users =
                    keycloakAdminClient.findUsersByEmail(realm, authorization, normalizedEmail, true);
            return users == null || users.isEmpty();
        } catch (WebApplicationException | ProcessingException e) {
            throw new IdentityProviderUnavailableException(
                    "Não foi possível verificar o e-mail no provedor de identidade", e);
        }
    }

    /** Conta recém-criada (ou retomada): tokens de login e o espelho local, já gravado (desligado da sessão). */
    public record Registration(LoginResponse tokens, User user) {
    }

    /**
     * Cadastro completo: Keycloak + usuário local com categoria/cidade.
     * Chamado só depois que o app coletou e-mail, nome, senha, perfil e termos.
     */
    public LoginResponse register(
            String email,
            String password,
            String name,
            Integer category,
            Long cityId
    ) {
        if (category == null || category < 1 || category > 8) {
            throw new BadRequestException("Categoria inválida");
        }
        return createAccount(email, password, name, category, cityId).tokens();
    }

    /**
     * Cadastro do convidado na página do convite do painel: igual ao do app, mas a categoria é
     * opcional (sem ela o jogador a completa depois, no perfil do app). Só o convite chama isto.
     */
    public Registration registerInvitee(
            String email,
            String password,
            String name,
            Integer category,
            Long cityId
    ) {
        if (category != null && (category < 1 || category > 8)) {
            throw new BadRequestException("Categoria inválida");
        }
        return createAccount(email, password, name, category, cityId);
    }

    /**
     * As chamadas ao Keycloak são lentas e ficam fora de transação: segurar uma conexão do banco durante elas
     * esgotaria o pool com poucos cadastros ao mesmo tempo. O banco só entra em transações curtas, antes e depois.
     */
    private Registration createAccount(
            String email,
            String password,
            String name,
            Integer category,
            Long cityId
    ) {
        String normalizedEmail = email.trim().toLowerCase();
        if (name == null || name.isBlank()) {
            throw new BadRequestException("Nome é obrigatório no cadastro");
        }
        if (cityId == null) {
            throw new BadRequestException("Cidade é obrigatória no cadastro");
        }
        if (!QuarkusTransaction.requiringNew().call(() -> cityRepository.findByIdOptional(cityId).isPresent())) {
            throw new NotFoundException("Cidade não encontrada");
        }
        String displayName = name.trim();

        LoginResponse tokens;
        try {
            createKeycloakUser(fetchAdminToken(), normalizedEmail, displayName, password);
            tokens = authenticate(normalizedEmail, password, displayName);
        } catch (UserAlreadyExistsException exists) {
            tokens = resumeInterruptedRegistration(normalizedEmail, displayName, password);
        }
        String keycloakId = extractJwtSubject(tokens.getAccessToken());
        User user = QuarkusTransaction.requiringNew().call(() ->
                ensureLocalUser(keycloakId, normalizedEmail, displayName, category, cityId));
        accountEmails.sendConfirmation(user.getId());
        return new Registration(tokens, user);
    }

    /**
     * Conta no Keycloak sem espelho local: só a senha certa retoma o cadastro, e até ela ser conferida nada muda na
     * conta. Se não bater (ou a conta estiver desativada), é tratada como e-mail já cadastrado.
     */
    private LoginResponse resumeInterruptedRegistration(String email, String displayName, String password) {
        if (hasLocalUser(email)) {
            throw new UserAlreadyExistsException("Já existe uma conta com este e-mail");
        }
        LOG.info("User already in IdP without local profile, attempting to resume the registration");
        try {
            return authenticate(email, password, displayName);
        } catch (InvalidCredentialsException e) {
            throw new UserAlreadyExistsException("Já existe uma conta com este e-mail");
        }
    }

    private boolean hasLocalUser(String email) {
        return QuarkusTransaction.requiringNew().call(() -> userRepository.findByEmail(email).isPresent());
    }

    /**
     * Troca a senha com o link recebido por e-mail e encerra as sessões abertas. Não reativa conta desativada.
     * Falso se o link já foi usado, venceu ou não existe.
     */
    public boolean resetPassword(String token, String newPassword) {
        AccountEmailService.PasswordReset reset = accountEmails.claimPasswordReset(token).orElse(null);
        if (reset == null) {
            return false;
        }
        try {
            String authorization = "Bearer " + fetchAdminToken();
            applyPassword(authorization, reset.keycloakId(), newPassword);
            endSessions(authorization, reset.keycloakId());
        } catch (RuntimeException e) {
            accountEmails.releasePasswordReset(reset);
            throw e;
        }
        accountEmails.completePasswordReset(reset);
        return true;
    }

    private void endSessions(String authorization, String userId) {
        try (Response response = keycloakAdminClient.endSessions(realm, userId, authorization)) {
            if (response.getStatus() >= 300) {
                throw new IdentityProviderUnavailableException(
                        "Falha ao encerrar as sessões no provedor de identidade (" + response.getStatus() + ")");
            }
        } catch (WebApplicationException | ProcessingException e) {
            throw new IdentityProviderUnavailableException(
                    "Não foi possível encerrar as sessões no provedor de identidade", e);
        }
    }

    private void createKeycloakUser(
            String adminToken,
            String email,
            String displayName,
            String password
    ) {
        String authorization = "Bearer " + adminToken;
        String userId;
        try (Response createResponse = keycloakAdminClient.createUser(
                realm,
                authorization,
                KeycloakAdminClient.CreateUserPayload.of(email, displayName)
        )) {
            int status = createResponse.getStatus();
            if (status == 409) {
                throw new UserAlreadyExistsException("Já existe uma conta com este e-mail");
            }
            if (status != 201 && status != 204) {
                String body = createResponse.hasEntity() ? createResponse.readEntity(String.class) : "";
                LOG.errorf("Keycloak createUser status=%d body=%s", status, body);
                throw new IdentityProviderUnavailableException(
                        "Falha ao criar usuário no provedor de identidade (" + status + ")");
            }
            userId = extractUserId(createResponse);
        } catch (UserAlreadyExistsException e) {
            throw e;
        } catch (WebApplicationException e) {
            int status = e.getResponse() != null ? e.getResponse().getStatus() : 0;
            LOG.warnf("Keycloak createUser exception status=%d body=%s", status, readErrorBody(e));
            if (status == 409) {
                throw new UserAlreadyExistsException("Já existe uma conta com este e-mail");
            }
            throw new IdentityProviderUnavailableException(
                    "Falha ao criar usuário no provedor de identidade", e);
        } catch (ProcessingException e) {
            throw new IdentityProviderUnavailableException(
                    "Não foi possível contactar o provedor de identidade", e);
        }

        if (userId == null || userId.isBlank()) {
            throw new IdentityProviderUnavailableException(
                    "Provedor de identidade não retornou o id do usuário criado");
        }

        applyPassword(authorization, userId, password);
    }

    private void updateKeycloakUser(
            String authorization,
            String userId,
            KeycloakAdminClient.UpdateUserPayload payload
    ) {
        try (Response updateResponse = keycloakAdminClient.updateUser(
                realm,
                userId,
                authorization,
                payload
        )) {
            int status = updateResponse.getStatus();
            if (status != 204 && status != 200) {
                String body = updateResponse.hasEntity() ? updateResponse.readEntity(String.class) : "";
                LOG.errorf("Keycloak updateUser status=%d body=%s", status, body);
                throw new IdentityProviderUnavailableException(
                        "Falha ao completar perfil no provedor de identidade (" + status + ")");
            }
        } catch (WebApplicationException e) {
            throw new IdentityProviderUnavailableException(
                    "Falha ao completar perfil no provedor de identidade", e);
        } catch (ProcessingException e) {
            throw new IdentityProviderUnavailableException(
                    "Não foi possível completar o perfil no provedor de identidade", e);
        }
    }

    private void applyPassword(String authorization, String userId, String password) {
        try (Response resetResponse = keycloakAdminClient.resetPassword(
                realm,
                userId,
                authorization,
                KeycloakAdminClient.Credential.password(password)
        )) {
            int status = resetResponse.getStatus();
            if (status != 204 && status != 200) {
                String body = resetResponse.hasEntity() ? resetResponse.readEntity(String.class) : "";
                LOG.errorf("Keycloak resetPassword status=%d body=%s", status, body);
                throw new IdentityProviderUnavailableException(
                        "Falha ao definir senha no provedor de identidade (" + status + ")");
            }
        } catch (WebApplicationException e) {
            LOG.warnf("Keycloak resetPassword exception status=%d body=%s",
                    e.getResponse() != null ? e.getResponse().getStatus() : 0,
                    readErrorBody(e));
            throw new IdentityProviderUnavailableException(
                    "Falha ao definir senha no provedor de identidade", e);
        } catch (ProcessingException e) {
            throw new IdentityProviderUnavailableException(
                    "Não foi possível definir a senha no provedor de identidade", e);
        }
    }

    private User ensureLocalUser(
            String keycloakId,
            String email,
            String name,
            Integer category,
            Long cityId
    ) {
        if (keycloakId == null || keycloakId.isBlank()) {
            throw new IdentityProviderUnavailableException(
                    "Token do provedor de identidade sem subject — cadastro não espelhado");
        }
        City city = cityRepository.findById(cityId);
        var existing = userRepository.findByKeycloakId(keycloakId);
        if (existing.isPresent()) {
            User user = existing.get();
            user.setName(name);
            if (category != null) {
                user.setCategory(category);
            }
            user.setCity(city);
            return user;
        }
        User user = new User();
        user.setKeycloakId(keycloakId);
        user.setEmail(email);
        user.setName(name);
        user.setCategory(category);
        user.setCity(city);
        userRepository.persist(user);
        LOG.infof("Local user created id=%s", keycloakId);
        return user;
    }

    private String fetchAdminToken() {
        try {
            KeycloakAdminClient.AdminTokenResponse token = keycloakAdminClient.adminPasswordGrant(
                    "password",
                    "admin-cli",
                    adminUsername,
                    adminPassword
            );
            if (token == null || token.accessToken() == null || token.accessToken().isBlank()) {
                throw new IdentityProviderUnavailableException(
                        "Admin do provedor de identidade não retornou access_token");
            }
            return token.accessToken();
        } catch (WebApplicationException | ProcessingException e) {
            throw new IdentityProviderUnavailableException(
                    "Não foi possível autenticar no admin do provedor de identidade", e);
        }
    }

    private static String extractUserId(Response response) {
        String location = response.getHeaderString("Location");
        if (location == null || location.isBlank()) {
            return null;
        }
        int slash = location.lastIndexOf('/');
        if (slash < 0 || slash == location.length() - 1) {
            return null;
        }
        return location.substring(slash + 1);
    }

    private static String extractJwtSubject(String accessToken) {
        try {
            String[] parts = accessToken.split("\\.");
            if (parts.length < 2) {
                return null;
            }
            String json = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            int key = json.indexOf("\"sub\"");
            if (key < 0) {
                return null;
            }
            int colon = json.indexOf(':', key);
            int firstQuote = json.indexOf('"', colon + 1);
            int secondQuote = json.indexOf('"', firstQuote + 1);
            if (firstQuote < 0 || secondQuote < 0) {
                return null;
            }
            return json.substring(firstQuote + 1, secondQuote);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static String readErrorBody(WebApplicationException e) {
        try {
            if (e.getResponse() != null && e.getResponse().hasEntity()) {
                return e.getResponse().readEntity(String.class);
            }
        } catch (RuntimeException ignored) {
            // ignore
        }
        return "";
    }
}
