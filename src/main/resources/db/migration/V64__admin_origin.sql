-- Whether the administrator role came from the identity provider, which may then take it away again.
-- Existing administrators count as appointed in ContextCrate, because their origin is not known.
alter table app_user add column admin_from_oidc boolean not null default false;
