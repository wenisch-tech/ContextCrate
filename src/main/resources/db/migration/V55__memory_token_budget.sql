alter table crate_rag_settings add column memory_token_budget int not null default 4000;
alter table crate_rag_settings add column memory_tokenizer varchar(32) not null default 'o200k_base';
alter table normalized_document add column memory_tokens int;
alter table normalized_document add column memory_tokenizer varchar(32);
