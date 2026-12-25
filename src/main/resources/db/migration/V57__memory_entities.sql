-- Memory crates: the names in entries resolve to stable entities; an unsure name stays pending until the user answers.
alter table crate_rag_settings add column memory_entity_source varchar(16) not null default 'both';
alter table normalized_document add column memory_entities_done boolean not null default false;

create table memory_entity (
    id uuid primary key,
    crate_id uuid not null references crate(id) on delete cascade,
    name varchar(300) not null,
    type varchar(60) not null,
    created_at timestamp with time zone not null
);
create index idx_memory_entity_crate on memory_entity(crate_id);

-- Not unique per crate: two people can share a name.
create table memory_entity_alias (
    entity_id uuid not null references memory_entity(id) on delete cascade,
    crate_id uuid not null,
    alias varchar(300) not null,
    normalized_alias varchar(300) not null,
    primary key (entity_id, normalized_alias)
);
create index idx_memory_entity_alias_crate on memory_entity_alias(crate_id);

create table memory_entity_mention (
    id uuid primary key,
    crate_id uuid not null references crate(id) on delete cascade,
    entry_id uuid not null references normalized_document(id) on delete cascade,
    name varchar(300) not null,
    normalized_name varchar(300) not null,
    type varchar(60) not null,
    context text,
    entity_id uuid references memory_entity(id) on delete set null,
    status varchar(16) not null,
    candidates text,
    created_at timestamp with time zone not null,
    constraint uq_memory_entity_mention unique (entry_id, normalized_name, type)
);
create index idx_memory_entity_mention_crate on memory_entity_mention(crate_id, status);
create index idx_memory_entity_mention_entity on memory_entity_mention(entity_id);
