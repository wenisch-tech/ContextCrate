# Roles and limits

Roles decide what users may do in an installation and how much they may use: how many crates they create, which models and
stores they may choose, how much content they keep, and how many answers they ask for. Global administrators manage them under
**Administration → Roles**.

A role does not replace the other two levels of [authorization](../authorization.md):

- **Administrator** is a separate flag on the account. Administrators have no limits.
- **Viewer, Editor, Owner** still decide what a user may do inside a crate.

## How roles apply

- A user can have **several roles; the most generous wins**. Something is allowed when any of the roles allows it, and the
  highest limit counts. Lists (shared models, source types, crates) are added together.
- Users without a role get the built-in **Default** role. It is not added to other roles. It can be edited, but not deleted.
- **0 means unlimited** for every number. To forbid something, switch it off instead of setting its number to 0.
- A number only counts from roles whose switch is on. A role that does not allow creating crates cannot lift another role's
  limit of one crate.

Every crate has a **responsible user**: at first the user who created it. The limits of that user's roles apply to the crate, whoever
works in it. Limits for answers and searches follow the user who asks; requests with a crate API key count for the crate's
responsible user. Administrators can change the responsible user under **Administration → Crates → Reassign**. Crates of an
administrator, and crates without a responsible user, are not limited.

## What a role contains

| Group | Settings |
| --- | --- |
| Crates | Create crates, crates per user, add members, additional members per crate, agent memory crates |
| Models | Models from the server configuration, own endpoints, local models, shared models (all, selected or none) |
| Storage and search | Built-in storage and its size per user, built-in search, own S3 storage, own search backend, ignoring TLS errors |
| Content | Source types, sources per crate, documents per crate, minimum time between scheduled runs |
| Usage | Parallel indexing requests, parallel answers and searches, answers and searches per minute, answers per day |
| Features | Personal and crate API keys, export, import, knowledge graph, evaluation, image descriptions, crate system prompts |
| Crate access | Crates that every user of the role can open as Viewer or Editor |

### Example: one private crate per user

1. Under **Administration → Roles**, choose **New role**.
2. Allow **Create crates** and set **Crates per user** to `1`.
3. Leave **Add members** off.
4. Allow the built-in storage and the built-in search backend, or the user's own ones. Without both, no crate can be created.
5. Leave **Crate API keys** off as well if the crate must not be shared through a key.

Nobody can be added to such a crate, not even by another Owner. The responsible user is not counted as an additional member.

### Details worth knowing

- **Storage** counts the files in the built-in storage, for all crates of a user together. An own S3 bucket does not count, and
  neither does the search index; use the document limit for that. Every ingestion run stores a copy of what it fetched until it has been
  compared with the existing document, so leave some room above the size of the content.
- **When storage is full**, new runs are refused and a running one stops with the reason. What was read until then stays.
  When the **document limit** is reached, further new documents are skipped, and existing ones are still updated.
- **Shared models** also have to be *available to all users* in the Models tab. A role can only narrow that down.
- **Parallel and per-minute limits** are counted by each instance of ContextCrate, so with two control-plane instances a user can reach up to
  twice the number. Answers per day are counted for the whole installation, and evaluation runs are not counted.
- **Crate access** through a role is not a membership. It ends when the role is changed, removed or deleted. To add a crate to a role,
  you need to be its Owner or have an active elevation, and the crate's audit log records it.

### Making a role stricter

Nothing is deleted. Existing crates, members, content and model choices stay and keep working, but new ones beyond the role
are refused. These settings apply immediately, also to what exists: usage limits, image descriptions, crate system prompts, API keys (existing keys
stop working until they are allowed again), and the models from the server configuration.

## Assigning roles

**Manually:** Administration → Users → **Permissions and limits**. The page also shows the resulting permissions and which role they come from.

**From the identity provider:** enter the names of roles or groups under *Assign from the identity provider* in the role. Users whose
OIDC token contains one of them get the role when they sign in, and lose it at the next sign-in without it. Manually assigned
roles are never changed by this. See [OIDC](oidc.md#roles-from-the-identity-provider).

Users see their own roles, limits and current usage under **My limits**.

## Refusals

| Status | Meaning |
| --- | --- |
| `403` | The role does not allow this |
| `409` | A limit is reached, for example sources or storage. A crate beyond the crate limit answers `403` |
| `429` | Too many answers or searches. `Retry-After` says after how many seconds to try again |

The message names the limit and its value.

## REST API

| Method | Path | Purpose |
| --- | --- | --- |
| GET, POST | `/api/v1/admin/roles` | List or create roles |
| GET, PUT, DELETE | `/api/v1/admin/roles/{id}` | Read, replace or delete a role |
| POST | `/api/v1/admin/roles/{id}/duplicate` | Copy a role, without users and identity provider names |
| GET, PUT | `/api/v1/admin/users/{id}/roles` | Read or set the manual roles: `{"roleIds": ["…"]}` |
| PUT | `/api/v1/admin/crates/{id}/responsible-user` | `{"userId": "…"}`; the answer contains warnings about exceeded limits |
| GET | `/api/v1/account/limits` | The caller's own roles, limits and usage |

```json
{
  "name": "Support",
  "description": "One private crate per user",
  "permissions": ["CREATE_CRATES", "BUILT_IN_STORAGE", "BUILT_IN_SEARCH", "PERSONAL_API_KEYS"],
  "limits": {"CRATES": 1, "STORAGE_BYTES": 100000000, "PARALLEL_ANSWERS": 2},
  "modelAccess": "SELECTED",
  "models": ["<shared model UUID>"],
  "allConnectors": false,
  "connectors": ["HTTPS", "GIT"],
  "crates": {"<crate UUID>": "VIEWER"},
  "oidcValues": ["support-team"]
}
```

`PUT` replaces the whole role. **A permission you leave out is off, and a limit you leave out is unlimited**, so send the complete role.

## Upgrading from 2.x

The installation-wide switches under **Policies** moved into the Default role, and the upgrade copies their values, so nobody's rights change:

| Old crate creation mode | After the upgrade |
| --- | --- |
| `EVERYONE` | Default allows creating crates |
| `ADMINS_ONLY` | Default does not allow creating crates |
| `ENTITLED_USERS` | Default does not allow it. A new role **Crate creators** does, and the entitled users have it |

Creators become the responsible users of their crates, and no limit is set.

These endpoints were removed; use the role endpoints instead:

- `PUT /api/v1/admin/settings/crate-creation`
- `PUT /api/v1/admin/settings/backend-policy`
- `PUT /api/v1/admin/users/{id}/creation-entitlement`
- `allowCrateSystemPrompts` in `PUT /api/v1/admin/settings/system-prompts`

A crate with its own model endpoint but without a key no longer gets the API key (or, for the answer model, the extra headers) of the server configuration. If
such a crate relied on it, enter a key in its settings.

Administrators who got their role from Keycloak lose it at the next sign-in without that role. See [OIDC](oidc.md#global-administrator-mapping).

Disabling an account now also ends its open sessions, blocks its personal API keys and refuses its OIDC sign-in.
