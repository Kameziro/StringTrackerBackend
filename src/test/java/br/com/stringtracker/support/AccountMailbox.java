package br.com.stringtracker.support;

import io.quarkus.mailer.Mail;
import io.quarkus.mailer.MockMailbox;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.fail;

/** Lê do MockMailbox os e-mails de conta, que saem numa fila à parte e por isso precisam de espera. */
@ApplicationScoped
public class AccountMailbox {

    private static final long TIMEOUT_MS = 10_000;

    @Inject
    MockMailbox mailbox;

    /** E-mails desse tipo (página do link) recebidos pelo endereço até agora. */
    public List<Mail> received(String email, String page) {
        return mailbox.getMailsSentTo(email).stream().filter(mail -> mail.getText().contains(page + "?token=")).toList();
    }

    /** Token do link mais recente desse tipo, esperando o primeiro chegar. */
    public String awaitToken(String email, String page) {
        long deadline = System.currentTimeMillis() + TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            List<Mail> mails = received(email, page);
            if (!mails.isEmpty()) {
                Matcher token = Pattern.compile(page + "\\?token=([\\w-]+)").matcher(mails.getLast().getText());
                if (token.find()) {
                    return token.group(1);
                }
            }
            sleep();
        }
        return fail("Nenhum e-mail com link de " + page);
    }

    private static void sleep() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
