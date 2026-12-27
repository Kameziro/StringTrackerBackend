package br.com.stringtracker.dto;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StudentSummaryResponseTest {

    @ParameterizedTest
    @CsvSource({
            "zeferino@example.com, z***@example.com",
            "ab@example.com, a***@example.com",
            "a@example.com, ***@example.com",
            "@example.com, ***@example.com",
            "sem-arroba, ***"
    })
    void emailHint_neverShowsTheWholeAddress(String email, String hint) {
        assertEquals(hint, StudentSummaryResponse.maskEmail(email));
    }
}
