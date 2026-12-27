package br.com.stringtracker.resource;

import br.com.stringtracker.model.User;
import br.com.stringtracker.service.AccountEmailService;
import br.com.stringtracker.service.CurrentUserService;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/** Reenvio do link de confirmação ao e-mail de quem está logado. */
@Path("/api/me/email-confirmation")
@Authenticated
public class EmailConfirmationResource {

    @Inject
    CurrentUserService currentUserService;

    @Inject
    AccountEmailService accountEmails;

    /** 202: link a caminho. 204: o e-mail já está confirmado. 429: um link acabou de ser enviado. */
    @POST
    public Response resend() {
        User user = currentUserService.requireCurrentUser();
        if (user.isEmailVerified()) {
            return Response.noContent().build();
        }
        if (!accountEmails.resendConfirmation(user.getId())) {
            return Response.status(Response.Status.TOO_MANY_REQUESTS)
                    .type(MediaType.TEXT_PLAIN_TYPE.withCharset("UTF-8"))
                    .entity("O link acabou de ser enviado. Aguarde 5 minutos para pedir outro.")
                    .build();
        }
        return Response.accepted().build();
    }
}
