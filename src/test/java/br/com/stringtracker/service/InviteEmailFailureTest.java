package br.com.stringtracker.service;

import br.com.stringtracker.dto.InviteResponse;
import br.com.stringtracker.model.InviteKind;
import br.com.stringtracker.support.ScheduleFixtures;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Com o envio de verdade ligado (nos outros testes ele é simulado): sem servidor de e-mail o convite continua valendo. */
@QuarkusTest
@TestProfile(InviteEmailFailureTest.RealMailer.class)
class InviteEmailFailureTest {

    private static final String INVITER = "kc-invite-no-smtp";

    public static class RealMailer implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "quarkus.mailer.mock", "false",
                    "quarkus.mailer.host", "127.0.0.1",
                    "quarkus.mailer.port", String.valueOf(freePort()),
                    "invite.email-timeout", "1s");
        }
    }

    @Inject
    InviteService invites;

    @Inject
    ScheduleFixtures fixtures;

    @ConfigProperty(name = "quarkus.mailer.port")
    int smtpPort;

    @Test
    @TestSecurity(user = INVITER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = INVITER)})
    void smtpRefusingTheConnection_stillIssuesAUsableInvite() {
        assertInviteWorksWithoutTheEmail();
    }

    @Test
    @TestSecurity(user = INVITER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = INVITER)})
    void smtpThatNeverAnswers_doesNotHoldTheInvite() throws IOException {
        try (ServerSocket silent = new ServerSocket(smtpPort, 10, InetAddress.getByName("127.0.0.1"))) {
            assertInviteWorksWithoutTheEmail();
        }
    }

    private void assertInviteWorksWithoutTheEmail() {
        long clubId = QuarkusTransaction.requiringNew().call(() -> {
            fixtures.user(INVITER).setPlatformAdmin(true);
            return fixtures.club("Sem SMTP").getId();
        });

        InviteResponse response = invites.inviteCoach(clubId, "professor.sem.smtp@example.com");

        assertFalse(response.emailSent());
        String token = response.link().substring(response.link().lastIndexOf('/') + 1);
        assertEquals(InviteKind.COACH, invites.describe(token).kind());
        assertEquals(clubId, invites.describe(token).clubId());
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    @TestSecurity(user = INVITER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = INVITER)})
    void smtpWithoutStartTls_neverReceivesTheMessage() throws IOException {
        List<String> received = new CopyOnWriteArrayList<>();
        try (ServerSocket plain = new ServerSocket(smtpPort, 10, InetAddress.getByName("127.0.0.1"))) {
            Thread.ofVirtual().start(() -> servePlainSmtp(plain, received));
            assertInviteWorksWithoutTheEmail();
        }
        assertTrue(received.stream().anyMatch(line -> line.startsWith("EHLO")), received.toString());
        assertTrue(received.stream().noneMatch(line -> line.startsWith("MAIL") || line.startsWith("AUTH")),
                received.toString());
    }

    /** Servidor que aceita tudo, mas não oferece STARTTLS. */
    private static void servePlainSmtp(ServerSocket server, List<String> received) {
        try (Socket socket = server.accept();
             BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
             OutputStream out = socket.getOutputStream()) {
            reply(out, "220 teste");
            boolean inMessage = false;
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                if (inMessage) {
                    if (line.equals(".")) {
                        inMessage = false;
                        reply(out, "250 ok");
                    }
                    continue;
                }
                received.add(line);
                inMessage = line.equals("DATA");
                reply(out, inMessage ? "354 envie" : "250 ok");
            }
        } catch (IOException e) {
            // O cliente desistiu ou o teste acabou.
        }
    }

    private static void reply(OutputStream out, String line) throws IOException {
        out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
