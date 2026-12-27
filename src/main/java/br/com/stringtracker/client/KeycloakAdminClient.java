package br.com.stringtracker.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.RestHeader;

import java.util.List;

@RegisterRestClient(configKey = "keycloak-admin")
public interface KeycloakAdminClient {

    @POST
    @Path("/realms/master/protocol/openid-connect/token")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.APPLICATION_JSON)
    AdminTokenResponse adminPasswordGrant(
            @RestForm("grant_type") String grantType,
            @RestForm("client_id") String clientId,
            @RestForm("username") String username,
            @RestForm("password") String password
    );

    @POST
    @Path("/admin/realms/{realm}/users")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    Response createUser(
            @PathParam("realm") String realm,
            @RestHeader("Authorization") String authorization,
            CreateUserPayload payload
    );

    @GET
    @Path("/admin/realms/{realm}/users")
    @Produces(MediaType.APPLICATION_JSON)
    List<KeycloakUser> findUsersByEmail(
            @PathParam("realm") String realm,
            @RestHeader("Authorization") String authorization,
            @QueryParam("email") String email,
            @QueryParam("exact") boolean exact
    );

    @GET
    @Path("/admin/realms/{realm}/users")
    @Produces(MediaType.APPLICATION_JSON)
    List<KeycloakUser> findUsersByUsername(
            @PathParam("realm") String realm,
            @RestHeader("Authorization") String authorization,
            @QueryParam("username") String username,
            @QueryParam("exact") boolean exact
    );

    @PUT
    @Path("/admin/realms/{realm}/users/{userId}")
    @Consumes(MediaType.APPLICATION_JSON)
    Response updateUser(
            @PathParam("realm") String realm,
            @PathParam("userId") String userId,
            @RestHeader("Authorization") String authorization,
            UpdateUserPayload payload
    );

    @PUT
    @Path("/admin/realms/{realm}/users/{userId}/reset-password")
    @Consumes(MediaType.APPLICATION_JSON)
    Response resetPassword(
            @PathParam("realm") String realm,
            @PathParam("userId") String userId,
            @RestHeader("Authorization") String authorization,
            Credential credential
    );

    /** Encerra todas as sessões do usuário: os refresh tokens dele deixam de valer. */
    @POST
    @Path("/admin/realms/{realm}/users/{userId}/logout")
    Response endSessions(
            @PathParam("realm") String realm,
            @PathParam("userId") String userId,
            @RestHeader("Authorization") String authorization
    );

    @POST
    @Path("/realms/{realm}/protocol/openid-connect/logout")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    Response logout(
            @PathParam("realm") String realm,
            @RestForm("client_id") String clientId,
            @RestForm("refresh_token") String refreshToken
    );

    @JsonIgnoreProperties(ignoreUnknown = true)
    record AdminTokenResponse(
            @JsonProperty("access_token") String accessToken
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record KeycloakUser(
            String id,
            String email,
            String username,
            String firstName,
            String lastName,
            List<String> requiredActions
    ) {
        public KeycloakUser(String id, String email, String username) {
            this(id, email, username, null, null, List.of());
        }

        public boolean hasIncompleteName() {
            return isBlank(firstName) || isBlank(lastName);
        }
    }

    /** A senha vai junto: em outra chamada, uma falha no meio deixaria a conta sem senha e o e-mail preso a ela. */
    record CreateUserPayload(
            String username,
            String email,
            boolean enabled,
            boolean emailVerified,
            String firstName,
            String lastName,
            List<Credential> credentials
    ) {
        public static CreateUserPayload of(String email, String name, String password) {
            NameParts parts = NameParts.from(email, name);
            String normalized = email.trim().toLowerCase();
            return new CreateUserPayload(
                    normalized,
                    normalized,
                    true,
                    false,
                    parts.firstName(),
                    parts.lastName(),
                    List.of(Credential.password(password))
            );
        }
    }

    /**
     * Completa o nome exigido pelo User Profile do Keycloak. O que vai nulo não é enviado e fica como está: o resto da
     * conta (ativa ou não, e-mail) nunca muda por aqui, e das ações pendentes só sai a do perfil.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record UpdateUserPayload(String firstName, String lastName, List<String> requiredActions) {

        private static final String VERIFY_PROFILE = "VERIFY_PROFILE";

        public static UpdateUserPayload missingName(KeycloakUser user, String name) {
            NameParts parts = NameParts.from(user.email(), name);
            List<String> pending = user.requiredActions();
            return new UpdateUserPayload(
                    isBlank(user.firstName()) ? parts.firstName() : user.firstName(),
                    isBlank(user.lastName()) ? parts.lastName() : user.lastName(),
                    pending != null && pending.contains(VERIFY_PROFILE)
                            ? pending.stream().filter(action -> !VERIFY_PROFILE.equals(action)).toList()
                            : null
            );
        }
    }

    record NameParts(String firstName, String lastName) {
        static NameParts from(String email, String name) {
            String fallback = email == null || email.isBlank() ? "Jogador" : email.split("@")[0];
            String trimmed = name == null || name.isBlank() ? fallback : name.trim();
            String[] tokens = trimmed.split("\\s+", 2);
            String first = tokens[0].isBlank() ? fallback : tokens[0];
            // Keycloak VERIFY_PROFILE exige lastName — usa placeholder se só houver um nome.
            String last = tokens.length > 1 && !tokens[1].isBlank() ? tokens[1] : first;
            return new NameParts(first, last);
        }
    }

    record Credential(String type, String value, boolean temporary) {
        public static Credential password(String value) {
            return new Credential("password", value, false);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
