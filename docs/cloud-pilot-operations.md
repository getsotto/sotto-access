# Operate the managed Access pilot

Run the same qualified Access image used for self hosting, pinned by digest. Use a Cloud-only host, PostgreSQL volume, TLS edge network and backup bucket. Register one pilot deployment keypair and client ID with Sotto. Store the database passwords, deployment PEMs and credential keyring in the deployment secret store. Materialise the key files on the Access host with the permissions in the installation guide. Keep the previous key IDs in custody while a retained dump may still reference them. [Installation and key permissions](self-hosting.md)

## Stage and pause the service

From the Access checkout, load the base Compose settings from the deployment secret runner and use both manifests. The distinct project name isolates the private PostgreSQL network and volume. The overlay fixes the access database name, opts the service into Cloud policy and fixes terminal history retention at 90 days. Access refuses to start in Cloud mode with another retention period. Both connected and disconnected organisations expire terminal history. A restored organisation expires its backlog before becoming available.

```bash
cloud=(docker compose -f deploy/compose.yaml -f deploy/cloud.compose.yaml)
"${cloud[@]}" up -d postgres
```

Attach a TLS proxy to the dedicated `sotto-access-cloud-edge` network. Start the application for rehearsal with `"${cloud[@]}" --profile pilot up -d` and verify health on the private edge. Start Sotto with an empty Cloud Access admission list. Admit only the disposable rehearsal organisations when running the paired tests. Production admission is a separate rollout decision.

To pause member access, empty the Sotto admission list and recreate the Sotto service with the pilot flag and issuer registration retained. Owners can still disconnect, and signed deletion and restore checks remain available. Verify the Cloud entry and direct Access views are denied. For an Access outage or database cutover, also stop Access with `"${cloud[@]}" --profile pilot stop access`. Restart Access against the verified database, check the edge and restore guard, then reapply only the approved admission list. [Sotto issuer operations](https://github.com/getsotto/sotto/blob/main/deploy/ACCESS-ISSUER.md#cloud-pilot-eligibility)

## Keep backups within the recovery window

Use a new private Google Cloud Storage bucket dedicated to Access PostgreSQL dumps. Grant the backup runner object creation and the recovery runner object read access. Give expiry inspection and deletion to the bucket operator. Keep soft delete, versioning, retention locks and default holds disabled so they cannot extend the window. Keep these dumps out of general host or database snapshots.

```bash
gcloud storage buckets update "$bucket" --lifecycle-file=deploy/cloud-backup-lifecycle.json \
  --clear-soft-delete --no-versioning --no-default-event-based-hold \
  --uniform-bucket-level-access --public-access-prevention
scripts/check-cloud-access-backup-bucket "$bucket"
```

Run the read-only check before the first upload and during daily inventory review. It compares effective bucket settings with the checked-in lifecycle rule and counts live and noncurrent generations. The report also counts recognised generations due for removal within 24 hours, aged at least 28 days and younger than 29 days. The upcoming and overdue counts both use the earlier of the dump start and upload times. The check fails on objects aged 29 days or more, holds and incomplete or unexpected entries. The lifecycle rule makes objects eligible for deletion at 28 days after upload. Remove remaining generations by 29 days from dump creation where the provider allows it and escalate overdue copies or failed deletions on the same day. Record the aggregate result and keep object names in the private inventory. The restore command independently rejects dumps aged 30 days or more. [Cloud Storage lifecycle](https://cloud.google.com/storage/docs/lifecycle) · [Soft delete](https://cloud.google.com/storage/docs/soft-delete)

For a bucket with soft delete still enabled, inspect the previous copies before clearing the policy with `gcloud storage objects list "${bucket}/**" --soft-deleted --exhaustive`. Existing copies retain their original hard delete dates after disabling the policy. Cloud Storage requires an active policy for this listing. Use a fresh dedicated bucket for the pilot and verify its disabled policy before any archive is written. [Cloud Storage object listing](https://cloud.google.com/storage/docs/json_api/v1/objects/list) · [Changes to soft delete retention](https://cloud.google.com/storage/docs/use-soft-delete#edit_a_buckets_soft_delete_retention_duration)

Run the backup under the deployment secret runner using a private scratch directory on encrypted storage. The object name records the start of the dump in UTC. Upload each successfully generated dump with a create-only generation precondition.

```bash
(
  set -euo pipefail
  umask 077
  scratch=$(mktemp -d)
  trap 'rm -rf -- "$scratch"' EXIT
  stamp=$(date -u '+%Y%m%dT%H%M%SZ')
  "${cloud[@]}" exec -T postgres pg_dump -U sotto_access -d sotto_access -Fc -n access > "$scratch/access.dump"
  "${cloud[@]}" exec -T postgres pg_restore --list < "$scratch/access.dump" > /dev/null
  gcloud storage cp --if-generation-match=0 "$scratch/access.dump" "$bucket/access/$stamp.dump"
)
```

Check for a fresh successful upload and record its generation privately. Investigate a missed backup before replacing the current recovery copy. Back up the keyring and deployment keypair separately from the Access database.

## Restore and verify organisations

Pause member access and stop all Access instances before changing the database. Establish a current authoritative Sotto recovery point and create an empty isolated Access database with the restricted role using the guarded restore procedure. Connect to it with a private PostgreSQL client session. [Guarded restore procedure](backup-restore.md)

```bash
PGUSER=sotto_access PGDATABASE=recovered \
  scripts/restore-cloud-access-backup "$bucket/access/$stamp.dump"
```

The command checks the dump age and confirms that the recovery database has an empty Access schema before contacting Cloud Storage. It then checks the upload age and downloads the exact generation that it inspected. The import checks the schema again inside the same transactional restore guard used by the self hosted restore. The scratch copy is removed when the command exits. Use the same Sotto registration, mount the corresponding protected keys and start Access against the recovery database. On a replacement Compose project, restore into its dedicated `sotto_access` database. Verify prior purge receipts, guard counts and the connected and disconnected cases independently. An unavailable Sotto lookup leaves its organisation guarded. Keep the edge closed to normal traffic, including direct Access URLs, until the applicable reviewer group recovery checks are complete. Restore admission only for organisations that have passed both sets of checks. [Reviewer group recovery](backup-restore.md#reviewer-group-recovery) [Recovery and connection rotation](backup-restore.md#track-verification-and-recover-a-connection)

For keyring rotation, introduce a new current key while keeping the existing keys available. Rotate each surviving connection through Sotto and verify its member view. Retire a key after active and staged credentials have moved and its last eligible archive has expired. If an archived organisation credential decrypts but Sotto rejects it, have a current owner rotate the connection through Sotto after signed restore verification succeeds.

## Check the workload

Poll the private database and collect the worker warnings in the operator log sink.

```bash
"${cloud[@]}" exec -T postgres psql -X -q --csv -v ON_ERROR_STOP=1 \
  -U sotto_access -d sotto_access < scripts/cloud-pilot-status.sql
```

- Overdue grant checks measure queue lag. The last 24 hours of confirmations measure time from approval or submission to Access observing the grant. Check reconciliation warnings for failed lookups alongside these counts.
- Confirmed purges remaining counts organisations blocked locally and awaiting final row removal. If it persists or grows, check the deletion worker and PostgreSQL availability.
- Guarded organisations and due restore checks show outstanding verification. Investigate signed issuer lookup failures and confirm the Sotto recovery point before resuming the affected organisation.

The SQL reports counts and durations. Keep the per-organisation restore query and confirmation record in the restricted recovery session. Record test evidence with the Sotto revision, Access digest, archive generation and guard counts. [Pilot qualification and release decision](cloud-pilot-qualification.md)
