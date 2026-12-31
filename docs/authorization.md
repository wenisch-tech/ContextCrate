# Authorization

ContextCrate separates installation administration, access roles and crate membership. [Roles](operations/roles.md) decide what a user may create and use in the installation; the membership decides what they may do inside a crate. Being a global administrator does not silently grant access to crate content.

## Crate membership

| Capability | Viewer | Editor | Owner |
|---|:---:|:---:|:---:|
| Browse sources, ingestion jobs, runs, documents, and results | ✓ | ✓ | ✓ |
| Search and generate answers | ✓ | ✓ | ✓ |
| Create/edit sources/jobs and start/cancel runs |  | ✓ | ✓ |
| Manage extraction rules and rebuilds |  | ✓ | ✓ |
| Commit or rebuild an index |  | ✓ | ✓ |
| Change RAG/provider settings |  |  | ✓ |
| Manage members and crate keys |  |  | ✓ |
| Export, archive, restore, or purge |  |  | ✓ |

The [role](operations/roles.md) of the user responsible for the crate can limit this further, for example whether members can be added. A role can also open a crate for all its users as Viewer or Editor. The higher of role access and membership counts.

A crate must always retain at least one Owner.

## Onboarding memberships

An administrator can configure an installation-wide onboarding policy for newly provisioned local
and OIDC accounts. Automatic assignment adds the account as a `VIEWER`; it never grants editing or
owner authority. Alternatively, the onboarding flow can require one first crate creation. That
one-time creation is allowed even when the user's roles do not allow creating crates, and makes the new user
the crate Owner. See [Administration](operations/administration.md).

## Administrator elevation

Administrators manage accounts, roles, queues, and infrastructure. To inspect or change crate content they must enter a reason and start a temporary elevation.

```mermaid
sequenceDiagram
  participant A as Administrator
  participant C as ContextCrate
  participant L as Audit log
  A->>C: Start elevation(crate, reason)
  C->>L: ADMIN_ELEVATION_STARTED
  C-->>A: Owner access for 30 minutes
  A->>C: Elevated crate action
  C->>L: Action correlated with elevation
  C->>L: Exit or expiry
```

The UI displays a persistent elevation banner. Elevation ends explicitly or after 30 minutes. It never changes the crate membership table.

Elevations are started and ended from the administration panel at `/admin` — see [Administration](operations/administration.md), which also documents the rules that stop an administrator from locking themselves, or the installation, out.

## API keys

Personal keys belong to a user and follow that user's changing memberships. Crate service keys belong to one crate and receive fixed Viewer or Editor authority; service keys cannot be Owners.

Tokens begin with `cc_` and are shown only once. They are presented either as `X-API-KEY` or as `Authorization: Bearer <token>`; the bearer form exists so that MCP clients, which send it by convention, can authenticate. HTTP Basic credentials are never treated as a token. ContextCrate stores a SHA-256 hash and a short display prefix. A role can forbid personal or crate keys, which also blocks existing ones. A disabled user's personal keys stop working. Revoking a personal key requires its owner; revoking a crate key requires a crate Owner.

## Resource authorization

Authorization is based on the crate in the URL and the resource's stored `crate_id`. Session state is only a navigation preference. Supplying an ID from another crate results in denial or not-found behavior and never causes ContextCrate to infer a different crate.

## See also

- [Crates](crates.md): membership and creation.
- [Roles and limits](operations/roles.md): what users may create and use.
- [Administration](operations/administration.md): managing users and administrators.
- [OIDC](operations/oidc.md): single sign-on and role mapping.
- [REST API](api.md): personal and service keys.
- [Security](security.md): hardening checklist.
