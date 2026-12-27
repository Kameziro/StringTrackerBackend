package br.com.stringtracker.service;

import br.com.stringtracker.client.ExpoPushClient;
import br.com.stringtracker.client.ExpoPushClient.ExpoPushErrors;
import br.com.stringtracker.client.ExpoPushClient.ExpoPushMessage;
import br.com.stringtracker.client.ExpoPushClient.ExpoPushResponse;
import br.com.stringtracker.client.ExpoPushClient.ExpoPushTicket;
import br.com.stringtracker.dto.RegisterDeviceTokenRequest;
import br.com.stringtracker.repository.DeviceTokenRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Push pela API do Expo. O envio acontece depois do commit, fora da thread da requisição e sem conexão do banco
 * presa; uma falha é só registrada.
 */
@ApplicationScoped
public class ExpoPushService {

    private static final Logger LOG = Logger.getLogger(ExpoPushService.class);

    /** Máximo de mensagens que o Expo aceita por requisição. */
    private static final int CHUNK_SIZE = 100;
    private static final String DEVICE_NOT_REGISTERED = "DeviceNotRegistered";
    private static final String SEVERAL_PROJECTS = "PUSH_TOO_MANY_EXPERIENCE_IDS";

    private record Device(Long id, String token) {
    }

    @Inject
    DeviceTokenRepository deviceTokenRepository;

    @Inject
    AfterCommitExecutor afterCommit;

    @Inject
    @RestClient
    ExpoPushClient expoPushClient;

    public void notifyUsers(
            Collection<Long> userIds,
            String title,
            String body,
            Map<String, Object> data
    ) {
        if (userIds == null || userIds.isEmpty()) {
            return;
        }
        List<Long> recipients = List.copyOf(userIds);
        Map<String, Object> payload = data != null ? Map.copyOf(data) : Map.of();
        afterCommit.execute(() -> send(recipients, title, body, payload));
    }

    public void notifyUser(Long userId, String title, String body, Map<String, Object> data) {
        notifyUsers(List.of(userId), title, body, data);
    }

    public Map<String, Object> gameData(Long gameId) {
        Map<String, Object> data = new HashMap<>();
        data.put("gameId", String.valueOf(gameId));
        data.put("type", "open_game");
        return data;
    }

    private void send(List<Long> userIds, String title, String body, Map<String, Object> data) {
        List<Device> devices = QuarkusTransaction.requiringNew().call(() ->
                deviceTokenRepository.findByUserIds(userIds).stream()
                        // Registros antigos aceitavam qualquer texto; o Expo recusaria a requisição inteira.
                        .filter(token -> token.getExpoPushToken().matches(RegisterDeviceTokenRequest.EXPO_TOKEN))
                        .map(token -> new Device(token.getId(), token.getExpoPushToken()))
                        .toList());
        if (devices.isEmpty()) {
            LOG.debugf("No device tokens for users %s", userIds);
            return;
        }
        List<Long> unregistered = new ArrayList<>();
        for (int from = 0; from < devices.size(); from += CHUNK_SIZE) {
            List<Device> chunk = devices.subList(from, Math.min(from + CHUNK_SIZE, devices.size()));
            sendChunk(chunk, title, body, data, unregistered);
        }
        if (!unregistered.isEmpty()) {
            QuarkusTransaction.requiringNew().run(() ->
                    deviceTokenRepository.excludeByIds(unregistered, Instant.now()));
        }
    }

    /**
     * Envia um lote. O Expo recusa o lote inteiro por causa de um só token (de outro app, por exemplo): nesse caso
     * ele é dividido, e os outros aparelhos recebem o aviso.
     */
    private void sendChunk(List<Device> chunk, String title, String body, Map<String, Object> data,
                           List<Long> unregistered) {
        List<ExpoPushMessage> messages = chunk.stream()
                .map(device -> ExpoPushMessage.of(device.token(), title, body, data))
                .toList();
        try {
            collectUnregistered(chunk, expoPushClient.send(messages), unregistered);
        } catch (WebApplicationException ex) {
            if (ex.getResponse().getStatus() == 400 && chunk.size() > 1) {
                for (List<Device> part : split(chunk, ex.getResponse())) {
                    sendChunk(part, title, body, data, unregistered);
                }
                return;
            }
            LOG.warnf(ex, "Failed to send Expo push to %d devices", chunk.size());
        } catch (RuntimeException ex) {
            LOG.warnf(ex, "Failed to send Expo push to %d devices", chunk.size());
        }
    }

    /**
     * Divide um lote recusado: um lote por projeto, quando o Expo diz de qual é cada token, para poucos tokens de
     * fora não multiplicarem as requisições. Sem essa informação, ao meio.
     */
    private static List<List<Device>> split(List<Device> chunk, Response refusal) {
        Map<String, String> projects = projectsByToken(refusal);
        Map<String, List<Device>> parts = chunk.stream()
                .collect(Collectors.groupingBy(device -> projects.getOrDefault(device.token(), "")));
        if (parts.size() > 1) {
            return List.copyOf(parts.values());
        }
        int middle = chunk.size() / 2;
        return List.of(chunk.subList(0, middle), chunk.subList(middle, chunk.size()));
    }

    private static Map<String, String> projectsByToken(Response refusal) {
        Map<String, String> projects = new HashMap<>();
        try {
            refusal.readEntity(ExpoPushErrors.class).errors().stream()
                    .filter(error -> SEVERAL_PROJECTS.equals(error.code()))
                    .forEach(error -> error.details().forEach((project, tokens) ->
                            ((List<?>) tokens).forEach(token -> projects.put(String.valueOf(token), project))));
        } catch (RuntimeException ex) {
            LOG.debug("Unexpected Expo error body", ex);
        }
        return projects;
    }

    /** A resposta traz um ticket por mensagem, na mesma ordem. */
    private static void collectUnregistered(List<Device> chunk, ExpoPushResponse response, List<Long> unregistered) {
        List<ExpoPushTicket> tickets = response != null ? response.data() : null;
        if (tickets == null || tickets.size() != chunk.size()) {
            return;
        }
        for (int i = 0; i < chunk.size(); i++) {
            ExpoPushTicket ticket = tickets.get(i);
            if (ticket != null && ticket.details() != null
                    && DEVICE_NOT_REGISTERED.equals(ticket.details().get("error"))) {
                unregistered.add(chunk.get(i).id());
            }
        }
    }
}
