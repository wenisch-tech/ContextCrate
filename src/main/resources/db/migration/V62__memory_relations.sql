-- Facts become triples: the object of a fact can be another record. A fact then has either a field or a free predicate.
alter table memory_fact add column predicate varchar(60);
alter table memory_fact add column object_entity_id uuid references memory_entity(id) on delete set null;
alter table memory_fact add column object_mention_id uuid references memory_entity_mention(id) on delete set null;
alter table memory_fact add column wording varchar(200);
create index idx_memory_fact_object on memory_fact(object_entity_id);
create index idx_memory_fact_predicate on memory_fact(crate_id, predicate);

-- Free predicates in use. Fields of the structure share the same key space and are not repeated here.
create table memory_predicate (
    crate_id uuid not null references crate(id) on delete cascade,
    predicate_key varchar(60) not null,
    label varchar(200) not null,
    created_at timestamp with time zone not null,
    primary key (crate_id, predicate_key)
);

-- Other wordings of a predicate or field. inverse: the wording reads from the object to the subject.
create table memory_predicate_alias (
    crate_id uuid not null references crate(id) on delete cascade,
    alias_key varchar(60) not null,
    predicate_key varchar(60) not null,
    inverse boolean not null default false,
    wording varchar(200) not null,
    primary key (crate_id, alias_key)
);

-- "Is <wording> the same as <candidate>?" Answered questions are kept, so that they are not asked again.
create table memory_predicate_question (
    id uuid primary key,
    crate_id uuid not null references crate(id) on delete cascade,
    wording_key varchar(60) not null,
    wording varchar(200) not null,
    candidate_key varchar(60) not null,
    example varchar(1000),
    status varchar(16) not null,
    created_at timestamp with time zone not null,
    constraint uq_memory_predicate_question unique (crate_id, wording_key, candidate_key)
);
