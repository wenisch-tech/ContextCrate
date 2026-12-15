alter table crate add column kind varchar(16) not null default 'DOCUMENT';
alter table crate_rag_settings add column memory_strategy varchar(32) not null default 'raw';
