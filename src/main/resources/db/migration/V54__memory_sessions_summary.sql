alter table normalized_document add column memory_session_id varchar(200);
create index idx_normalized_document_memory_session on normalized_document (crate_id, memory_session_id, created_at);

alter table crate_rag_settings add column memory_sessions_enabled boolean not null default false;

create table memory_session_summary (
    crate_id uuid not null references crate(id) on delete cascade,
    session_id varchar(200) not null,
    summary text,
    summary_updated_at timestamp with time zone,
    summarized_through timestamp with time zone,
    summary_model varchar(500),
    summary_error varchar(1000),
    primary key (crate_id, session_id)
);

create table crate_memory_summary_settings (
    crate_id uuid primary key references crate(id) on delete cascade,
    enabled boolean not null default false,
    trigger_messages integer not null default 10,
    shared_model_id uuid,
    base_url varchar(2000),
    model varchar(500),
    api_key varchar(2000),
    timeout_seconds integer not null default 120
);
