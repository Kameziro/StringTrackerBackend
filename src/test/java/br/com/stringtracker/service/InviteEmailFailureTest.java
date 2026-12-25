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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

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
        long clubId = QuarkusTransaction.requiringNew().call(() -> fixtures.club("Sem SMTP").getId());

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
}
