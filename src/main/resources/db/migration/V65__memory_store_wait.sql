-- memory_store answers as soon as the entry is saved unless a crate asks it to wait.
alter table crate_memory_settings add column wait_for_store boolean not null default false;

-- The names and facts an agent sent with an entry, kept until they are read in the background.
alter table normalized_document add column memory_stated text;
