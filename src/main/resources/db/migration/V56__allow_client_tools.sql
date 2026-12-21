-- Lets clients of the OpenAI-compatible endpoint pass their own tools (function calling) to the answer model. Off by default.
alter table crate_rag_settings add column allow_client_tools boolean not null default false;
