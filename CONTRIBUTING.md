# Contributing to Sotto Access

Install the [local build prerequisites](README.md#run-locally) and run `./mvnw verify` before opening a pull request. On Windows, use `.\mvnw.cmd verify`. CI uses the same build.

When you push another commit to an open pull request, CI cancels the previous run for that PR. Use the checks on the latest commit to verify your changes.

Which command runs a test depends on its file name:

| Test files | Command | Needs |
| --- | --- | --- |
| `src/test/java/**/*Test.java`, for example `CatalogueViewTest.java` | `./mvnw test` (Surefire) | Java only |
| `src/test/java/**/*PostgresIT.java`, for example `requests/AccessRequestsPostgresIT.java` | `./mvnw verify` (Failsafe) | Docker |
| `src/test/js/*.test.mjs`, for example `request-reason.test.mjs` | `node --test src/test/js/*.test.mjs` | Node.js 22 or later |
| `src/protocol-test/java/**/protocolgate/*IT.java`, for example `ApplicationSignInIT.java` | `scripts/run-protocol-gate [--mode] /path/to/pinned/sotto /path/to/caddy`, one test class per mode (both `Sotto*IT` classes with no mode) | a pinned Sotto checkout, Caddy and Docker; see [Run the protocol gate](docs/protocol-gate.md) |

`./mvnw verify` runs the unit tests first, then the Failsafe integration tests against disposable PostgreSQL 16.16 using Testcontainers 2.0.5. The test output and `target/failsafe-reports` identify the database tests. `./mvnw test` does not run them, and neither Maven command runs the Node.js tests, which CI runs as a separate step. The protocol gate tests live in their own source folder, so neither Maven command compiles them unless the `protocol-gate` profile is on. With no mode, the script runs every protocol-gate `Sotto*IT` class: `SottoSignInIT` and `SottoDeploymentIT`. Each mode runs one test class: for example, `--application` runs `ApplicationSignInIT` and `--catalogue` runs `EnvironmentCatalogueIT`. [Run the protocol gate](docs/protocol-gate.md) lists the modes. `--workflow` runs `WorkflowReadIT` against Sotto at the revision in `contracts/workflow/sotto-revision`; [Workflow API](docs/workflow-api.md) gives its checkout and command.

CI compiles every protocol gate test in the main job with `./mvnw -Pprotocol-gate test-compile`, but the Cloud protocol gate job runs only the `--cloud`, `--cloud-image`, `--cloud-restore` and `--workflow` modes. Run any other mode your change affects yourself, for example `--catalogue` for a catalogue change.

To see which tests cover the code you changed, list the files that match each pattern, for example `find src/test -name '*PostgresIT.java'` for the database tests. A change to access requests is covered by `AccessRequestsPostgresIT` under `./mvnw verify` and, for the request form's reason and link feedback, by `request-reason.test.mjs` and `request-link.test.mjs` under `node --test`.

Add ordered SQL migrations under `src/main/resources/db/migration`. Keep applied migrations immutable so Flyway can validate them at startup.

Sotto Access owns requests and review history. Sotto is the authority for identities, organisation roles, and grants. Keep integration changes compatible with the Sotto interface they consume, and use fixture identities and keys in tests.
