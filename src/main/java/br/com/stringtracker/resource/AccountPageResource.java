package br.com.stringtracker.resource;

import br.com.stringtracker.dto.MessageResponse;
import br.com.stringtracker.dto.PasswordRecoveryRequest;
import br.com.stringtracker.model.AccountTokenPurpose;
import br.com.stringtracker.service.AccountEmailService;
import br.com.stringtracker.service.AuthService;
import br.com.stringtracker.service.IdentityProviderUnavailableException;
import jakarta.annotation.security.PermitAll;
import jakarta.inject.Inject;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import static br.com.stringtracker.resource.HtmlPage.escape;
import static jakarta.ws.rs.core.Response.Status.BAD_GATEWAY;
import static jakarta.ws.rs.core.Response.Status.BAD_REQUEST;
import static jakarta.ws.rs.core.Response.Status.GONE;
import static jakarta.ws.rs.core.Response.Status.OK;

/**
 * Confirmação do e-mail e nova senha. O GET só mostra a página e quem age é o POST: leitores de e-mail abrem os links
 * sozinhos para examiná-los, e isso não pode gastar o link nem confirmar nada.
 */
@Path("/api/auth")
@PermitAll
@Produces(MediaType.TEXT_HTML)
public class AccountPageResource {

    private static final int MIN_PASSWORD = 6;
    private static final int MAX_PASSWORD = 128;
    /** Igual com ou sem conta: a resposta não diz se o e-mail está cadastrado. */
    private static final String RECOVERY_MESSAGE = "Se houver uma conta com este e-mail, enviamos um link para criar uma "
            + "nova senha. Confira também o spam. Um novo link só pode ser pedido depois de 15 minutos.";

    @Inject
    AuthService authService;

    @Inject
    AccountEmailService accountEmails;

    @GET
    @Path("/email-confirmation")
    public Response confirmationPage(@QueryParam("token") @DefaultValue("") String token) {
        return accountEmails.findEmail(token, AccountTokenPurpose.EMAIL_CONFIRMATION)
                .map(email -> HtmlPage.of(OK, "Confirmar e-mail", """
                        <p>Confirme que <strong>%s</strong> é seu e que foi você que criou esta conta no Padel Match.</p>
                        <form method="post" action="/api/auth/email-confirmation">
                        <input type="hidden" name="token" value="%s">
                        <button type="submit">Confirmar e-mail</button>
                        </form>
                        <p>Não criou esta conta? Não confirme: <a href="/api/auth/password-recovery">crie uma nova \
                        senha</a> para ficar com ela.</p>
                        """.formatted(escape(email), escape(token))))
                .orElseGet(AccountPageResource::confirmationUnavailable);
    }

    @POST
    @Path("/email-confirmation")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public Response confirmEmail(@FormParam("token") @DefaultValue("") String token) {
        if (!accountEmails.confirmEmail(token)) {
            return confirmationUnavailable();
        }
        return HtmlPage.of(OK, "E-mail confirmado", "<p>Pronto. Você já pode voltar ao app.</p>");
    }

    private static Response confirmationUnavailable() {
        return HtmlPage.of(GONE, "Link indisponível",
                "<p>Este link já foi usado ou venceu. Se você já confirmou o e-mail, não precisa fazer mais nada.</p>");
    }

    /** Pedido feito pelo app. */
    @POST
    @Path("/password-recovery")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response requestRecovery(@NotNull @Valid PasswordRecoveryRequest request) {
        accountEmails.requestPasswordReset(request.email());
        return Response.accepted(new MessageResponse(RECOVERY_MESSAGE)).build();
    }

    @GET
    @Path("/password-recovery")
    public Response recoveryPage() {
        return HtmlPage.of(OK, "Esqueci minha senha", """
                <form method="post" action="/api/auth/password-recovery">
                <label for="email">E-mail da conta</label>
                <input id="email" name="email" type="email" maxlength="255" autocomplete="email" required>
                <button type="submit">Enviar link</button>
                </form>
                """);
    }

    @POST
    @Path("/password-recovery")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public Response requestRecoveryFromPage(@FormParam("email") @DefaultValue("") String email) {
        accountEmails.requestPasswordReset(email);
        return HtmlPage.of(OK, "Confira seu e-mail", "<p>" + RECOVERY_MESSAGE + "</p>");
    }

    @GET
    @Path("/password-reset")
    public Response newPasswordPage(@QueryParam("token") @DefaultValue("") String token) {
        return newPasswordForm(token, null);
    }

    @POST
    @Path("/password-reset")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public Response resetPassword(
            @FormParam("token") @DefaultValue("") String token,
            @FormParam("password") @DefaultValue("") String password,
            @FormParam("confirmation") @DefaultValue("") String confirmation
    ) {
        if (password.isBlank() || password.length() < MIN_PASSWORD || password.length() > MAX_PASSWORD) {
            return newPasswordForm(token, "A senha precisa ter de 6 a 128 caracteres.");
        }
        if (!password.equals(confirmation)) {
            return newPasswordForm(token, "As duas senhas não são iguais.");
        }
        try {
            if (!authService.resetPassword(token, password)) {
                return resetUnavailable();
            }
        } catch (IdentityProviderUnavailableException e) {
            return HtmlPage.of(BAD_GATEWAY, "Não foi possível trocar a senha",
                    "<p>Tente de novo em alguns minutos, pelo mesmo link do e-mail.</p>");
        }
        return HtmlPage.of(OK, "Senha alterada",
                "<p>Entre no app com a nova senha. As sessões que estavam abertas foram encerradas.</p>");
    }

    private Response newPasswordForm(String token, String error) {
        return accountEmails.findEmail(token, AccountTokenPurpose.PASSWORD_RESET)
                .map(email -> HtmlPage.of(error == null ? OK : BAD_REQUEST, "Nova senha", """
                        %s<p>Conta: <strong>%s</strong></p>
                        <form method="post" action="/api/auth/password-reset">
                        <input type="hidden" name="token" value="%s">
                        <label for="password">Nova senha</label>
                        <input id="password" name="password" type="password" minlength="%d" maxlength="%d" \
                        autocomplete="new-password" required>
                        <label for="confirmation">Repita a nova senha</label>
                        <input id="confirmation" name="confirmation" type="password" autocomplete="new-password" required>
                        <button type="submit">Trocar senha</button>
                        </form>
                        """.formatted(error == null ? "" : "<p class=\"erro\">" + escape(error) + "</p>\n",
                        escape(email), escape(token), MIN_PASSWORD, MAX_PASSWORD)))
                .orElseGet(AccountPageResource::resetUnavailable);
    }

    private static Response resetUnavailable() {
        return HtmlPage.of(GONE, "Link indisponível", "<p>Este link já foi usado ou venceu. "
                + "<a href=\"/api/auth/password-recovery\">Peça um novo</a>.</p>");
    }
}
