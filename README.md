# EO DataHub Keycloak

This repo builds the EO DataHub Keycloak image: upstream Keycloak plus the EODH
SPI plugins (`eodh-keycloak-plugins/`) and the Keycloakify login theme. Both are
built inside the Dockerfile — no locally built artifacts are committed, and no
manual publish or deploy steps are needed.

## Local development

A local stack (Keycloak + Postgres + a mock workspaces API) is provided via
Docker Compose. `test-realm.json` is imported automatically on startup.

```bash
make run-dev      # docker compose up --build -d, then follow logs
make stop-dev     # docker compose down
make destroy-dev  # docker compose rm -fsv
```

Keycloak is served on port 8080, Postgres on 8432 and the workspaces mock on
8000.

## Building the image locally

```bash
make container-build            # tags eodh-keycloak:dev
make container-build image=foo version=bar
```

There is no manual push target — publishing is done by CI (see
[Releasing](#releasing)).

## Plugins

The Keycloak SPI plugins live in `eodh-keycloak-plugins/` (a Maven project).
They are built automatically in the Docker `plugin-builder` stage. For local
iteration outside Docker:

```bash
cd eodh-keycloak-plugins
mvn clean package
```

## Theme

The login theme is built from
[EO-DataHub/keycloakify-starter](https://github.com/EO-DataHub/keycloakify-starter)
at the commit pinned by the `THEME_REF` build arg in the `Dockerfile`.

To update the theme:

1. Make and merge your changes in `keycloakify-starter` (see that repo for the
   storybook-based development workflow).
2. Open a PR here bumping `THEME_REF` in the `Dockerfile` to the new commit SHA.

For a one-off local experiment you can build against any commit without
touching the Dockerfile:

```bash
docker build --build-arg THEME_REF=<sha> -t eodh-keycloak:theme-test .
```

### Enabling the theme in a new realm (one-time)

After deploying to a new environment, log in to the master Keycloak (admin
password is in AWS Secrets Manager), switch to the `eodhp` realm (not master),
then go to `Realm settings > Themes` and select the `keycloakify-starter`
theme.

## Login activity

The realm saves `LOGIN` and `REGISTER` user events for 400 days. Hub admins
download them as monthly CSVs from *Hub users > Login activity* in the
web-presence CMS admin, which reads them through the `web-presence-admin`
service account (`realm-management` roles `view-users`, `query-users` and
`view-events`) and the `kc-admin-api` default client scope, which Keycloak
26.8.2+ requires for Admin API calls.

The `eodh-last-login` event listener stores the time of each user's latest
successful login in the `lastLoginTime` attribute (milliseconds since the
epoch). Token refreshes don't count. The user profile declares the attribute as
admin-view only and not editable.

`test-realm.json` has the same event settings and a `web-presence-admin`
client. To use it from a local web presence, set:

```bash
KEYCLOAK_ADMIN_BASE_URL=http://localhost:8080
KEYCLOAK_REALM=test
KEYCLOAK_ADMIN_CLIENT_SECRET=web-presence-admin-local-secret
```

`--import-realm` skips realms that already exist, so after changing
`test-realm.json` run `docker compose down -v` to re-import it.

Realm imports only create realms, so deployed realms need these settings
applied by hand; the steps are in the
[eodhp-argocd-deployment](https://github.com/EO-DataHub/eodhp-argocd-deployment)
Keycloak README (`apps/keycloak/README.md`).

## Passkeys

Passkeys are an extra way to sign in to an account that already exists; they
do not replace the identity providers and there is no passkey-only sign-up. A
passkey is a credential on the same Keycloak user, so the user ID, roles and
linked providers are unchanged whichever way the user signs in.

They are switched on per realm under *Authentication > Policies > WebAuthn
Passwordless Policy*: set *Enable Passkeys* on, *Require discoverable
credential* to Yes, *Discoverable credential* to Required and *User
verification requirement* to Required. Keycloak marks *Require discoverable
credential* as deprecated, but the theme's passkey registration page reads only
that option. With only the newer one set, some authenticators create
credentials that are not discoverable, and the *Sign in with Passkey* button
cannot use those.
`test-realm.json` has these settings (`webAuthnPolicyPasswordless*`). With them
on, the login theme shows a *Sign in with Passkey* button; with them off the
page is unchanged.

Users add a passkey in the account console (`/realms/<realm>/account`) under
*Account security > Signing in*, with *Set up Passkey*. Keycloak lists passkeys
there while passkeys are on, because the Username Password Form in the default
browser flow then offers them. The page runs the
`webauthn-register-passwordless` required action, which is enabled by default;
an app can start the same action by sending the user to the authorization
endpoint with `kc_action=webauthn-register-passwordless`.

With the relying party ID left empty, the default, a passkey is bound to the
Keycloak hostname, so each environment has its own and they stop working if the
hostname changes. How to remove someone's access is in the
eodhp-argocd-deployment Keycloak README.

### Passkey prompt

The `eodh-setup-prompt` required action asks users without a passkey to add
one after they sign in, with *Add a passkey*, *Not now* and *Don't ask again*.
*Add a passkey* opens the usual setup page, with a *Cancel* button that
continues the sign-in. The prompt appears only after an interactive browser
sign-in, including sign-ins through Google, Microsoft or GitHub, and only while
passkeys and the `webauthn-register-passwordless` action are on. It never
appears for the password grant, `prompt=none`, SSO into another app, links in
emails such as execute-actions, or an app-initiated action such as *Set up
Passkey* in the account console. The page
is in the login theme, so the realm must use it.

It is off until it is registered in a realm: *Authentication > Required
actions*, or `POST /admin/realms/<realm>/authentication/register-required-action`
with `{"providerId": "eodh-setup-prompt", "name": "EODH setup prompt"}`.
Registering enables it, after all other required actions; keep it last. Its config (the gear
icon, or `PUT .../required-actions/eodh-setup-prompt/config`):

- `role`: only prompt users with this role. Empty prompts everyone.
- `skipMode`: `always` (default) offers *Not now* and *Don't ask again*;
  `until` offers only *Not now*, up to and including the `skipUntil` date
  (`YYYY-MM-DD`, UTC); `never` offers only *Add a passkey*. Users can still
  cancel on the setup page, so in `never` mode they are asked at every sign-in.
- `snoozeDays`: how long *Not now* lasts, 30 by default.

*Not now* sets `passkeyPromptSnoozedUntil` (milliseconds since the epoch) and
*Don't ask again* sets `passkeyPromptDeclined` to `true`. `until` mode ignores
`passkeyPromptDeclined`, and snoozes too once the date has passed. `never` mode
ignores both. Declare both attributes in the user profile so that only admins
can view and edit them; to show someone the prompt again, an admin clears the
attribute on their user. `test-realm.json` does this and registers the action.

## Releasing

CI (`.github/workflows/publish.yaml`) builds the image and publishes it to the
public ECR on every push:

- **Branch push** → image tagged with the sanitized branch name (`/` becomes
  `-`), for testing.
- **Push to `main`** → image tagged `latest`.
- **Tag push** → the release path. Push a tag like `v26.4.7-1.2.0` and CI
  publishes `public.ecr.aws/eodh/eodh-keycloak:26.4.7-1.2.0`. The tag must be
  valid semver.

The workflow requires the GitHub Actions variables `IMAGE_NAME`,
`AWS_ROLE_ARN` and `AWS_ECR_ALIAS` (checked by the `Prechecks` job) and uses
OIDC to assume the AWS role.
