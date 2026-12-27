package br.com.stringtracker.repository;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** As contas que já existiam não passam a exigir a confirmação do e-mail; as criadas depois da migração, sim. */
@QuarkusTest
class EmailVerificationMigrationTest {

    private static final String SCHEMA = "email_verification_migration";

    @Inject
    DataSource dataSource;

    @Test
    void existingAccounts_doNotRequireTheConfirmation_andNewOnesDo() throws SQLException {
        try {
            migrateTo("17");
            insertUser("antiga");
            migrateTo("19");
            insertUser("nova");

            assertAccount("antiga", false);
            assertAccount("nova", true);
        } finally {
            execute("drop schema if exists " + SCHEMA + " cascade");
        }
    }

    private void migrateTo(String version) {
        Flyway.configure().dataSource(dataSource).schemas(SCHEMA).target(version)
                .locations("filesystem:src/main/resources/db/migration").load().migrate();
    }

    private void insertUser(String key) throws SQLException {
        execute("insert into " + SCHEMA + ".users (keycloak_id, name, email, active, registration_date, update_date) "
                + "values ('" + key + "', 'Ana', '" + key + "@example.com', true, now(), now())");
    }

    private void assertAccount(String key, boolean confirmationRequired) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery("select email_verification_required, email_verified_at from "
                     + SCHEMA + ".users where keycloak_id = '" + key + "'")) {
            assertTrue(row.next());
            assertEquals(confirmationRequired, row.getBoolean(1));
            assertNull(row.getObject(2));
        }
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
