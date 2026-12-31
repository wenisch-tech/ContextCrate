# OIDC with Keycloak

ContextCrate supports OpenID Connect login through Spring Security. On a successful OIDC login,
ContextCrate creates the local application account if it does not already exist, using the verified,
signed ID token's `email` claim as its identity. If Keycloak does not supply email, it uses
`preferred_username`.
That username must be unique and stable: changing it creates a separate local account. Local crate
memberships remain managed by ContextCrate.

## Keycloak realm

Create a realm and a confidential OIDC client. The client must use the authorization-code flow and
request `openid`, `profile`, and `email`. ContextCrate always includes these required scopes,
even when the scope setting is absent or only lists additional scopes. This matches Kairos and
keeps Spring Security on its OIDC path, including signed ID token and nonce validation.
Configure the exact callback URL:

```text
https://app.example.com/login/oauth2/code/keycloak
```

ContextCrate does not call Keycloak's UserInfo endpoint. Configure Keycloak protocol mappers so
the signed ID token contains either `email` or `preferred_username`. To synchronize administrator
access, include assigned realm or client roles in the ID token as well.

Allow user registration in the realm when users should self-register. In Keycloak this is the
**User registration** realm setting. Configure email verification and SMTP before enabling it on
an Internet-facing deployment.

## ContextCrate configuration

Configure Spring Security's standard provider registration. The issuer URI must be externally
reachable by the user browser and by the ContextCrate control-plane pod.

```yaml
spring:
  security:
    oauth2:
      client:
        registration:
          keycloak:
            client-id: contextcrate
            client-secret: ${CONTEXTCRATE_OIDC_CLIENT_SECRET}
            scope: openid,profile,email
        provider:
          keycloak:
            issuer-uri: https://auth.example.com/realms/contextcrate
```

With `contextcrate.security.oidc.enabled` on, the sign-in page has a **Sign in with Keycloak** button that leads to
`/oauth2/authorization/keycloak`.

## Sign-in page

| Environment variable | Default | Effect |
|---|---|---|
| `CONTEXTCRATE_SECURITY_OIDC_BUTTON_LABEL` | empty | Text of the button, for example `Sign in with Company SSO`. Empty means `Sign in with Keycloak`. |
| `CONTEXTCRATE_SECURITY_OIDC_HIDE_LOCAL_LOGIN` | `false` | Leaves the e-mail and password form off the page. Ignored while OIDC is disabled. |
| `CONTEXTCRATE_SECURITY_OIDC_AUTO_LOGIN` | `false` | Skips the page and goes straight to the provider. Ignored while OIDC is disabled. |

With the Helm chart, set `security.oidc.buttonLabel`, `security.oidc.hideLocalLogin` and `security.oidc.autoLogin`.

:::caution Hiding the form does not switch off passwords
The server still accepts local passwords, for example with HTTP Basic on the REST API. Change the password of the initial
administrator (`admin@contextcrate.local` / `admin` unless you set `CONTEXTCRATE_ADMIN_PASSWORD`).

While single sign-on cannot be loaded, the form is shown in spite of this setting (see below). When the provider loads but sign-in still
fails, for example because of a wrong client secret, set the variable to `false` and restart to use a local account.
:::

## Automatic sign-in

With `CONTEXTCRATE_SECURITY_OIDC_AUTO_LOGIN=true`, a visitor who is not signed in is sent to the provider at once. This needs the
`keycloak` registration to be the only one configured; otherwise the setting is not applied and the log says so.

The sign-in page is still shown after a failed single sign-on and while the provider cannot be loaded. To use a local account although
the provider works, open `/login?local` (the form has to be visible, see `CONTEXTCRATE_SECURITY_OIDC_HIDE_LOCAL_LOGIN`).

## Signing out

Signing out leads to `/logged-out`, which does not sign in again by itself. It ends the ContextCrate session only. The session at the
identity provider stays, so **Sign in again** usually asks for no password. On a shared computer, sign out at the provider as well.

## When the identity provider is unavailable

ContextCrate starts and runs whether or not the provider can be reached or the client registration is complete. Only single sign-on is
affected:

- The provider is contacted shortly after the start and, if that fails, again at a later sign-in (at most every 30 seconds). Nothing has to
  be restarted once the provider is back.
- The log says why, in a warning that begins with `Single sign-on is unavailable`.
- The button leads back to the sign-in page with an error message.
- A provider that does not answer delays the sign-in page or the button by 5 seconds at most.
- With the form hidden, it is shown again, together with a notice that single sign-on is not available.

Local accounts, API keys and the health endpoints keep working.

## HTTPS reverse proxies

ContextCrate automatically uses standard forwarded headers when deriving its public URL. This makes
the callback URL HTTPS when TLS terminates at an ingress or reverse proxy. Ensure the proxy sends
`X-Forwarded-Proto`, `X-Forwarded-Host`, and, when needed, `X-Forwarded-Port`; Kubernetes ingress
controllers normally provide these headers. Do not expose the application directly to untrusted
clients that can supply those headers themselves.

## Self-signed or internal CA certificates

If the issuer is served with a certificate ContextCrate's JVM does not already trust (common for
internal Keycloak instances), single sign-on is unavailable and the log shows a `PKIX path building failed` error from
resolving `.well-known/openid-configuration`. Prefer importing the CA into the JVM truststore.
When that is not possible, set:

```yaml
contextcrate:
  security:
    oidc:
      trust-all-certificates: ${CONTEXTCRATE_SECURITY_OIDC_TRUST_ALL_CERTIFICATES:false}
```

or the environment variable `CONTEXTCRATE_SECURITY_OIDC_TRUST_ALL_CERTIFICATES=true`. This skips
TLS certificate validation for OIDC issuer discovery, token exchange, and ID token JWKS retrieval
only — it does not affect any other outbound connection. Enable it only for identity
providers you already trust on an internal/self-signed CA; it removes protection against a
network-level attacker impersonating the identity provider.

`CONTEXTCRATE_TLS_TRUST_ALL_CERTIFICATES=true` (see [Configuration](../configuration.md#tls-certificate-validation))
implies this flag, plus the same trust-all behavior for every other outbound connection
ContextCrate makes. Prefer the OIDC-only flag above unless other integrations also need it.

With the Helm chart, set:

```yaml
security:
  oidc:
    enabled: true
    trustAllCertificates: true
```

## Global administrator mapping

Create a Keycloak role named exactly `ContextCrate_Admin` and assign it to a user. ContextCrate
reads realm roles, client roles, and the top-level `roles` and `groups` claims on every login. A user holding that
role becomes a global `ADMIN`. When a later login comes without the role,
ContextCrate takes the administrator role away again, with two exceptions: administrators appointed in **Administration → Users** keep it, and so
does the last enabled administrator.

Administrators from before version 3.0 count as appointed in ContextCrate, because the origin of their role was not recorded. If Keycloak should
manage one of them, use **Revoke admin** once; the next login with the role makes them an administrator again.

Global administrators still need a crate membership, or a temporary audited administrator
elevation, to read or modify crate content. This preserves ContextCrate's crate isolation model.

## Roles from the identity provider

[ContextCrate roles](roles.md) can be assigned automatically. In **Administration → Roles**, open a role and enter the names of
roles or groups under **Assign from the identity provider**, one per line. The complete name has to match. Upper and lower case and
Keycloak's leading `/` of a group do not matter.

ContextCrate compares them with the signed ID token at every login. It reads the claims `roles` and `groups`, and Keycloak's
realm and client roles. For groups in Keycloak, add a **Group Membership** mapper with the claim name `groups` and *Add to ID token* to the client.

If your provider uses another claim, name it in `contextcrate.security.oidc.additional-role-claims`, comma-separated, or as an environment
variable. A dot leads into a nested claim:

```bash
CONTEXTCRATE_SECURITY_OIDC_ADDITIONAL_ROLE_CLAIMS=https://example.com/teams,org.unit
```

With the Helm chart, set `security.oidc.additionalRoleClaims`.

A role that no longer matches is taken away at the next login. Manually assigned roles stay.

Users disabled in ContextCrate cannot sign in through OIDC.

## Kubernetes deployment

The supplied GitOps deployment creates `auth.contextcrate.eu`, imports a `contextcrate` realm,
enables self-registration, and creates the confidential `contextcrate` client. It stores the
Keycloak bootstrap administrator password and OIDC client secret in Kubernetes Secrets. Rotate
both after initial deployment and update the client secret in both Keycloak and the ContextCrate
deployment secret together.
