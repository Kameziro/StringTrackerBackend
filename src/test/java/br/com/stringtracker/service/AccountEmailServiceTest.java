package br.com.stringtracker.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AccountEmailServiceTest {

    @Test
    void failuresAreLogged_withoutTheAddressOrTheLink() {
        String logged = AccountEmailService.describe(new IllegalStateException(
                "550 <ana@example.com> recusado: https://padel.example/api/auth/password-reset?token=abc suspeito"));

        assertEquals("java.lang.IllegalStateException: 550 *** recusado: *** suspeito", logged);
    }
}
