package com.socialflux.graph;

import com.socialflux.graph.support.AbstractGraphTest;
import com.socialflux.graph.support.Http.Response;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/** Limites do bloqueio. Valores baixos só neste teste; os padrões reais são 500 bloqueios e 60 ações por hora. */
@TestPropertySource(properties = {
        "graph.limits.max-blocks=2",
        "graph.limits.block-actions-per-hour=8"
})
class BlockLimitsTest extends AbstractGraphTest {

    private Response block(TestUser actor, TestUser target) {
        return http().send("PUT", "/api/relacoes/bloqueios/" + target.path(), null, actor.token);
    }

    @Test
    void blockingBeyondTheLimitIsRefusedUntilSomeoneIsUnblocked() {
        TestUser ana = newUser();
        TestUser a = newUser();
        TestUser b = newUser();
        TestUser c = newUser();
        block(ana, a);
        block(ana, b);

        Response refused = block(ana, c);

        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.json()).containsEntry("codigo", "limite_bloqueios");
        assertThat(get(ana, "/api/relacoes/" + c.path() + "/estado").status()).isEqualTo(200);   // nada foi bloqueado
        assertThat(block(ana, a).status()).isEqualTo(200);   // repetir quem já está bloqueado não conta nem falha

        http().send("DELETE", "/api/relacoes/bloqueios/" + a.path(), null, ana.token);
        assertThat(block(ana, c).status()).isEqualTo(201);
        assertThat(countOf("block", "blocker_id", ana.id)).isEqualTo(2);
    }

    @Test
    void parallelBlocksNeverExceedTheLimit() {
        TestUser ana = newUser();
        List<TestUser> targets = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            targets.add(newUser());
        }
        List<CompletableFuture<Response>> calls = targets.stream()
                .map(target -> CompletableFuture.supplyAsync(() -> block(ana, target))).toList();

        List<Integer> statuses = calls.stream().map(call -> call.join().status()).toList();

        assertThat(statuses.stream().filter(s -> s == 201)).hasSize(2);
        assertThat(statuses.stream().filter(s -> s == 422)).hasSize(3);
        assertThat(countOf("block", "blocker_id", ana.id)).isEqualTo(2);
    }

    @Test
    void blockAndUnblockActionsAreRateLimited() {
        TestUser ana = newUser();
        TestUser bia = newUser();
        for (int i = 0; i < 4; i++) {   // 8 ações: 4 bloqueios e 4 desbloqueios
            assertThat(block(ana, bia).status()).isEqualTo(201);
            assertThat(http().send("DELETE", "/api/relacoes/bloqueios/" + bia.path(), null, ana.token).status())
                    .isEqualTo(204);
        }

        Response limited = block(ana, bia);

        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.json()).containsEntry("codigo", "muitas_requisicoes");
        assertThat(limited.header("Retry-After")).isNotNull();
    }
}
