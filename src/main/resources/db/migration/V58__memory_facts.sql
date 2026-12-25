-- Memory crates: facts about entities, how they replace or contradict each other, and the open questions.
alter table crate_rag_settings add column memory_facts_enabled boolean not null default false;
alter table normalized_document add column memory_facts_done boolean not null default false;

-- status: current, outdated, disputed, waiting (its name is still pending) or ended (marks what closed another fact)
create table memory_fact (
    id uuid primary key,
    crate_id uuid not null references crate(id) on delete cascade,
    entity_id uuid references memory_entity(id) on delete cascade,
    mention_id uuid references memory_entity_mention(id) on delete set null,
    field varchar(60),
    fact_value varchar(500),
    statement varchar(1000) not null,
    normalized varchar(300) not null,
    status varchar(16) not null,
    time_hint varchar(16) not null,
    valid_from timestamp with time zone,
    valid_to timestamp with time zone,
    replaced_by uuid,
    compared boolean not null default true,
    claimed_at timestamp with time zone,
    created_at timestamp with time zone not null
);
create index idx_memory_fact_entity on memory_fact(crate_id, entity_id, field);
create index idx_memory_fact_compare on memory_fact(compared, status);

create table memory_fact_source (
    fact_id uuid not null references memory_fact(id) on delete cascade,
    entry_id uuid not null references normalized_document(id) on delete cascade,
    crate_id uuid not null,
    primary key (fact_id, entry_id)
);
create index idx_memory_fact_source_entry on memory_fact_source(entry_id);

-- Resolved pairs are kept, so that the same two facts are never asked about again.
create table memory_fact_conflict (
    id uuid primary key,
    crate_id uuid not null references crate(id) on delete cascade,
    fact_a uuid not null references memory_fact(id) on delete cascade,
    fact_b uuid not null references memory_fact(id) on delete cascade,
    status varchar(16) not null,
    created_at timestamp with time zone not null,
    constraint uq_memory_fact_conflict unique (fact_a, fact_b)
);
create index idx_memory_fact_conflict_crate on memory_fact_conflict(crate_id, status);

create table memory_fact_field (
    crate_id uuid not null references crate(id) on delete cascade,
    field varchar(60) not null,
    label varchar(100) not null,
    policy varchar(16) not null,
    primary key (crate_id, field)
);
insert into memory_fact_field (crate_id, field, label, policy)
select c.id, f.field, f.label, f.policy from crate c cross join (
    select 'employer' as field, 'Employer' as label, 'replace' as policy union all
    select 'job_title', 'Job title', 'replace' union all
    select 'residence', 'Residence', 'replace' union all
    select 'phone', 'Phone', 'replace' union all
    select 'email', 'Email', 'replace' union all
    select 'relationship_status', 'Relationship status', 'keep' union all
    select 'diet', 'Diet', 'flag') f
where c.kind = 'MEMORY';
