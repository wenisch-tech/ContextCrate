-- Memory records: types with their own fact fields, hand-made corrections and vectors to find a record by.
-- A crate without rows in these two tables uses the built-in defaults.
create table memory_entity_type (
    crate_id uuid not null references crate(id) on delete cascade,
    type varchar(60) not null,
    label varchar(100) not null,
    hint varchar(300),
    position integer not null,
    primary key (crate_id, type)
);
create table memory_type_field (
    crate_id uuid not null references crate(id) on delete cascade,
    type varchar(60) not null,
    field varchar(60) not null,
    label varchar(100) not null,
    policy varchar(16) not null,
    position integer not null,
    primary key (crate_id, type, field)
);
drop table memory_fact_field;

alter table memory_entity add column manual boolean not null default false;
alter table memory_entity add column embedding text;
alter table memory_entity add column embedding_key varchar(64);
alter table memory_entity_alias add column manual boolean not null default false;
alter table memory_fact add column confirmed boolean not null default false;
alter table memory_fact add column manual boolean not null default false;
alter table memory_fact add column edited_by varchar(200);

update memory_entity set type = 'PRODUCT' where type in ('SYSTEM', 'COMPONENT', 'TECHNOLOGY');
update memory_entity set type = 'PLACE' where type = 'LOCATION';
update memory_entity set type = 'OTHER'
  where type not in ('USER', 'PERSON', 'ORGANIZATION', 'PROJECT', 'PRODUCT', 'PLACE');
