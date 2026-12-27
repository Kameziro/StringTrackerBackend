package br.com.stringtracker.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

import java.util.List;
import java.util.Map;

@RegisterRestClient(configKey = "expo-push")
@Path("/--/api/v2/push")
public interface ExpoPushClient {

    @POST
    @Path("/send")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    ExpoPushResponse send(List<ExpoPushMessage> messages);

    /** Um ticket por mensagem, na mesma ordem. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record ExpoPushResponse(List<ExpoPushTicket> data) {
    }

    /** Em caso de erro, {@code details.error} traz o código (ex.: DeviceNotRegistered). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record ExpoPushTicket(String status, Map<String, Object> details) {
    }

    /** Resposta de uma requisição recusada inteira. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record ExpoPushErrors(List<ExpoPushError> errors) {
    }

    /** Em PUSH_TOO_MANY_EXPERIENCE_IDS, {@code details} traz os tokens de cada projeto do Expo. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record ExpoPushError(String code, Map<String, Object> details) {
    }

    record ExpoPushMessage(
            String to,
            String title,
            String body,
            Map<String, Object> data,
            String sound
    ) {
        public static ExpoPushMessage of(String to, String title, String body, Map<String, Object> data) {
            return new ExpoPushMessage(to, title, body, data, "default");
        }
    }
}
