package br.com.stringtracker.repository;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A V22 sobre um banco que já tem jogos e clubes: roda num schema só dela, criado até uma versão anterior. */
@QuarkusTest
class OpenGamePlaceMigrationTest {

    private static final String SCHEMA = "open_game_place_migration";

    @Inject
    DataSource dataSource;

    private FluentConfiguration flyway() {
        return Flyway.configure().dataSource(dataSource).schemas(SCHEMA).locations("classpath:db/migration");
    }

    @Test
    void existingGamesKeepTheirPlace_andOnlyTypedClubsAreDeactivated() throws SQLException {
        flyway().target("17").load().migrate();
        try (Connection connection = dataSource.getConnection(); Statement sql = connection.createStatement()) {
            String schemaBefore = connection.getSchema();
            connection.setSchema(SCHEMA);
            try {
                sql.execute("INSERT INTO users (id, keycloak_id, name, email, city_id) VALUES (900, 'k', 'n', 'e', 5564)");
                club(sql, 901, "Digitado");
                club(sql, 902, "Com Administrador");
                club(sql, 903, "Com Disponibilidade");
                club(sql, 904, "Sem Jogo");
                club(sql, 905, "Com Cidade");
                sql.execute("UPDATE clubs SET city_id = 5565 WHERE id = 905");
                sql.execute("""
                        INSERT INTO club_admins (club_id, user_id, registration_date, update_date)
                        VALUES (902, 900, now(), now())""");
                sql.execute("""
                        INSERT INTO availability_slots (user_id, day_of_week, start_time, end_time, club_id,
                                                        registration_date, update_date)
                        VALUES (900, 1, '10:00', '11:00', 903, now(), now())""");
                sql.execute("""
                        INSERT INTO open_games (organizer_id, club_id, starts_at, ends_at, category, status,
                                                registration_date, update_date)
                        SELECT 900, id, now(), now(), 5, 'OPEN', now(), now() FROM clubs WHERE id <> 904""");

                flyway().load().migrate();

                assertEquals(List.of("Digitado"), column(sql, "SELECT name FROM clubs WHERE NOT active"));
                assertEquals(List.of(), column(sql, """
                        SELECT g.id FROM open_games g JOIN clubs c ON c.id = g.club_id WHERE g.place <> c.name"""));
                assertEquals(List.of("8"), column(sql, "SELECT count(*) FROM open_games WHERE city_id = 5564"));
            } finally {
                sql.execute("DROP SCHEMA " + SCHEMA + " CASCADE");
                connection.setSchema(schemaBefore);
            }
        }
    }

    private static void club(Statement sql, long id, String name) throws SQLException {
        sql.execute("INSERT INTO clubs (id, name, registration_date, update_date) VALUES (%d, '%s', now(), now())"
                .formatted(id, name));
    }

    private static List<String> column(Statement sql, String query) throws SQLException {
        List<String> values = new ArrayList<>();
        try (ResultSet rows = sql.executeQuery(query)) {
            while (rows.next()) {
                values.add(rows.getString(1));
            }
        }
        return values;
    }
}
