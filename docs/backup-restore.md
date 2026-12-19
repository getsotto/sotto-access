# Restore an Access backup

Use a fresh PostgreSQL 16 recovery database and an Access build with migration 9 or later. The supported self hosted backup window is **30 days from archive creation**. Set expiry in your backup store and retain the corresponding Sotto recovery evidence and keys for that window. Sotto keeps completed purge receipts and prior links without automatic expiry. The archive can contain private reasons and labels for organisations deleted since it was taken. [Sotto backup horizon](https://github.com/getsotto/sotto/blob/50a45a74c138933aaa862f5265ac21b8b4e1efeb/deploy/ACCESS-ISSUER.md#check-connection-and-purge-status)

## Take the backup

Run the PostgreSQL client as the Access database role. Supply connection settings through your usual secret runner. Give each dump a new path in encrypted backup storage and record its creation time and checksum.

```sh
umask 077
pg_dump -U sotto_access -d sotto_access -Fc -n access -f "$archive"
```

Back up the credential encryption keyring separately, including the key IDs and values used for active credentials and staged attempts. Keep the registered P-256 deployment private key and its matching public PEM in your deployment secret store. Record the issuer, client ID, callback URLs and current history retention setting. The database holds encrypted organisation credentials. The keyring opens them and the deployment key signs status lookups. [Access configuration](../README.md#enable-organisation-connections)

## Confirm the Sotto recovery point

Use a current authoritative Sotto issuer. If Sotto also needs recovery, complete its isolated restore first. Confirm its recovery point includes migration 79 and the latest acknowledged connection changes for surviving organisations. Replay the newest cumulative tombstone journal covering completed purges since the dump. If replay finds a live copy of a purged organisation, keep services offline and recover Sotto through that purge. Record the successful replay before starting Access. [Sotto deletion restore procedure](https://github.com/getsotto/sotto/blob/50a45a74c138933aaa862f5265ac21b8b4e1efeb/deploy/ORGANISATION-DELETION-RUNBOOK.md#isolated-restore-rehearsal)

## Import with the restore guard

1. Stop every Access instance and worker before cutover. Verify the archive checksum and age. Keep the old database isolated.
2. On the recovery PostgreSQL server, create a fresh database with an **empty** `access` schema owned by the restricted Access role. On a new cluster the normal provisioning script creates both. If the role already exists, an administrator can use the following commands. [Database provisioning](database.md)

   ```sh
   createdb -U postgres -T template0 recovered
   psql -X -v ON_ERROR_STOP=1 -U postgres -d recovered <<'SQL'
   REVOKE ALL ON DATABASE recovered FROM PUBLIC;
   GRANT CONNECT ON DATABASE recovered TO sotto_access;
   REVOKE ALL ON SCHEMA public FROM PUBLIC;
   CREATE SCHEMA access AUTHORIZATION sotto_access;
   SQL
   ```

3. Run the guarded import as the schema owner. Choose the database name created above. On a freshly provisioned cluster its default name is `sotto_access`.

   ```sh
   PGUSER=sotto_access PGDATABASE=recovered scripts/restore-access-backup "$archive"
   ```

   The script checks that the `access` schema exists and is empty before applying the archive. It imports the schema contents and marks every restored organisation in the same transaction. The archive must include the organisation table introduced in migration 2. An archive or SQL error rolls back the import. Keep Access offline on error and retry from a verified archive. An ordinary `pg_restore` by itself omits this step. Before starting Access the first count below must be zero.

   ```sql
   SELECT count(*) FILTER (WHERE restore_check_at IS NULL) AS available,
          count(*) AS restored
   FROM access.organisation_connections;
   ```

4. Mount the matching keyring and deployment keypair. Use the same registered issuer, client ID and callbacks, enable organisation connections and apply the current history retention setting. Point `SPRING_DATASOURCE_URL` at the recovery database and start the new Access build. Normal Flyway startup preserves the guard on older organisation archives. Keep older builds pointed away from this database.

### Temporary access decision recovery

Prefer recovery with a build that supports the current Access schema. Before returning
to an older build or restoring a pre-upgrade dump, pause the affected workflow and preserve
a post-upgrade Access archive within the existing backup controls. The archive preserves
the requested end, the reviewed end and the tracked grant generation. An older image
cannot represent those decisions.

Reconcile affected requests from the preserved Access archive against current grants
with an authorised Sotto key holder. Check the generation, recorded deadline,
and confirmed removal before resuming the workflow. Preserve the review event even
when a surviving grant differs from the approved terms. Re-establish the reviewed
decision before resuming if the archive lacks it. Use the existing guarded restore
checks and history retention rules for the recovered service.

### Environment review policy recovery

Stop all Access writers before migrating to a build that supports environment review
policies. Resume writes with the new build only after migration 19 succeeds. Keep
older Access instances off the upgraded database so requests created under a custom
policy always record its version.

Before rolling back a deployment with custom policies, pause policy edits and
all writes to affected requests and renewals. Then take a post-upgrade Access
archive and keep those writes paused through rollback. Restore that archive with
a compatible build to recover both the policy history and its request references.
A pre-upgrade archive predates those records.

### Reviewer group recovery

Keep normal traffic blocked at the edge, including direct Access URLs, from
before recovery startup until the checks below pass. Start only a build that
supports the restored schema. Allow private access for recovery operators and
the current owners who need to verify or repair the configuration.

Signed restore verification checks Sotto's connection and deletion status.
It can release a surviving organisation while its Access roster still reflects
the backup date. A removed reviewer who is still a Sotto owner or administrator
could then regain access to grouped requests and renewals.

Before enabling serving, have a current owner verify every recovered group
roster and policy binding against current authorised records, including groups
referenced by already-submitted requests and renewals. Apply any membership
changes since the backup in **Reviewer groups**, editing the existing groups so
work pinned to their policy versions uses the corrected rosters. For a backup
that predates group routing or lacks later policy versions, account for the lost
routing before resuming the affected workflow. Editing the current policy only
affects new work. Keep the affected organisation offline if you cannot establish
the intended routing or roster. Record the owner's confirmation privately before
reopening access.

## Track verification and recover a connection

The worker checks up to 16 due organisations per scan using signed Sotto status. Each claim records a retry time before the network call. An unavailable issuer, a missing prior link or a pending deletion leaves the organisation blocked. The next attempt becomes due after one minute. Restarting Access preserves both completed work and outstanding checks.

```sql
SELECT issuer, org_id, restore_check_at AS next_attempt, purge_confirmed
FROM access.organisation_connections
WHERE restore_check_at IS NOT NULL
ORDER BY restore_check_at, org_id;
```

A completed purge removes the organisation and its dependent records. A verified survivor passes the application restore guard once Access has expired its entire backlog of terminal history. Before reopening normal traffic, complete any applicable [reviewer group recovery checks](#reviewer-group-recovery). A disconnected survivor also loses the archived active credential. Unverified organisations remain outside member views, setup recovery, request checks and ordinary expiry while other organisations can resume. A successful health probe alone says nothing about an individual organisation's verification.

If a confirmed survivor cannot read metadata, check the mounted keyring and current registration. A credential rotated after the archive was taken can decrypt successfully and still be refused by Sotto. A current owner can **rotate** the connection in Sotto’s organisation team panel, follow the new setup link and choose **Complete setup** in Access. For a disconnected organisation the owner starts a new connection there. Open **View connection** as a current member to verify recovery. For a missing prior link, check the original deployment registration and the Sotto recovery point. Leave the organisation guarded until signed status succeeds. [Sotto connection management](https://github.com/getsotto/sotto/blob/50a45a74c138933aaa862f5265ac21b8b4e1efeb/deploy/ACCESS-ISSUER.md#manage-an-organisation-connection)

Record the backup age, journal replay, guard counts, outstanding organisations and the result of a member check in your private recovery record. The automated rehearsal runs this import against disposable PostgreSQL and Sotto instances. [Run the restore rehearsal](protocol-gate.md#backup-restore)
