package com.socialflux.graph.domain;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Acesso aos bloqueios ({@code block}). A linha existe só no sentido de quem bloqueou; os efeitos valem nos dois. */
@Repository
public class BlockRepository {

    private final JdbcClient jdbc;

    public BlockRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ concorrência

    /**
     * Trava (até o fim da transação) os bloqueios de {@code blocker}. Serializa dois bloqueios simultâneos do mesmo usuário,
     * para que a conferência do limite não seja ultrapassada por uma corrida. Quem usa pega esta trava ANTES da do par.
     */
    public void lockBlocker(UUID blocker) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))").param("key", "block:" + blocker)
                .query().singleValue();
    }

    // ------------------------------------------------------------------ estado

    /** {@code blocker} bloqueou {@code blocked}? (só esse sentido) */
    public boolean exists(UUID blocker, UUID blocked) {
        return jdbc.sql("select exists (select 1 from block where blocker_id = :a and blocked_id = :b)")
                .param("a", blocker).param("b", blocked).query(Boolean.class).single();
    }

    /** Existe bloqueio entre os dois, em QUALQUER sentido? É o que esconde um usuário do outro. */
    public boolean existsBetween(UUID a, UUID b) {
        return jdbc.sql("select exists (select 1 from block where (blocker_id = :a and blocked_id = :b) "
                        + "or (blocker_id = :b and blocked_id = :a))")
                .param("a", a).param("b", b).query(Boolean.class).single();
    }

    public long count(UUID blocker) {
        return jdbc.sql("select count(*) from block where blocker_id = :id").param("id", blocker)
                .query(Long.class).single();
    }

    // ------------------------------------------------------------------ escrita

    public void insert(UUID blockId, UUID blocker, UUID blocked, OffsetDateTime at) {
        jdbc.sql("insert into block (blocker_id, blocked_id, block_id, created_at) "
                        + "values (:blocker, :blocked, :id, :at)")
                .param("blocker", blocker).param("blocked", blocked).param("id", blockId).param("at", at).update();
    }

    /** Remove o bloqueio e devolve o id dele (vazio se não existia). */
    public Optional<UUID> delete(UUID blocker, UUID blocked) {
        return jdbc.sql("delete from block where blocker_id = :blocker and blocked_id = :blocked returning block_id")
                .param("blocker", blocker).param("blocked", blocked).query(UUID.class).optional();
    }

    /** Apaga os bloqueios do usuário nos dois sentidos (conta excluída). Não gera eventos: quem consome também trata a exclusão. */
    public void purge(UUID userId) {
        jdbc.sql("delete from block where blocker_id = :id or blocked_id = :id").param("id", userId).update();
    }

    // ------------------------------------------------------------------ lista

    /** Quem {@code blocker} bloqueou (mais recentes primeiro), paginado por cursor. Contas excluídas não aparecem. */
    public List<Edge> blocked(UUID blocker, Cursor cursor, int limit) {
        String sql = "select " + FollowRepository.USER_COLUMNS + ", b.created_at as at from block b "
                + "join user_snapshot u on u.user_id = b.blocked_id "
                + "where b.blocker_id = :blocker and u.status = 'ACTIVE' "
                + (cursor == null ? "" : "and (b.created_at, b.blocked_id) < (:at, :id) ")
                + "order by b.created_at desc, b.blocked_id desc limit :limit";
        JdbcClient.StatementSpec spec = jdbc.sql(sql).param("blocker", blocker).param("limit", limit);
        if (cursor != null) {
            spec = spec.param("at", cursor.at()).param("id", cursor.id());
        }
        return spec.query((rs, n) -> new Edge(SnapshotRepository.MAPPER.mapRow(rs, n),
                rs.getObject("at", OffsetDateTime.class))).list();
    }
}
