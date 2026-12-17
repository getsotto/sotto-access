# Workflow client qualification

The v1 workflow API qualifies the Sotto CLI and Access together. Use the existing
[published browser pairing](workflow-release-qualification.md#supported-pairing)
as the release baseline.

| Candidate | Source revision | Qualification |
| --- | --- | --- |
| Sotto issuer and CLI | `3579a8687cf7625d5d85101f064ecff1845ce452` | Packaged workflow rehearsal passed |
| Sotto Access workflow API | `acc1542c84950f747f0f1bc54f33a438a9b2f2fd` | Packaged workflow rehearsal passed |
| VS Code extension | [VS Code PR #10](https://github.com/getsotto/sotto-vscode/pull/10) | Paired terminal and browser rehearsal pending |

The CLI uses `workflow:read` for catalogue and history queries. Interactive
submission, withdrawal, approval and decline require separate `workflow:act`
consent. Approval leaves the environment key grant to a Sotto key holder.

## Packaged rehearsal

The 15 December 2026 run used the Access application JAR in a local arm64
container, an arm64 Linux CLI and the Sotto issuer built with mock sign-in for
the disposable environment. PostgreSQL and HTTPS endpoints stayed on loopback.
These identifiers describe rehearsal artefacts.

| Artefact | SHA-256 |
| --- | --- |
| Access container image ID | `30ab6c01415f228854c8697287f3b5bb7673902eda5501b56910a0db1b513e30` |
| Access JAR in the container | `91e66f5ad3b07fea128dae639e95f604cb47ebf69bc1de6297ee31f2ede04e3e` |
| Linux arm64 Sotto CLI | `e6a7852b2e455f352b15dffc766308e44b88a78a888032913120e7d0cce97d7a` |
| Sotto mock-sign-in issuer | `dff4474b1cc0d946fa04440f739ab5dd12c2c2200ba06573f68d2efec6caf837` |

- The real CLI submitted a request after terminal confirmation and separate
  browser read and action consents.
- Chrome approved that request. The requester still had no Sotto grant at this point.
- The owner used the normal Sotto grant endpoint. The requester appeared in the
  holder list and retrieved the fixture envelope.
- The same request moved from Pending through Approved to Fulfilled. CLI status
  agreed with the browser, which retained the reason, actors and timestamps.
- Maven Failsafe reported one passing packaged workflow test. Teardown confirmed
  that the rehearsal containers and labelled network were removed.

## Remaining release qualification

Run the previous CLI against the candidate and qualify disabled capabilities,
issuer unavailability, interrupted responses and restored history on the packaged
pair. Publish immutable distribution digests after release qualification. The
optional VS Code adapter has a separate paired rehearsal.

Workflow v1 schema SHA-256 at the Access revision above: `d998fa5ad1d3d6120cf1ea53ab50005181647f9184f9febfe481b961dd525724`.
