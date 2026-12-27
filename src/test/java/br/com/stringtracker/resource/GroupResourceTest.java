package br.com.stringtracker.resource;

import br.com.stringtracker.dto.UpdateGroupMemberRoleRequest;
import br.com.stringtracker.model.GroupMember;
import br.com.stringtracker.model.GroupRole;
import br.com.stringtracker.model.PlayerGroup;
import br.com.stringtracker.model.User;
import br.com.stringtracker.repository.GroupMemberRepository;
import br.com.stringtracker.repository.PlayerGroupRepository;
import br.com.stringtracker.service.GroupService;
import br.com.stringtracker.service.ObjectStorage;
import br.com.stringtracker.support.ScheduleFixtures;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.jwt.Claim;
import io.quarkus.test.security.jwt.JwtSecurity;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManagerFactory;
import jakarta.ws.rs.WebApplicationException;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class GroupResourceTest {

    private static final String ANA = "kc-group-ana";
    private static final String CREATOR = "kc-group-creator";
    private static final String LISTER = "kc-group-lister";

    @Inject
    GroupService service;

    @Inject
    ScheduleFixtures fixtures;

    @Inject
    PlayerGroupRepository groupRepository;

    @Inject
    GroupMemberRepository memberRepository;

    @Inject
    EntityManagerFactory entityManagerFactory;

    @InjectSpy
    ObjectStorage storage;

    private User user(String keycloakId) {
        return QuarkusTransaction.requiringNew().call(() -> fixtures.user(keycloakId));
    }

    /** Grupo com um administrador e, se houver, outros administradores. */
    private long group(String name, String... admins) {
        return QuarkusTransaction.requiringNew().call(() -> {
            PlayerGroup group = PlayerGroup.create(name, fixtures.user(admins[0]));
            groupRepository.persist(group);
            for (String admin : admins) {
                memberRepository.persist(GroupMember.create(group, fixtures.user(admin), GroupRole.ADMIN));
            }
            return group.getId();
        });
    }

    private static String unique(String prefix) {
        return prefix + " " + UUID.randomUUID();
    }

    private static io.restassured.response.ValidatableResponse create(String name) {
        return given().contentType(ContentType.JSON).body("{\"name\":\"%s\"}".formatted(name))
                .when().post("/api/groups").then();
    }

    @Test
    @TestSecurity(user = CREATOR)
    @JwtSecurity(claims = {@Claim(key = "sub", value = CREATOR), @Claim(key = "email", value = "group.creator@example.com"),
            @Claim(key = "name", value = "Criador")})
    void aUserCreatesAtMostTenGroups_andDeletingOneMakesRoom() {
        List<Integer> ids = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ids.add(create(unique("Limite")).statusCode(201).extract().jsonPath().getInt("id"));
        }
        create(unique("Limite")).statusCode(422).body(containsString("10 grupos"));

        given().when().delete("/api/groups/" + ids.get(0)).then().statusCode(204);

        create(unique("Limite")).statusCode(201);
        create("Duas\\nlinhas").statusCode(400);
    }

    @Test
    @TestSecurity(user = ANA)
    @JwtSecurity(claims = {@Claim(key = "sub", value = ANA)})
    void deletingAGroup_removesItFromTheListsWithItsMembersAndImages() {
        Mockito.doNothing().when(storage).deleteObjectIfPresent(Mockito.any());
        long id = group(unique("Excluído"), ANA, "kc-group-bruno");
        QuarkusTransaction.requiringNew().run(() ->
                groupRepository.findById(id).setAvatarUrl("/api/media/groups/%d/avatar.png?v=1".formatted(id)));

        given().when().delete("/api/groups/" + id).then().statusCode(204);

        given().when().get("/api/groups/" + id).then().statusCode(404);
        given().when().get("/api/groups?mine=true").then().statusCode(200).body("id", not(hasItem((int) id)));
        given().when().delete("/api/groups/" + id).then().statusCode(404);
        assertEquals(0, (long) QuarkusTransaction.requiringNew().call(() ->
                memberRepository.countByGroup(groupRepository.findById(id))));
        Mockito.verify(storage).deleteObjectIfPresent("/api/media/groups/%d/avatar.png?v=1".formatted(id));
    }

    @Test
    @TestSecurity(user = ANA)
    @JwtSecurity(claims = {@Claim(key = "sub", value = ANA)})
    void onlyAnAdministratorDeletesTheGroup() {
        long id = group(unique("De outro"), "kc-group-bruno");
        given().when().delete("/api/groups/" + id).then().statusCode(403);

        given().contentType(ContentType.JSON).when().post("/api/groups/%d/join".formatted(id)).then().statusCode(200);
        given().when().delete("/api/groups/" + id).then().statusCode(403);

        given().when().get("/api/groups/" + id).then().statusCode(200).body("memberCount", equalTo(2));
    }

    @Test
    @TestSecurity(user = LISTER)
    @JwtSecurity(claims = {@Claim(key = "sub", value = LISTER)})
    void listsArePaged_inNameOrder_withAFixedNumberOfQueries() {
        String prefix = unique("Lista");
        List<Integer> ids = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            ids.add((int) group(prefix + " " + i, LISTER, "kc-group-bruno"));
        }

        given().when().get("/api/groups?mine=true&page=1&size=4").then().statusCode(200)
                .body("id", contains(ids.get(4), ids.get(5)))
                .body("memberCount", contains(2, 2))
                .body("joined", contains(true, true));
        given().when().get("/api/groups").then().statusCode(200).body("$", hasSize(lessThanOrEqualTo(100)));
        given().when().get("/api/groups?size=101").then().statusCode(400);
        given().when().get("/api/groups?page=-1").then().statusCode(400);
        for (String list : List.of("/api/groups?size=", "/api/groups?mine=true&size=")) {
            assertEquals(queries(list + 1), queries(list + 6), list);
        }
    }

    private long queries(String url) {
        var statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        long before = statistics.getPrepareStatementCount();
        given().when().get(url).then().statusCode(200);
        return statistics.getPrepareStatementCount() - before;
    }

    @Test
    void twoAdministratorsLeavingTogether_keepOneAdministrator() throws Exception {
        User ana = user(ANA);
        User bruno = user("kc-group-bruno");
        for (int round = 0; round < 10; round++) {
            long id = group(unique("Saída"), ANA, "kc-group-bruno");
            together(() -> service.leave(ana, id), () -> service.leave(bruno, id));
            assertEquals(1, admins(id));
        }
    }

    @Test
    void twoAdministratorsDemotingEachOther_keepOneAdministrator() throws Exception {
        User ana = user(ANA);
        User bruno = user("kc-group-bruno");
        UpdateGroupMemberRoleRequest member = new UpdateGroupMemberRoleRequest();
        member.setRole(GroupRole.MEMBER);
        for (int round = 0; round < 10; round++) {
            long id = group(unique("Função"), ANA, "kc-group-bruno");
            together(() -> service.updateMemberRole(ana, id, bruno.getId(), member),
                    () -> service.updateMemberRole(bruno, id, ana.getId(), member));
            assertEquals(1, admins(id));
        }
    }

    private long admins(long groupId) {
        return QuarkusTransaction.requiringNew().call(() ->
                memberRepository.countAdmins(groupRepository.findById(groupId)));
    }

    /** Executa as duas ações ao mesmo tempo; a que chega depois pode ser recusada. */
    private static void together(Runnable first, Runnable second) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> running = new ArrayList<>();
            for (Runnable action : List.of(first, second)) {
                running.add(pool.submit(() -> {
                    start.await();
                    try {
                        action.run();
                    } catch (WebApplicationException e) {
                        // recusada: ficaria sem administrador, ou quem pediu já não é administrador
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> result : running) {
                result.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
