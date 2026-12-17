alter table crate_rag_settings add column memory_mode varchar(16) not null default 'smart';
alter table crate_rag_settings add column memory_last_k int not null default 6;
