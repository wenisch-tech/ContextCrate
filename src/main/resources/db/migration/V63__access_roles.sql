-- Access roles: what users may do and how much they may use. A limit of 0 means unlimited; "not allowed" is always a switch.
create table access_role (
    id uuid primary key,
    name varchar(120) not null unique,
    description varchar(1000),
    built_in boolean not null default false,
    allow_create_crates boolean not null default true,
    allow_add_members boolean not null default true,
    allow_memory_crates boolean not null default true,
    allow_default_endpoints boolean not null default true,
    allow_custom_endpoints boolean not null default true,
    allow_local_models boolean not null default true,
    allow_built_in_storage boolean not null default true,
    allow_built_in_search boolean not null default true,
    allow_custom_storage boolean not null default true,
    allow_custom_search boolean not null default true,
    allow_unsafe_backends boolean not null default true,
    allow_personal_api_keys boolean not null default true,
    allow_crate_api_keys boolean not null default true,
    allow_export_crates boolean not null default true,
    allow_import_crates boolean not null default true,
    allow_graph boolean not null default true,
    allow_evaluation boolean not null default true,
    allow_image_descriptions boolean not null default true,
    allow_system_prompts boolean not null default true,
    limit_crates bigint not null default 0 check (limit_crates >= 0),
    limit_members bigint not null default 0 check (limit_members >= 0),
    limit_storage_bytes bigint not null default 0 check (limit_storage_bytes >= 0),
    limit_sources bigint not null default 0 check (limit_sources >= 0),
    limit_documents bigint not null default 0 check (limit_documents >= 0),
    limit_schedule_minutes bigint not null default 0 check (limit_schedule_minutes >= 0),
    limit_parallel_indexing bigint not null default 0 check (limit_parallel_indexing >= 0),
    limit_parallel_answers bigint not null default 0 check (limit_parallel_answers >= 0),
    limit_requests_per_minute bigint not null default 0 check (limit_requests_per_minute >= 0),
    limit_answers_per_day bigint not null default 0 check (limit_answers_per_day >= 0),
    model_access varchar(16) not null default 'ALL',
    all_connectors boolean not null default true
);
create table access_role_model (
    role_id uuid not null references access_role(id) on delete cascade,
    model_id uuid not null references shared_model(id) on delete cascade,
    primary key (role_id, model_id)
);
create table access_role_connector (
    role_id uuid not null references access_role(id) on delete cascade,
    connector varchar(32) not null,
    primary key (role_id, connector)
);
create table access_role_crate (
    role_id uuid not null references access_role(id) on delete cascade,
    crate_id uuid not null references crate(id) on delete cascade,
    crate_role varchar(16) not null,
    primary key (role_id, crate_id)
);
create table access_role_oidc_mapping (
    role_id uuid not null references access_role(id) on delete cascade,
    claim_value varchar(300) not null,
    primary key (role_id, claim_value)
);
-- The origin is part of the key, so synchronizing the identity provider's roles never removes a manual assignment.
create table user_access_role (
    user_id uuid not null references app_user(id) on delete cascade,
    role_id uuid not null references access_role(id) on delete cascade,
    origin varchar(16) not null,
    primary key (user_id, role_id, origin)
);
create index idx_user_access_role_role on user_access_role(role_id);

-- The Default role takes over the installation-wide switches, so the upgrade changes nothing.
insert into access_role(id, name, description, built_in, allow_create_crates, allow_custom_endpoints, allow_local_models, allow_custom_storage, allow_custom_search, allow_unsafe_backends, allow_image_descriptions, allow_system_prompts)
select cast('00000000-0000-0000-0000-0000000000d0' as uuid), 'Default', 'Applies to users without any other role.', true,
    crate_creation_mode = 'EVERYONE',
    allow_custom_endpoints,
    allow_local_models,
    allow_custom_storage,
    allow_custom_search_backend,
    allow_unsafe_backends,
    allow_vision_descriptions,
    allow_crate_system_prompts
from system_setting where id = 1;
insert into access_role(id, name, description, allow_create_crates,
    allow_add_members, allow_memory_crates, allow_default_endpoints, allow_custom_endpoints, allow_local_models, allow_built_in_storage, allow_built_in_search, allow_custom_storage, allow_custom_search, allow_unsafe_backends, allow_personal_api_keys, allow_crate_api_keys, allow_export_crates, allow_import_crates, allow_graph, allow_evaluation, allow_image_descriptions, allow_system_prompts)
select cast('00000000-0000-0000-0000-0000000000c0' as uuid), 'Crate creators', 'Users who could create crates before access roles were introduced.', true,
    allow_add_members, allow_memory_crates, allow_default_endpoints, allow_custom_endpoints, allow_local_models, allow_built_in_storage, allow_built_in_search, allow_custom_storage, allow_custom_search, allow_unsafe_backends, allow_personal_api_keys, allow_crate_api_keys, allow_export_crates, allow_import_crates, allow_graph, allow_evaluation, allow_image_descriptions, allow_system_prompts
from access_role where built_in = true and exists (select 1 from system_setting where id = 1 and crate_creation_mode = 'ENTITLED_USERS');
insert into user_access_role(user_id, role_id, origin)
select u.id, r.id, 'MANUAL' from app_user u, access_role r where u.can_create_crates = true and r.name = 'Crate creators';

-- The user whose role sets the limits of a crate. Without one the crate is unlimited.
alter table crate add column responsible_user_id uuid references app_user(id);
update crate set responsible_user_id = created_by;
create index idx_crate_responsible_user on crate(responsible_user_id);

-- What each crate stores in the installation's artifact storage. No foreign keys: the sizes are written in their own
-- transaction, which cannot see a crate that is still being created.
create table crate_artifact (
    artifact_key varchar(1024) primary key,
    crate_id uuid not null,
    length bigint not null
);
create index idx_crate_artifact_crate on crate_artifact(crate_id);
create table crate_storage_usage (
    crate_id uuid primary key,
    bytes bigint not null
);
insert into crate_artifact(artifact_key, crate_id, length)
select a.artifact_key, a.crate_id, max(a.artifact_length) from acquisition_record a
where a.artifact_key is not null and a.artifact_length is not null and a.crate_id is not null
  and not exists (select 1 from crate_backend_settings b where b.crate_id = a.crate_id and b.storage_mode = 'S3')
group by a.artifact_key, a.crate_id;
insert into crate_storage_usage(crate_id, bytes)
select c.id, coalesce((select sum(a.length) from crate_artifact a where a.crate_id = c.id), 0) from crate c;

create table usage_daily (
    user_id uuid not null references app_user(id) on delete cascade,
    usage_date date not null,
    answers bigint not null,
    primary key (user_id, usage_date)
);

-- Why a run was stopped, such as a full storage. Other failures are found through the run's work items.
alter table ingestion_run add column failure_reason varchar(1000);
