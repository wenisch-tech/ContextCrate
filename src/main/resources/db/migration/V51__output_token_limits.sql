-- Output-token limits: graph extraction needs far more room than a normal answer (a truncated reply loses entities).
alter table crate_rag_settings add column graph_extraction_max_tokens integer not null default 4096;
alter table shared_model add column max_output_tokens integer;
