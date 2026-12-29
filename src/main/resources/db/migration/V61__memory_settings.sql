-- Agent memory gets its own settings, independent of the RAG settings. The retrieval settings that the indexer and the
-- search read for both kinds of crate stay in crate_rag_settings.
create table crate_memory_settings (
    crate_id uuid primary key references crate(id) on delete cascade,
    strategy varchar(32) not null default 'raw',
    recall_mode varchar(16) not null default 'smart',
    last_k int not null default 6,
    token_budget int not null default 4000,
    tokenizer varchar(32) not null default 'o200k_base',
    sessions_enabled boolean not null default false,
    entity_source varchar(16) not null default 'both',
    facts_enabled boolean not null default false,
    relations_enabled boolean not null default false,
    hop_depth int not null default 2,
    max_paths int not null default 20
);

insert into crate_memory_settings (crate_id, strategy, recall_mode, last_k, token_budget, tokenizer, sessions_enabled,
    entity_source, facts_enabled)
select s.crate_id, s.memory_strategy, s.memory_mode, s.memory_last_k, s.memory_token_budget, s.memory_tokenizer,
    s.memory_sessions_enabled, s.memory_entity_source, s.memory_facts_enabled
from crate_rag_settings s join crate c on c.id = s.crate_id
where c.kind = 'MEMORY';

alter table crate_rag_settings drop column memory_strategy;
alter table crate_rag_settings drop column memory_mode;
alter table crate_rag_settings drop column memory_last_k;
alter table crate_rag_settings drop column memory_token_budget;
alter table crate_rag_settings drop column memory_tokenizer;
alter table crate_rag_settings drop column memory_sessions_enabled;
alter table crate_rag_settings drop column memory_entity_source;
alter table crate_rag_settings drop column memory_facts_enabled;
