-- Indexing: how many model requests (embeddings, enrichment, image descriptions) a crate may run at the same time.
alter table crate_rag_settings add column indexing_max_parallel_requests integer not null default 4;
