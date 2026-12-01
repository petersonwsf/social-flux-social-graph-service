package com.socialflux.graph;

import com.socialflux.audit.InMemoryAuditRecorder;
import com.socialflux.graph.support.AbstractGraphTest;
import com.socialflux.graph.support.Http.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Bloqueio: desfaz vínculos, é simétrico nos efeitos (404 uniforme), é idempotente e publica eventos sem dado pessoal. */
class BlockFlowTest extends AbstractGraphTest {

    @Autowired
    InMemoryAuditRecorder audit;

    @BeforeEach
    void clearAudit() {
        audit.clear();
    }

    private Response block(TestUser actor, TestUser target) {
        return http().send("PUT", "/api/relacoes/bloqueios/" + target.path(), null, actor.token);
    }

    private Response unblock(TestUser actor, TestUser target) {
        return http().send("DELETE", "/api/relacoes/bloqueios/" + target.path(), null, actor.token);
    }

    private List<UUID> blockedBy(TestUser actor) {
        List<?> items = (List<?>) get(actor, "/api/relacoes/bloqueios").json().get("itens");
        return items.stream().map(i -> UUID.fromString((String) ((Map<?, ?>) ((Map<?, ?>) i).get("usuario")).get("id")))
                .toList();
    }

    @Test
    void blockingRemovesFollowsAndRequestsInBothDirectionsAndFixesCounters() {
        TestUser ana = newUser();
        TestUser bia = newUser(true);
        follow(ana, bia);          // solicitação ana -> bia (conta privada)
        accept(bia, ana);          // ana passa a seguir bia
        follow(bia, ana);          // bia segue ana de volta
        TestUser carol = newUser(true);
        follow(carol, ana);        // carol segue ana (conta pública)
        follow(ana, carol);        // solicitação ana -> carol (carol é privada)
        follow(carol, bia);        // solicitação carol -> bia

        Response blocked = block(ana, bia);

        assertThat(blocked.status()).isEqualTo(201);
        assertThat(blocked.json()).containsEntry("estado", "BLOQUEADO");
        assertThat(countOf("follow", "follower_id", ana.id)).isZero();
        assertThat(countOf("follow", "followee_id", ana.id)).isEqualTo(1);   // só a carol, que não tem relação com a bia
        assertThat(countOf("follow", "follower_id", bia.id)).isZero();
        assertConsistent(ana, bia, carol);
        assertThat(blockedBy(ana)).containsExactly(bia.id);
        assertThat(blockedBy(bia)).isEmpty();   // quem foi bloqueado não vê o bloqueio

        // Solicitação ana -> carol (outra pessoa) NÃO é tocada pelo bloqueio ana x bia.
        assertThat(state(ana, carol)).isEqualTo("SOLICITADO");
    }

    @Test
    void pendingRequestsBetweenTheTwoAreDroppedInBothDirections() {
        TestUser ana = newUser(true);
        TestUser bia = newUser(true);
        follow(ana, bia);
        follow(bia, ana);
        assertThat(countOf("follow_request", "target_id", bia.id)).isEqualTo(1);

        assertThat(block(ana, bia).status()).isEqualTo(201);

        assertThat(countOf("follow_request", "target_id", bia.id)).isZero();
        assertThat(countOf("follow_request", "target_id", ana.id)).isZero();
        assertConsistent(ana, bia);
        assertThat(eventTypesMentioning(ana.id)).contains("block.created.v1", "follow.request-cancelled.v1",
                "follow.request-rejected.v1");
    }

    @Test
    void theBlockIsHiddenInBothDirectionsAsIfTheOtherDidNotExist() {
        TestUser ana = newUser();
        TestUser bia = newUser();
        block(ana, bia);

        for (TestUser[] pair : new TestUser[][]{{ana, bia}, {bia, ana}}) {
            TestUser viewer = pair[0];
            TestUser other = pair[1];
            for (String path : List.of("/estado", "/contagens", "/seguidores", "/seguidos", "/em-comum")) {
                Response response = get(viewer, "/api/relacoes/" + other.path() + path);
                assertThat(response.status()).as("%s -> %s %s", viewer.username, other.username, path).isEqualTo(404);
                assertThat(response.json()).containsEntry("codigo", "usuario_nao_encontrado");
            }
            Response follow = follow(viewer, other);
            assertThat(follow.status()).isEqualTo(404);
            assertThat(follow.json()).containsEntry("codigo", "usuario_nao_encontrado");
        }
        // O 404 é idêntico ao de um usuário que não existe: ninguém descobre que foi bloqueado.
        Response ghost = get(bia, "/api/relacoes/" + UUID.randomUUID() + "/estado");
        Response blockedView = get(bia, "/api/relacoes/" + ana.path() + "/estado");
        assertThat(blockedView.body()).isEqualTo(ghost.body());
        assertThat(state(ana, ana)).isEqualTo("NENHUM");   // a própria conta nunca é "bloqueada"
    }

    @Test
    void blockedUsersDisappearFromThirdPartyListsOnlyForTheTwoInvolved() {
        TestUser carol = newUser();
        TestUser ana = newUser();
        TestUser bia = newUser();
        TestUser dani = newUser();
        follow(ana, carol);
        follow(bia, carol);
        follow(dani, carol);
        block(ana, bia);   // ana x bia; a carol e a dani seguem vendo os dois

        assertThat(usersIn(ana, "/api/relacoes/" + carol.path() + "/seguidores")).containsExactlyInAnyOrder(ana.id, dani.id);
        assertThat(usersIn(bia, "/api/relacoes/" + carol.path() + "/seguidores")).containsExactlyInAnyOrder(bia.id, dani.id);
        assertThat(usersIn(dani, "/api/relacoes/" + carol.path() + "/seguidores"))
                .containsExactlyInAnyOrder(ana.id, bia.id, dani.id);
    }

    private List<UUID> usersIn(TestUser viewer, String path) {
        List<?> items = (List<?>) get(viewer, path).json().get("itens");
        return items.stream().map(i -> UUID.fromString((String) ((Map<?, ?>) ((Map<?, ?>) i).get("usuario")).get("id")))
                .toList();
    }

    @Test
    void blockingIsIdempotentAndRefusesBlockingYourself() {
        TestUser ana = newUser();
        TestUser bia = newUser();

        assertThat(block(ana, bia).status()).isEqualTo(201);
        Response again = block(ana, bia);
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.json()).containsEntry("estado", "BLOQUEADO");
        assertThat(countOf("block", "blocker_id", ana.id)).isEqualTo(1);
        assertThat(eventTypesMentioning(ana.id).stream().filter("block.created.v1"::equals)).hasSize(1);

        Response self = block(ana, ana);
        assertThat(self.status()).isEqualTo(422);
        assertThat(self.json()).containsEntry("codigo", "bloquear_a_si_mesmo");
        assertThat(block(ana, unknownUser()).status()).isEqualTo(404);
    }

    @Test
    void unblockingRestoresVisibilityButNotTheFollows() {
        TestUser ana = newUser();
        TestUser bia = newUser();
        follow(ana, bia);
        follow(bia, ana);
        block(ana, bia);

        assertThat(unblock(ana, bia).status()).isEqualTo(204);
        assertThat(unblock(ana, bia).status()).isEqualTo(204);   // idempotente

        assertThat(state(ana, bia)).isEqualTo("NENHUM");
        assertThat(state(bia, ana)).isEqualTo("NENHUM");
        assertThat(countOf("follow", "follower_id", ana.id)).isZero();   // os vínculos não voltam
        assertThat(blockedBy(ana)).isEmpty();
        assertThat(follow(bia, ana).status()).isEqualTo(201);   // e dá para seguir de novo
        assertThat(eventTypesMentioning(ana.id).stream().filter("block.removed.v1"::equals)).hasSize(1);
        assertConsistent(ana, bia);
    }

    @Test
    void blockingSomeoneWhoAlreadyBlockedYouIsAllowedAndSurvivesTheirUnblock() {
        TestUser ana = newUser();
        TestUser bia = newUser();
        block(ana, bia);

        assertThat(block(bia, ana).status()).isEqualTo(201);   // senão o 404 revelaria o bloqueio

        unblock(ana, bia);
        assertThat(get(ana, "/api/relacoes/" + bia.path() + "/estado").status()).isEqualTo(404);   // o da bia continua
        assertThat(unblock(bia, ana).status()).isEqualTo(204);
        assertThat(get(ana, "/api/relacoes/" + bia.path() + "/estado").status()).isEqualTo(200);
    }

    @Test
    void eachBlockGetsANewIdAndTheRemovalSharesTheIdOfItsBlock() {
        TestUser ana = newUser();
        TestUser bia = newUser();

        block(ana, bia);
        String first = jdbc.sql("select block_id::text from block where blocker_id = :a").param("a", ana.id)
                .query(String.class).single();
        unblock(ana, bia);
        block(ana, bia);
        String second = jdbc.sql("select block_id::text from block where blocker_id = :a").param("a", ana.id)
                .query(String.class).single();

        assertThat(second).isNotEqualTo(first);
        assertThat(second.compareTo(first)).as("UUIDv7: o bloqueio novo é maior").isPositive();
        List<String> payloads = jdbc.sql("select payload from outbox_event where type like 'block.%' "
                        + "and payload like :like order by seq").param("like", "%" + ana.id + "%")
                .query(String.class).list();
        assertThat(payloads).hasSize(3);
        assertThat(payloads.get(0)).contains(first);
        assertThat(payloads.get(1)).contains("block.removed.v1").contains(first);   // mesmo id do created
        assertThat(payloads.get(2)).contains(second);
    }

    @Test
    void eventsCarryOnlyIdsAndDates() {
        TestUser ana = newUser();
        TestUser bia = newUser();
        follow(ana, bia);

        block(ana, bia);

        String created = jdbc.sql("select payload from outbox_event where type = 'block.created.v1' "
                        + "and payload like :like").param("like", "%" + ana.id + "%").query(String.class).single();
        assertThat(created).contains("blockId", "blockerId", "blockedId", "createdAt")
                .contains(ana.id.toString(), bia.id.toString())
                .doesNotContain(ana.username, bia.username, "email", "displayName");
        String removed = jdbc.sql("select payload from outbox_event where type = 'follow.removed.v1' "
                        + "and payload like :like").param("like", "%" + ana.id + "%")
                .query(String.class).single();
        assertThat(removed).contains("\"reason\":\"BLOCKED\"");
    }

    @Test
    void theBlockedListIsPaginatedMostRecentFirstAndShowsOnlyMyOwn() {
        TestUser ana = newUser();
        TestUser u1 = newUser();
        TestUser u2 = newUser();
        TestUser u3 = newUser();
        block(ana, u1);
        block(ana, u2);
        block(ana, u3);

        Map<String, Object> first = get(ana, "/api/relacoes/bloqueios?limite=2").json();
        assertThat((List<?>) first.get("itens")).hasSize(2);
        assertThat(first.get("proximoCursor")).isNotNull();
        Map<String, Object> second = get(ana, "/api/relacoes/bloqueios?limite=2&cursor=" + first.get("proximoCursor")).json();
        assertThat((List<?>) second.get("itens")).hasSize(1);
        assertThat(second.get("proximoCursor")).isNull();
        assertThat(blockedBy(ana)).containsExactly(u3.id, u2.id, u1.id);
        assertThat(blockedBy(u1)).isEmpty();
        assertThat(get(ana, "/api/relacoes/bloqueios?cursor=xx").status()).isEqualTo(400);
    }

    @Test
    void deletingAnAccountRemovesItsBlocksInBothDirections() {
        TestUser ana = newUser();
        TestUser bia = newUser();
        TestUser carol = newUser();
        block(ana, bia);
        block(carol, ana);

        deleteProfile(ana);

        assertThat(countOf("block", "blocker_id", ana.id)).isZero();
        assertThat(countOf("block", "blocked_id", ana.id)).isZero();
        assertThat(blockedBy(carol)).isEmpty();
    }

    @Test
    void blockingAndUnblockingAreAudited() {
        TestUser ana = newUser();
        TestUser bia = newUser();

        block(ana, bia);
        block(ana, bia);   // repetido: nada novo a registrar
        assertThat(audit.recorded("USER_BLOCKED")).singleElement().satisfies(item ->
                assertThat(item.payload()).containsEntry("actorId", ana.id.toString())
                        .containsEntry("targetType", "USER").containsEntry("targetId", bia.id.toString()));

        unblock(ana, bia);
        unblock(ana, bia);
        assertThat(audit.recorded("USER_UNBLOCKED")).singleElement().satisfies(item ->
                assertThat(item.payload()).containsEntry("targetId", bia.id.toString()));
    }

    @Test
    void securityRequiresATokenAndTheActorAlwaysComesFromIt() {
        TestUser ana = newUser();
        TestUser bia = newUser();

        assertThat(http().send("PUT", "/api/relacoes/bloqueios/" + bia.path(), null, null).status()).isEqualTo(401);
        assertThat(http().send("GET", "/api/relacoes/bloqueios", null, null).status()).isEqualTo(401);
        assertThat(http().send("PUT", "/api/relacoes/bloqueios/abc", null, ana.token).status()).isEqualTo(400);
        // Nenhuma rota aceita quem bloqueia no caminho ou no corpo: o ator é sempre o sub do token.
        assertThat(http().send("PUT", "/api/relacoes/bloqueios/" + bia.path(), "{\"blocker\":\"" + bia.id + "\"}",
                ana.token).status()).isEqualTo(201);
        assertThat(blockedBy(ana)).containsExactly(bia.id);
        assertThat(blockedBy(bia)).isEmpty();
    }
}
