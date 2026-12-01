-- Bloqueios entre usuários: blocker_id bloqueou blocked_id. O bloqueio é SIMÉTRICO nos efeitos (nenhum dos dois vê o outro),
-- mas a linha existe só no sentido de quem bloqueou: é ele quem a lista e quem pode desfazê-la.
create table block (
    blocker_id  uuid not null references user_snapshot (user_id),
    blocked_id  uuid not null references user_snapshot (user_id),
    block_id    uuid not null unique,                       -- UUIDv7; novo a cada bloqueio (agregado dos eventos block.*)
    created_at  timestamp with time zone not null,          -- quando bloqueou
    primary key (blocker_id, blocked_id),                   -- "A bloqueou B?" e unicidade do par
    constraint block_not_self check (blocker_id <> blocked_id)
);
-- Lista "usuários bloqueados" paginada por cursor (created_at desc, id desc), sem OFFSET.
create index idx_block_list on block (blocker_id, created_at desc, blocked_id desc);
-- "B bloqueou A?" (sentido contrário) e a limpeza quando a conta é excluída.
create index idx_block_reverse on block (blocked_id, blocker_id);
