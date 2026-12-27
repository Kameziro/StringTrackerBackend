package br.com.stringtracker.support;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

import java.time.Duration;
import java.util.Map;

/** Keycloak de verdade, na versão de produção e com o realm de desenvolvimento importado. */
public class KeycloakResource implements QuarkusTestResourceLifecycleManager {

    private static final String ADMIN = "admin";
    private static final String ADMIN_PASSWORD = "only-for-this-test";

    private GenericContainer<?> keycloak;

    @Override
    public Map<String, String> start() {
        keycloak = new GenericContainer<>("quay.io/keycloak/keycloak:26.0")
                .withCommand("start-dev", "--import-realm")
                .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", ADMIN)
                .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", ADMIN_PASSWORD)
                .withCopyFileToContainer(MountableFile.forHostPath("keycloak/realm-stringtracker.json"),
                        "/opt/keycloak/data/import/realm-stringtracker.json")
                .withExposedPorts(8080)
                .waitingFor(Wait.forHttp("/realms/stringtracker").withStartupTimeout(Duration.ofMinutes(3)));
        keycloak.start();
        String url = "http://" + keycloak.getHost() + ":" + keycloak.getMappedPort(8080);
        return Map.of(
                "quarkus.rest-client.keycloak-admin.url", url,
                "quarkus.rest-client.keycloak-token.url", url + "/realms/stringtracker/protocol/openid-connect/token",
                "auth.keycloak.admin-username", ADMIN,
                "auth.keycloak.admin-password", ADMIN_PASSWORD);
    }

    @Override
    public void stop() {
        if (keycloak != null) {
            keycloak.stop();
        }
    }
}
