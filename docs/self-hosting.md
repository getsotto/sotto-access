# Install Sotto Access

Use one Access container, its own PostgreSQL 16 database and an HTTPS hostname served by the Sotto Caddy edge. Access includes the Java 25 runtime and browser application. Operators need Docker Engine with Compose, OpenSSL and a registered GitHub OAuth client on their self hosted Sotto installation.

## Choose a compatible pair

| Access build | Sotto issuer | Workflow available |
| --- | --- | --- |
| [v0.1.0](https://github.com/getsotto/sotto-access/releases/tag/v0.1.0) | [v0.12.0](https://github.com/getsotto/sotto/releases/tag/v0.12.0) | Requests, reviews, published catalogue, asynchronous grant observation and guarded restore. |
| v0.2.0 candidate | [v0.12.0](https://github.com/getsotto/sotto/releases/tag/v0.12.0) | The same issuer contract supports My requests, the organisation dashboard, opt-in in-app notices and the awaiting grant digest. |
| Managed Cloud pilot | Cloud contract pinned in `contracts/sotto/cloud/revision` | Cloud eligibility, pilot admission and Cloud catalogue permissions require the newer issuer contract and separate pilot configuration. |

The self-hosted issuer pin is `50a45a74c138933aaa862f5265ac21b8b4e1efeb`. The contract SHA-256 is `e2b65d53b324ec1e32464d12d726676cbf0cd46b1a29486dcd105d7341485327`. The release workflow checks the signed contract and both upstream container manifests.

Build a local candidate with JDK 25.

```sh
./mvnw clean verify
docker build --tag sotto-access:0.2.0-candidate .
```

For installation, use the three immutable GHCR references recorded with the published Access release. Set the Sotto Compose `server.image` and `caddy.image` to the recorded server and web digests, and `ACCESS_IMAGE` to the Access digest. Keep the prior references with your backup. [Release qualification](protocol-gate.md#qualify-the-packaged-pair)

## Register the deployment

Use distinct DNS names for Sotto and Access. Both browsers and the Access container must reach the public Sotto HTTPS origin and trust its certificate. Set up GitHub sign in on Sotto. Generate the following files once in **new**, private directories on the deployment's secret volume. Use `keys` for Access and `issuer` for Sotto.

```sh
set -e
umask 077
mkdir keys issuer
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out keys/deployment.pem
openssl pkey -in keys/deployment.pem -pubout -out keys/deployment.pub.pem
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out issuer/signing.pem
cp keys/deployment.pub.pem issuer/deployment.pub.pem
(printf 'current=initial\ninitial=' && openssl rand -base64 32) > keys/credentials.properties
```

Give the Access container group (GID 10001) read and directory traversal permission, for example `chgrp -R 10001 keys`, `chmod 0750 keys` and `chmod 0440 keys/*` on Linux. For rootless engines use the corresponding mapped group on the host. Mount `issuer` read only on the Sotto server and grant its service account the same limited access there. Back up the credential keyring and deployment keypair separately from the Access database.

Register these settings in the Sotto server's issuer environment file. Set both Sotto public URL and web origin to the existing public Sotto origin. [Sotto issuer configuration and rotation](https://github.com/getsotto/sotto/blob/50a45a74c138933aaa862f5265ac21b8b4e1efeb/deploy/ACCESS-ISSUER.md)

```dotenv
SOTTO_ACCESS_CLIENT_ID=sotto-access
SOTTO_ACCESS_CALLBACK_URL=https://access.example.org/login/oauth2/code/sotto
SOTTO_ACCESS_SETUP_CALLBACK_URL=https://access.example.org/access/setup
SOTTO_ACCESS_DEPLOYMENT_PUBLIC_KEY_FILE=/run/sotto-access/deployment.pub.pem
SOTTO_ACCESS_ISSUER_PRIVATE_KEY_FILE=/run/sotto-access/signing.pem
```

## Attach the existing HTTPS edge

Point the Access DNS record at the Sotto edge. Create a dedicated network once with `docker network create sotto-access-edge`. Copy the matching Sotto release's root `Caddyfile` into your deployment configuration and append a separate site block. Copy the Access checkout's `deploy/access.caddy` alongside it.

```caddyfile
access.example.org {
    import /etc/caddy/access.caddy
}
```

Add the following override to your existing Sotto production Compose invocation. Paths in the example are absolute paths on the host. Retain the same Compose project, env file and existing overrides. The edge needs both the existing Sotto network and the new network. Only attach trusted services to the edge network because Access accepts forwarded host and scheme from its proxy.

```yaml
services:
  server:
    env_file: [/srv/sotto/issuer.env]
    volumes:
      - /srv/sotto/issuer:/run/sotto-access:ro
  caddy:
    networks: [default, access_edge]
    volumes:
      - /srv/sotto/Caddyfile:/etc/caddy/Caddyfile:ro
      - /srv/sotto/access.caddy:/etc/caddy/access.caddy:ro
networks:
  access_edge:
    external: true
    name: sotto-access-edge
```

## Start Access

Create a private env file outside the checkout, for example `/srv/sotto-access/access.env` with mode 0600. Set the following values. Generate a distinct random password for each database role with `openssl rand -hex 32`. The bootstrap script provisions the database and restricted application role on first start. [Database permissions](database.md)

| Variable | Value |
| --- | --- |
| `ACCESS_IMAGE` | Qualified image by digest, or `sotto-access:0.2.0-candidate` in a rehearsal |
| `SOTTO_ORIGIN` | Public HTTPS origin such as `https://sotto.example.org`, without a trailing slash |
| `ACCESS_HOST` | Access hostname such as `access.example.org` |
| `ACCESS_CLIENT_ID` | Exact client ID registered on Sotto |
| `ACCESS_KEY_DIRECTORY` | Absolute path to the Access `keys` directory |
| `POSTGRES_PASSWORD` | PostgreSQL administrator password |
| `ACCESS_DB_PASSWORD` | Password for the `sotto_access` role |
| `ACCESS_HISTORY_RETENTION` | Optional duration for terminal history, default `90d` |
| `ACCESS_DATABASE` | Optional database name after a guarded restore, default `sotto_access` |
| `ACCESS_EDGE_NETWORK` | Optional existing edge network name, default `sotto-access-edge` |

From the Access checkout, start the services. Apply the Sotto Compose override to the existing Sotto stack, then check both public origins.

```sh
docker compose --env-file /srv/sotto-access/access.env -f deploy/compose.yaml up -d
curl --fail https://sotto.example.org/integrations/access/oidc/.well-known/openid-configuration
curl --fail https://access.example.org/actuator/health
```

Sign in on the Access home page. A current owner opens the connection controls in Sotto's organisation team panel, starts setup, follows the link and selects **Complete setup**. On the connection page open **Requestable environments**, publish an environment and share its link with a member.

A member submits a request, a different admin reviews it and an owner or admin with the environment key shares it in Sotto. The request moves from **Approved** to **Fulfilled** after Access observes the grant. Sharing before anyone reviews produces **Access already granted**. A sole owner who already holds the grant can open the environment immediately. If a separate reviewer is needed, follow the members link to invite someone or appoint a trusted member as admin. Existing Sotto sharing also remains available. [Request and review workflow](../README.md#request-access)

## Upgrade and recover

The v0.1.0 image uses schema 10. The candidate applies migrations 11 and 12 for notification preferences and grant reminder evidence. Existing requests, history, publications and connection credentials carry forward. Everyone begins with notifications off and can opt in separately for each organisation.

Before cutover, record the installed image digests, issuer registration, history retention and mounted key IDs. Stop all Access instances and take a verified schema 10 backup. Retain the matching keyring and deployment keypair. Keep the existing Compose project and database volume for the upgrade. Change `ACCESS_IMAGE` in the env file, then start the candidate. Startup runs Flyway as the restricted role.

```sh
docker compose --env-file /srv/sotto-access/access.env -f deploy/compose.yaml stop access
# Set ACCESS_IMAGE to the qualified replacement.
docker compose --env-file /srv/sotto-access/access.env -f deploy/compose.yaml up -d --no-deps access
curl --fail https://access.example.org/actuator/health
```

Sign back in and reopen a known pending request and a reviewed request. Verify the decision history, connection status and catalogue from the original organisation.

To return to v0.1.0 after schema advancement, keep the upgraded database isolated. Import the verified pre-upgrade archive into a fresh recovery database with the restore guard. Set `ACCESS_DATABASE` to that database and start the prior Access image with the matching keys and authoritative Sotto issuer. Use the retained references for the Sotto server and web images. Reconcile requests or decisions recorded after the archive before resuming normal operation. [Backup and restore runbook](backup-restore.md#import-with-the-restore-guard)

### Cut over to reviewer group routing

Before applying migration 22, stop all Access instances and workers that lack
reviewer group support, and prevent their restart against the upgraded database.
Start only compatible builds before reopening traffic. Use a stopped cutover
when introducing group routing. Older builds can serve or decide grouped work
as ordinary threshold-based work and can save policies without a group binding.

Flyway validates on startup by default, but its default `*:future` validation
rule ignores applied migrations newer than those known to the starting binary.
An older binary can therefore start against the upgraded schema. A process
already running does not repeat startup validation when another process
migrates the database. Enforce version isolation in deployment.

For rollback, keep the upgraded database isolated and use a guarded restore
with a schema-compatible build. If the recovery point lacks group routing or
later group changes, keep the affected workflow paused until the recovery
checks are complete. [Reviewer group recovery](backup-restore.md#reviewer-group-recovery)

| Symptom | Check |
| --- | --- |
| Caddy returns 502 | Confirm the edge and Access share the named network, the Access container is running and its logs show completed database migration. |
| Access cannot start | Verify database role credentials and key read permissions for UID 10001. A changed env file alone does not rotate a password already stored in PostgreSQL. |
| Sign in loops or the callback fails | Compare the registered URLs, HTTPS host, Caddy forwarding, issuer public origin and the deployment public key. Inspect discovery from the deployment network. |
| Connection setup was interrupted | Use **Retry setup** when available. Start a fresh owner handoff if the one time code expired before Access saved it. Retain older encryption keys during rotation. |
| Restored organisation remains unavailable | Check outstanding restore timestamps, upstream purge receipts and key IDs before bringing it back into service. [Recovery checks](backup-restore.md#track-verification-and-recover-a-connection) |
