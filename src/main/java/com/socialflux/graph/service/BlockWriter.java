package com.socialflux.graph.service;

import com.socialflux.events.EventIds;
import com.socialflux.events.Outbox;
import com.socialflux.graph.domain.BlockRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * As transições do bloqueio: grava (ou apaga) a linha e o evento no outbox, NA MESMA TRANSAÇÃO (que o chamador precisa ter
 * aberto e com o par travado). As regras (limite, quem pode) ficam no {@link GraphService}.
 * <p>O agregado é o bloqueio ({@code blockId}, UUIDv7, novo a cada bloqueio): {@code block.created.v1} e {@code block.removed.v1}
 * do MESMO bloqueio compartilham o id, e o id mais novo vence quem consome (eventos fora de ordem). Só ids e datas, nunca dados
 * pessoais.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class BlockWriter {

    private static final Logger log = LoggerFactory.getLogger(BlockWriter.class);

    public static final String BLOCK_CREATED = "block.created.v1";
    public static final String BLOCK_REMOVED = "block.removed.v1";

    private final BlockRepository blocks;
    private final Outbox outbox;
    private final Clock clock;

    public BlockWriter(BlockRepository blocks, Outbox outbox, Clock clock) {
        this.blocks = blocks;
        this.outbox = outbox;
        this.clock = clock;
    }

    /** Cria o bloqueio {@code blocker -> blocked}. */
    public void addBlock(UUID blocker, UUID blocked) {
        UUID blockId = EventIds.v7(clock);
        // O PostgreSQL guarda microssegundos: truncar mantém o cursor de paginação idêntico ao valor gravado.
        OffsetDateTime at = OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        blocks.insert(blockId, blocker, blocked, at);
        Map<String, Object> data = data(blockId, blocker, blocked);
        data.put("createdAt", at.toInstant().toString());
        outbox.add(BLOCK_CREATED, blockId, 1, data);
        log.info("Usuário {} bloqueou {}", blocker, blocked);
    }

    /** Desfaz o bloqueio. Devolve {@code false} se não existia. */
    public boolean removeBlock(UUID blocker, UUID blocked) {
        Optional<UUID> removed = blocks.delete(blocker, blocked);
        if (removed.isEmpty()) {
            return false;
        }
        outbox.add(BLOCK_REMOVED, removed.get(), 1, data(removed.get(), blocker, blocked));
        log.info("Usuário {} desbloqueou {}", blocker, blocked);
        return true;
    }

    private static Map<String, Object> data(UUID blockId, UUID blocker, UUID blocked) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("blockId", blockId.toString());
        data.put("blockerId", blocker.toString());
        data.put("blockedId", blocked.toString());
        return data;
    }
}
