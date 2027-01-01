# phopencode phases

Tasks are listed by `P<phase>.<number>` ID. API details: `docs/opencode-api-notes.md`.

## Decisions to make first

| No | Decision | Impact | Recommendation |
|---|---|---|---|
| D1 | Target API: opencode V2 | Decided. This machine was upgraded to 2.2.5; the GLM 5.3 security check runs through Claude Code | - |
| D2 | Install a JDK on the Pi? (requires `sudo`) | P0.2. If refused, all Kotlin tests are left to CI | Yes |
| D3 | GitHub repository and `gh auth login` | CI and checkpoints. `gh` is not logged in at the moment | You create the repository and you do the push |
| D4 | `applicationId`: `io.github.thewisekd.phopencode` | Decided. Does not change after the first release | - |
| D5 | ntfy server | Notifications. The user's phone needs the ntfy app | `ntfy.sh`, changeable in settings |
| D6 | Is sora-editor's LGPL-2.1 acceptable? | File viewer. The app stays MIT, a notice is added | Yes |
| D7 | Real LLM call in P1.7 | Spends a small amount of tokens. Not needed if `OPENCODE_SIMULATE` works | Try simulation first |
| D8 | Signing key | P12.5. The user generates the key and adds it to GitHub Secrets personally. If it is lost, updates cannot be signed | Keep a backup outside the repository |
| D9 | Live preview transport: (a) the WebView's requests are intercepted and sent through the tunnel, or (b) a temporary bridge on the phone's `127.0.0.1` guarded by a per-session secret | Decided: (b). P13. (a) keeps "the phone opens no local port" but has no WebSocket hot reload and no request bodies; (b) has hot reload and request bodies but is a documented exception to that rule. Comparison and rationale: `docs/dev-setup/preview-transport.md` | (b), chosen 2026-11-12 (P13.1) |
| D10 | Optional `knockd` port knocking: allow ephemeral `DatagramSocket` (for UDP knocks) and short-lived TCP connect probes strictly in `core/ssh/…/knock/PortKnocker.kt` | P17. Narrow, audited exception to `audit_release.py`'s no-datagram-socket rule; knocks go only to the profile's single resolved SSH host IP; knock sequences are stored encrypted in `SecretStore` and never replace SSH key authentication | Approved for P17 |

## Tags

| Test tag | Where | Command | Requirements |
|---|---|---|---|
| `PI` | Pi | `./gradlew :<module>:test` | JDK (P0.2) |
| `PY` | Pi | `python3 -m unittest` | No setup |
| `CI` | GitHub Actions | `testDebugUnitTest`, `assembleDebug`, `lint` | Push, then a manual start (user, P12.11) |
| `EMU` | GitHub Actions emulator | `connectedDebugAndroidTest` | Push, then a manual start (user, P12.11) |
| `PHONE` | Real phone | By hand | User |
| `LOCAL` | Pi | The command or file check in the acceptance test | No setup |

`[U]`: cannot finish without a user action or approval. `orchestrator` obtains the approval before starting the task.

`…` = the module's `src/main/kotlin/<pkg>/` root. `<pkg>` is set by D4.

## Local test constraint

- Logic lives in pure Kotlin/JVM modules, Compose screens in thin Android modules.
- Android-dependent modules are included in `settings.gradle.kts` only when an SDK is present. Without one, `./gradlew jvmCheck` tests all JVM modules.
- The Pi has an Android SDK at `/home/ace/android-sdk` (platform 37.0, build-tools 36.0.0). Android modules are included by passing `ANDROID_HOME=/home/ace/android-sdk` on the Gradle command; a project hook blocks writing `local.properties`.
- aapt2 is not official for arm64 Linux. It runs through an x86-64 emulation wrapper set in the user's `~/.gradle/gradle.properties` (`android.aapt2FromMavenOverride`), never in the project.
- The app compiles and the debug APKs build on the Pi, slowly (about 20 minutes under load).
- Robolectric runs on the Pi (aarch64) only at API 26; API 36 runs are CI-only. Instrumented (`EMU`) tests run only in CI.
- `CI` tasks cannot be built on the Pi. `coder` writes the test and the code and commits; verification happens at the checkpoint.
- A phase does not count as finished until its checkpoint is green. A fix is added as a task at the end of the phase with the next number.

## Checkpoints

CI runs only after the user pushes and starts it by hand (see the note below). Sequence:

1. `/phase <n>` finishes, the commits are local.
2. The user pushes, then starts `ci.yml` and `emulator.yml` by hand.
3. The CI result is read with `gh run list` / `gh run view --log-failed` (D3).
4. If red, a fix task is added and pushed again.

Since P12.11, CI runs no longer start on push, because GitHub Actions costs money; every workflow has only `workflow_dispatch`. For now, after pushing, the user starts `ci.yml` and `emulator.yml` by hand from the Actions page (Run workflow, choose the pushed branch) or with `gh workflow run <file> --ref <branch>`, and only then reads the result with `gh run list`. A release is started the same way on its `v*` tag (`docs/dev-setup/release.md`).

`CP<n>` lines say at the end of which phase a push is needed. P2 and P3 are mostly verified on the Pi; they can be merged without CI.

## Module map

This list is created in one go in P0.4; P13.2 adds the `preview` feature. 34 modules in total.

| Path | Type | Contents |
|---|---|---|
| `core/model` | JVM | Domain types |
| `core/api` | JVM | API interfaces, event types, error types |
| `core/api-http` | JVM | OkHttp implementation |
| `core/session` | JVM | Event reducer and resync |
| `core/ssh` | JVM | SSH, exec, SFTP, tunnel, `ShellQuote` |
| `core/remote` | JVM | Server discovery/startup, connection manager, service installation |
| `core/files` | JVM | File service |
| `core/git` | JVM | Git commands and parsers |
| `core/storage-api` | JVM | Storage interfaces |
| `core/navigation` | JVM | Routes |
| `core/testing` | JVM | Fakes and recorded samples |
| `core/storage` | Android | Keystore + Tink + DataStore |
| `core/ui` | Android | Theme and shared components |
| `core/markdown` | Android | Markdown and code block |
| `core/codeview` | Android | sora-editor wrapper |
| `feature/<f>/logic` | JVM | State and presenters |
| `feature/<f>/ui` | Android | Compose screens |
| `app` | Android | Entry point, NavHost, Koin startup |

`<f>`: `connect`, `sessions`, `chat`, `catalog`, `files`, `git`, `notify`, `settings`, `preview`. In addition, `helper/` is a Python service, outside Gradle.

## Parallel work rules

`/phase` runs a phase's groups in order and the tasks within a group in parallel. Each parallel task is in its own worktree; commits are cherry-picked one at a time.

- A group has at most 6 tasks; at most 4 of them run Gradle. The Pi has 4 cores and 7.6 GB RAM. This limit is an estimate and can be changed once measured.
- Only one `/phase` runs at a time: cherry-pick uses the main checkout.
- A task writes only to the files under "Owned paths". If it needs another file, it stops and reports.
- The contract task comes first, on its own. Later tasks rely on that contract and do not touch it.

### Frequently conflicting files

| File | Owner | Rule |
|---|---|---|
| `settings.gradle.kts` | P0.4 | All modules are written up front. A module needed later becomes a task of its own |
| `gradle/libs.versions.toml` | P0.4 | All planned libraries go in up front. A new dependency is a task of its own and runs alone in its group |
| `gradle.properties`, `build-logic/` | P0.4 | Tasks do not touch these. Module-specific settings go in the module's own `build.gradle.kts` |
| Routes | P1.5 | All routes are defined up front |
| NavHost | P1.10 | `app` calls each feature's `<f>Graph()` function. A new screen is added only to that feature's graph |
| `<F>Graph.kt`, `<F>Module.kt` | The feature's contract task | All screens and presenters are wired up front as stubs. Later tasks fill in the stub file |
| `strings.xml` | No single file | Each screen keeps a `strings_<f>_<screen>.xml` file under `values/` and `values-tr/`. Key prefix `<f>_<screen>_` |
| `AndroidManifest.xml` | Per module | The `app` manifest does not change after P1.10. Permissions and services go in the feature's own manifest |
| R8 rules | P3.10, P12.4 | Only `app/proguard-rules.pro`, in these two tasks |
| `README.md`, `README.tr.md`, `CLAUDE.md` | P0.1, P0.4, P9.29, P12.6, P13.19, P14.2, P16.15, P17.5, P18.9 | No other task touches them |

### What a contract task produces

- The `<Screen>State`, `<Screen>Intent`, `<Screen>Presenter` interface, stub implementation.
- For each screen, an empty Composable file and an empty `strings_<f>_<screen>.xml` pair.
- `<F>Graph.kt` and `<F>Module.kt` wiring.
- The presenter constructor is fixed here. A later task cannot change the constructor.
- Each screen stub keeps, on its root element, the `placeholder:<route>` test tag of the placeholder it replaces (`Modifier.testTag("placeholder:$route")`, the format of `placeholderTag(route)` in `app/src/test/…/navigation/AllRoutes.kt`). The real screen keeps it too. `app`'s navigation tests then keep passing without any task touching `app`.

After the contract, the `logic` and `ui` tasks can run at the same time: `ui` only draws `State` and emits `Intent`.

## Technology choices

Versions were verified on 2026-10-31 against Maven Central, Google Maven and GitHub. Their compatibility with each other is tried in P0.4.

| Need | Choice | Version | Note |
|---|---|---|---|
| Build | Gradle / AGP / Kotlin | 9.8.2 / 9.5.0 / 2.4.21 | Version catalog |
| UI | Compose BOM | 2026.09.00 | Material 3 |
| Navigation | navigation-compose | 2.10.2 | Type-safe routes |
| DI | Koin | 4.2.2 | No code generation |
| SSH, SFTP, tunnel | sshj | 0.41.2 | Apache-2.0, 2026-10 release; includes `newDirectConnection`, SFTP, ed25519 |
| Test SSH server | Apache MINA sshd | 2.20.1 | Test only |
| HTTP, SSE | OkHttp, okhttp-sse | 5.5.1 | Test: mockwebserver3 |
| JSON | kotlinx.serialization | 1.12.0 | `ignoreUnknownKeys = true` |
| Concurrency | kotlinx.coroutines, Turbine | 1.11.0, 1.2.1 | |
| Encrypted storage | Tink, DataStore | 1.24.0, 1.3.0 | Key in Android Keystore |
| Markdown | multiplatform-markdown-renderer `-m3`, `-code` | 0.46.0 | Apache-2.0, 2026-10 release; code block highlighting with Highlights |
| File viewing/editing | sora-editor `editor`, `language-textmate` | 0.24.7 | Group `io.github.rosemoe`. LGPL-2.1 (D6) |
| Images | Coil | 3.6.3 | |
| Android tests | Robolectric | 4.17 | |
| CI actions | checkout, setup-java, gradle/actions, setup-android, android-emulator-runner, action-gh-release | v7, v6, v6, v4, v2.38, v3 | Pinned to SHA |

Reason for choosing sshj: the `DirectConnection` and SFTP APIs were verified in the source code. It has not yet been proven to work on Android; P3.10 does that. If it fails, the fallback is the maintained JSch fork (2.28.8). Since the interface is under `core/ssh/…/api/`, only the implementation changes.

Security decisions:

- The tunnel opens no local port. OkHttp is given a `SocketFactory` that works over sshj `DirectConnection`; other apps on the phone cannot reach the port.
- One documented exception (D9, P13.1): the live preview's HTTP bridge. While the preview screen is open it listens on `127.0.0.1` only, on a random port, and every connection must present a random per-session secret of at least 128 bits (held in an `HttpOnly`, `SameSite=Strict` cookie, compared in constant time, never logged) or gets 403 before any byte reaches the tunnel. The opencode API, its event stream, commands and SFTP still open no local port. The release audit (P13.17) allows a `ServerSocket` only in the bridge file and only on the loopback address.
- The password is never written on the command line; it is passed via stdin.
- The host key is approved on first connection; if it changes, the connection stops.
- Test keys are generated during tests and never enter the repository.

## Notification service language

Choice: **Python 3, standard library only**, single-file `zipapp` (`notifyd.pyz`).

| Option | Installation | Testing on the Pi | Decision |
|---|---|---|---|
| Python 3 stdlib | A single file uploaded over SFTP; no dependencies, no build | Works today (`PY`) | Chosen |
| Go static binary | No Python needed, but requires a binary per architecture and release distribution | Requires installing Go | Rejected |
| Shell + curl | SSE parsing and reconnecting are fragile | Easy | Rejected |
| Node/Bun | Most servers have no runtime | Not on this machine | Rejected |

Rationale: zero cost, public and readable source code, no build on the server. Most Linux servers ship with `python3`. If it is missing, the app says so and stops the installation. Minimum version 3.9. Since the service carries no Android dependency, all of it is tested on the Pi.

Notification flow: the service sees the event and sends fixed text to `ntfy.sh/<random-topic>`. The user subscribes to the topic in the ntfy app (`ntfy://ntfy.sh/<topic>`). Tapping opens the app through `phopencode://pending`. The text contains no titles, code, paths or AI output. The `ntfy.sh` daily limit could not be verified from the official docs; the service applies throttling.

## Phases

### P0: Repository and tooling foundation

**G1 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P0.1 | Repository skeleton, MIT license, README | - | `LICENSE`, `README.md`, `SECURITY.md`, `.editorconfig`, `.gitattributes` | License is MIT with correct year/owner; README contains a TR+EN summary; `SECURITY.md` states how to report vulnerabilities | `LOCAL` |
| P0.2 | JDK installation `[U]` (D2) | - | `docs/dev-setup/jdk.md` | `java -version` is 21; install command is in the doc (`sudo apt install openjdk-21-jdk-headless`) | `LOCAL` |
| P0.3 | Move to opencode V2 `[U]` (D1) | - | `docs/dev-setup/opencode.md` | `opencode --version` is at least 2.2; `/api/info` responds; the GLM session and `.claude/scripts/run-security.sh` keep working; rollback step is in the doc | `LOCAL` |

**G2**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P0.4 | Gradle root and 32 modules | P0.2 | `gradlew*`, `gradle/`, `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `build-logic/`, `build.gradle.kts` files of all JVM modules, `CLAUDE.md` (build section only) | Wrapper SHA-256 verified; `./gradlew jvmCheck` passes without an SDK; Android modules are skipped; catalog contains all planned libraries; a JVM module cannot take an Android dependency | `PI` |

**G3 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P0.5 | Android module skeletons and empty `app` | P0.4 | `app/`, `core/{storage,ui,markdown,codeview}/`, `feature/*/ui/` | `assembleDebug` produces output; `minSdk` 26; the app opens with an empty screen | `CI` |
| P0.6 | CI workflow | P0.4 | `.github/workflows/ci.yml` | Jobs: `jvm`, `helper`, `android`, `checks`; actions pinned to SHA; permissions `contents: read`; YAML parsing test passes | `PY` |
| P0.7 | Repository check scripts | P0.1 | `scripts/check_strings.py`, `scripts/check_boundaries.py`, `scripts/tests/` | TR/EN key parity; hard-coded text inside Composables; `android.*` imports in JVM modules; secret patterns; each is tested with a faulty sample | `PY` |

`CP0`: the user creates the repository and pushes, CI goes green.

### P1: Contracts

**G1**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P1.1 | Domain models | P0.4 | `core/model/` | Session, Message, AssistantBlock (Text, Reasoning, Tool), TokenUsage, Form, FormField, PermissionRequest, Skill, Command, Agent, Model, VcsFile, FileEntry, ServerProfile; token summing and cost tests | `PI` |

**G2 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P1.2 | API interfaces | P1.1 | `core/api/` | `SessionApi`, `MessageApi`, `InteractionApi`, `CatalogApi`, `VcsApi`, `FsApi`, `EventApi` in separate files; `OpencodeClient` aggregator; `ServerEvent` sealed; `ApiError`; no HTTP types in the interfaces | `PI` |
| P1.3 | SSH interfaces and `ShellQuote` | P1.1 | `core/ssh/…/api/`, `core/ssh/…/quote/` | `SshConnector`, `RemoteExec`, `SftpClient`, `HostKeyVerifier`; `ShellQuote` gives correct results with real `sh` for spaces, quotes, `$()`, newlines and a leading `-` | `PI` |
| P1.4 | Storage interfaces | P1.1 | `core/storage-api/` | `SecretStore`, `ProfileRepository`, `KnownHostsStore`, `SettingsRepository`; `toString` output of secret values is masked | `PI` |
| P1.5 | Routes and deep link | P0.4 | `core/navigation/` | All screen routes are `@Serializable`; `phopencode://pending` constant; serialization tests | `PI` |
| P1.6 | Theme | P0.5 | `core/ui/…/theme/`, `core/ui/src/main/res/values*/` | Light/dark theme; color, typography and spacing tokens; screen test opens in both themes | `CI` |
| P1.7 | Real API samples `[U]` (D1, D7) | P0.3 | `scripts/capture_fixtures.py`, `core/testing/src/main/resources/fixtures/`, `docs/api/` | Spec and text, reasoning, tool, subagent, form and permission flows are recorded; paths and IDs are masked; secret scan passes; "Unverified items" in the notes are updated | `PY` |

**G2b**

Runs before G3 by user decision, because the fakes in P1.8 build on these contracts.

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P1.11 | Align contracts with the recorded API | P1.1, P1.2, P1.7 | `core/model/`, `core/api/`, `docs/PHASES.md` (this group and P1.8's dependency only) | Every item in "Changes for the API modules" in `docs/api/README.md` is applied; no model or API type can hold server `settings`, `headers` or an API key; `jvmCheck` passes | `PI` |

**G3 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P1.8 | Fakes | P1.2, P1.3, P1.4, P1.11 | `core/testing/…/` | A fake for every interface; the event stream can be driven by hand; fakes pass the interface contract tests | `PI` |
| P1.9 | Shared components | P1.6 | `core/ui/…/component/`, `core/ui/src/main/res/values*/strings_ui_common.xml` | Scaffold, EmptyState, ErrorBanner, Loading, StatusChip, ConfirmDialog; screen tests in both languages | `CI` |

**G4**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P1.10 | App shell | P1.5, P1.9 | `app/`, `feature/*/ui/…/*Graph.kt`, `feature/*/ui/…/*Module.kt` | NavHost calls all feature graphs; every route opens a placeholder; Koin verification test passes; `locales_config.xml` TR+EN; system language is followed; `networkSecurityConfig` and `dataExtractionRules` in the manifest point to stub XML files | `CI` |

**G5 (fixes after CP1 push)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P1.12 | CI test diagnostics | P1.10 | `.github/workflows/ci.yml`, `docs/PHASES.md` (this row) | The android job runs every Gradle task with `--continue` and uploads test and lint reports even on failure | `CI` |
| P1.13 | Robolectric module access on JDK 21 | P1.12 | `build-logic/`, `docs/PHASES.md` (this row) | Android unit test JVMs get the module flags Robolectric needs on API 36; CI's android job is green | `CI` |
| P1.14 | Touch target checks use the minimum | P1.13 | `core/ui/src/test/…/component/`, `docs/PHASES.md` (this row) | Touch-target checks assert at least 48dp and still fail below it; CI's android job is green | `CI` |
| P1.15 | Placeholder-tag rule and local build notes | P1.10, P3.12 | `docs/PHASES.md` (contract-task rule, local test constraint, P12.2's owned paths, this row), `core/ssh/…/api/SftpClient.kt` (KDoc only) | Contract tasks keep the `placeholder:<route>` tag; the local build notes match the Pi; SftpClient's KDoc matches P3.12 | `LOCAL` |

`CP1`: push, CI green.

### P2: opencode HTTP client

All tested on the Pi. Endpoints: `docs/opencode-api-notes.md`.

**G1**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P2.1 | HTTP foundation | P1.2, P1.8 | `core/api-http/…/base/` | Basic auth; `location` encoding; error mapping (401, 404, 409, 5xx); unknown fields are ignored; the password never enters logs | `PI` |

**G2 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P2.2 | SSE stream | P2.1 | `core/api-http/…/event/stream/` | `: heartbeat` comment; exponential backoff on disconnect; a silent stream counts as disconnected; cancellation leaves no leak | `PI` |
| P2.3 | Event decoder | P2.1, P1.7 | `core/api-http/…/event/decode/` | All recorded events become `ServerEvent`; an unknown type raises no error; delta and ended are kept apart | `PI` |
| P2.4 | `SessionApi` | P2.1 | `core/api-http/…/session/` | Create, list (cursor), get, delete, update, stop, fork, compact; child session filter | `PI` |
| P2.5 | `MessageApi` | P2.1, P1.7 | `core/api-http/…/message/` | Prompt (`steer`, `queue`), message pagination, command, agent/model switching, turn diff, revert; recorded messages decode | `PI` |

**G3 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P2.6 | `InteractionApi` | P2.1, P1.7 | `core/api-http/…/interaction/` | List, answer and cancel forms; list and answer permissions; `q0` answer encoding is correct for `string` and `multiselect` | `PI` |
| P2.7 | `CatalogApi` | P2.1 | `core/api-http/…/catalog/` | Skill, command, agent, model, provider, MCP and plugin lists | `PI` |
| P2.8 | `VcsApi` and `FsApi` | P2.1 | `core/api-http/…/vcs/`, `core/api-http/…/fs/` | Status, diff modes, branches; file name search | `PI` |
| P2.9 | Event reducer | P1.8 | `core/session/…/reducer/` | Delta merging; reasoning and tool state; token summing; tolerant of out-of-order events; replaying a recorded stream gives the same result as the message list | `PI` |

**G4 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P2.10 | Resync | P2.9 | `core/session/…/sync/` | On reconnect, messages and pending items are fetched; state stays consistent after a missed event; a duplicate event has no effect | `PI` |
| P2.11 | Client assembly and version gate | P2.2, P2.3, P2.4, P2.5, P2.6, P2.7, P2.8 | `core/api-http/…/client/` | `/api/info` version is read; below 2.2 is rejected with a clear error; warning on a new major | `PI` |
| P2.12 | Untracked mode in `VcsDiffQuery` | P2.8 | `core/api/…/VcsApi.kt` (`VcsDiffQuery.untracked`), `core/testing/…/api/FakeCatalogAndFiles.kt` and vcs contract cases (where they use `untracked`), `core/api-http/…/vcs/` | `untracked` is a files/folders choice matching the server; the KDoc is correct; no value is refused locally | `PI` |
| P2.13 | Stable SSE silence test | P2.2 | `core/api-http/…/event/stream/`, `docs/PHASES.md` (this row) | The silence test passes reliably under load; it still fails if a silent connection's reader leaks | `PI` |
| P2.14 | Client socket factory | P2.11, P3.5 | `core/api-http/…/client/`, `core/remote/…/connection/OpencodeClientFactory.kt` and its test (default factory, after P3.9), `docs/PHASES.md` (this row) | The client can take a SocketFactory; every request and the event stream use it; the connection manager's default client goes through the session tunnel | `PI` |
| P2.15 | Inbox list on resync | P2.10, P2.5 | `core/api/…/MessageApi.kt` (inbox list), `core/api-http/…/message/`, `core/testing/…/api/FakeMessageApi.kt` and message contract cases, `core/testing/…/FakeApiTest.kt`, `core/testing/…/ContractTeethTest.kt`, `core/api-http/…/client/FullServer.kt` (inbox route), `core/api/…/ApiBoundaryTest.kt` (inbox operation), `core/session/…/sync/`, `docs/PHASES.md` (this row) | The inbox list is read from the server; resync restores queued prompts and drops ones delivered or cancelled while disconnected | `PI` |
| P2.16 | Unknown server version accepted with a warning | P2.11 | `core/api/…/OpencodeClient.kt` (`ServerInfo`), `core/api-http/…/client/ServerVersion.kt`, `core/api-http/…/client/HttpOpencodeClient.kt` (KDoc only) and the client tests' version cases, `core/testing/…/api/FakeOpencodeClient.kt`, its test and version contract cases, `docs/PHASES.md` (this row) | An unparseable version connects with `isVersionUnknown`; below 2.2 is still rejected; the new-major warning is unchanged | `PI` |
| P2.17 | Stable timing tests | P2.1, P3.1 | `core/api-http/src/test/…/base/CloseRaceTest.kt`, `core/testing/…/contract/SshContracts.kt` (verifier timing case), `core/ssh/src/test/…/connect/SshjConnectorTest.kt` (verifier timing cases), production fixes in `core/ssh/…/connect/` or `core/api-http/…/base/` if a real bug is found, `docs/PHASES.md` (this row) | Both tests pass reliably under load; each still fails if the bug it guards returns | `PI` |

### P3: SSH and server management

**G1**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P3.1 | SSH connection | P1.3 | `core/ssh/…/connect/` | Connects to an embedded MINA server with key and password; a wrong host key is rejected; timeout; keep-alive | `PI` |

**G2 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P3.2 | Remote command | P3.1 | `core/ssh/…/exec/` | stdout, stderr, exit code; stdin; timeout; cancellation ends the process | `PI` |
| P3.3 | SFTP read | P3.1 | `core/ssh/…/sftp/read/` | List, `stat`, symlinks, byte-exact reads, Turkish names and names with spaces | `PI` |
| P3.4 | SFTP write | P3.1 | `core/ssh/…/sftp/write/` | Atomic write via temp file + rename; streaming upload; delete; rename; folder creation; path traversal rejected | `PI` |
| P3.5 | Tunnel | P3.1 | `core/ssh/…/tunnel/` | `SocketFactory` opens `direct-tcpip`; no local port is listened on; OkHttp SSE flows through the tunnel; channels close on shutdown | `PI` |

**G2b (wiring)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P3.11 | SSH feature wiring | P3.2, P3.3, P3.4, P3.5 | `core/ssh/…/connect/SessionFeatures.kt`, `core/ssh/…/connect/SshjConnector.kt` (default features only), `core/ssh/…/sftp/` (main and test: the `SftpClient` composite, the shared `SftpRoot` path rules and the read/write edits that use them), `core/ssh/…/exec/SshjRemoteExec.kt` (real-time timeout) and its test, `core/ssh/…/tunnel/` (socket tracking from creation) and its test, `core/ssh/src/test/…/wiring/`, `core/remote/src/test/…/wiring/` (the core/testing contracts; core/ssh cannot depend on core/testing), `docs/PHASES.md` (this row) | The default SshjConnector offers exec, SFTP and tunnels; one SftpClient composes read and write over one channel; core/testing SSH and SFTP contracts pass against the real implementation | `PI` |
| P3.12 | SFTP read confinement | P3.11 | `core/ssh/…/sftp/read/` (main and test), `core/ssh/…/sftp/SftpRoot.kt`, `core/ssh/…/sftp/SshjSftpClient.kt` and their tests, `core/ssh/…/sftp/RealPaths.kt` (moved from `sftp/write/`, with only that move's edits in `sftp/write/`), `core/remote/src/test/…/wiring/` (contract adjustments only), `docs/PHASES.md` (this row) | Reads (list, stat, read) through a symlink leaving the root are refused; links inside the root work; no outside path appears in errors | `PI` |

**G3 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P3.6 | Key operations | P3.1 | `core/ssh/…/key/` | Generates ed25519; reads OpenSSH format and passphrase-protected keys; public key is exported; private key never enters logs | `PI` |
| P3.7 | Server discovery | P3.2 | `core/remote/…/detect/` | `~/.opencode/bin` outside `PATH` is found; version is read; a running server and its port are found; clear result if opencode is missing | `PI` |
| P3.8 | Server startup | P3.2 | `core/remote/…/start/` | The password is passed via stdin and does not appear in the process list; the URL is taken from the `listening on` line; state file is 0600; binds to 127.0.0.1 only | `PI` |

**G4**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P3.9 | Connection manager | P3.5, P3.7, P3.8, P2.10, P2.11 | `core/remote/…/connection/` | States: SSH, host approval, server, API, connected, reconnecting, error; reconnects after a drop; no resources remain after closing | `PI` |
| P3.13 | Server and event-stream drop handling | P3.9 | `core/remote/…/connection/`, `core/remote/…/detect/`, `core/remote/…/start/`, `core/remote/…/state/` (shared state-file parser), `docs/PHASES.md` (this row) | A server or event-stream drop reconnects like an SSH drop; a deliberate disconnect does not; one server.state parser serves discovery and startup | `PI` |

**G5**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P3.10 | SSH verification on Android | P3.9 | `app/…/security/`, `app/src/main/res/xml/network_security_config.xml`, `app/proguard-rules.pro`, `app/src/androidTest/`, `.github/workflows/emulator.yml`, `feature/connect/ui/src/main/AndroidManifest.xml` (INTERNET permission), `app/…/PhopencodeApplication.kt` (`BouncyCastle.install()` at start), `app/build.gradle.kts` (`androidTestImplementation` of `:core:ssh`, release R8 rules file, BouncyCastle OSGi manifest packaging exclude) | BouncyCastle provider replacement; ed25519 connection, SFTP and tunnel from the emulator to sshd on the runner; cleartext only to 127.0.0.1 | `EMU` |

**G6 (fixes after the CP3 push)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P3.14 | Emulator disk space | P3.10 | `.github/workflows/emulator.yml`, `docs/PHASES.md` (this row) | The emulator jobs free enough disk for the AVD and boot; `df -h` is logged before the build and before the emulator | `CI` |

`CP3`: push, emulator job green. At this point the plan closes its biggest technical risk.

### P4: Storage and connection screens

**G1 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P4.1 | Encrypted secret storage | P1.4, P1.10 | `core/storage/…/secret/` | Keystore + Tink; values are not plaintext on disk; unreadable once the installation is removed | `EMU` |
| P4.2 | Profile and settings repositories | P1.4, P1.10 | `core/storage/…/repo/` | DataStore; profiles, known hosts, settings; no password in the profile file | `CI` |
| P4.3 | `connect` contract | P3.9, P1.10, P4.16, P4.17, P4.18 | `feature/connect/logic/…/contract/`, `feature/connect/ui/…/ConnectGraph.kt`, `feature/connect/ui/…/ConnectModule.kt`, screen stubs | Contract outputs complete; stubs compile (`logic`) | `PI` |

**G1b (storage and connection gaps found by P4.3)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P4.17 | Key index and recent folders stores | P1.4, P4.2 | `core/storage-api/…/` (new key index and recent folders interfaces only), `core/testing/…/storage/FakeStorage.kt` and `core/testing/…/contract/StorageContracts.kt` (their fakes and contract cases), `core/testing/src/test/…` (fake and contract tests for them), `core/storage/…/repo/`, `docs/PHASES.md` (G1b rows, P4.3's dependencies) | Each key's name, type, fingerprint, public key and the `SecretRef` of its private key persist; no private key material is in the index; recent folders are kept per profile, newest first, bounded; the contract cases pass on the fake and the real store | `CI` |
| P4.18 | SFTP on the active connection | P3.12, P3.13 | `core/remote/…/connection/`, `docs/PHASES.md` (this row) | Opens a root-confined `SftpClient` over the connected SSH session; fails clearly when not connected; every client opened is closed on disconnect, reconnect and close | `PI` |
| P4.16 | App wiring for storage and connection | P4.1, P4.2, P4.17, P4.18 | `app/…/di/`, `app/build.gradle.kts`, `docs/PHASES.md` (this row) | Koin provides the secret store, profile, known hosts, settings, key index and recent folders stores, the SSH connector, `ServerResolver`, `OpencodeClientFactory`, `ConnectionManager` and an app scope; the Koin verification test and the app's navigation tests stay green | `CI` |

**G2 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P4.4 | Server list logic | P4.3 | `feature/connect/logic/…/serverlist/` | List, select, delete; most recently used on top | `PI` |
| P4.5 | Server list screen | P4.3 | `feature/connect/ui/…/serverlist/`, `strings_connect_serverlist.xml` | Empty state; swipe to delete with confirmation | `CI` |
| P4.6 | Server form logic | P4.3 | `feature/connect/logic/…/serverform/` | Host, port and user validation; key or password; saved to `SecretStore` | `PI` |
| P4.7 | Server form screen | P4.3 | `feature/connect/ui/…/serverform/`, `strings_connect_serverform.xml` | Error messages; password field hidden; both languages | `CI` |
| P4.8 | Key management logic | P4.3 | `feature/connect/logic/…/keys/` | Generate, import, delete; copy public key; private key is never shown | `PI` |
| P4.9 | Key management screen | P4.3 | `feature/connect/ui/…/keys/`, `strings_connect_keys.xml` | Import via file picker; fingerprint visible | `CI` |

**G3 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P4.10 | Host key logic | P4.3 | `feature/connect/logic/…/hostkey/` | First connection asks for approval; a changed key stops the connection | `PI` |
| P4.11 | Host key screen | P4.3 | `feature/connect/ui/…/hostkey/`, `strings_connect_hostkey.xml` | SHA-256 fingerprint; red warning on change | `CI` |
| P4.12 | Folder picker logic | P4.3 | `feature/connect/logic/…/folder/` | Browsing over SFTP; recent folders; error on a folder without permission | `PI` |
| P4.13 | Folder picker screen | P4.3 | `feature/connect/ui/…/folder/`, `strings_connect_folder.xml` | Go up to the parent folder; select a folder | `CI` |
| P4.14 | Connection flow logic | P4.3 | `feature/connect/logic/…/progress/` | Connect if running, otherwise start; ask for a password on a foreign server; short, actionable errors | `PI` |
| P4.15 | Connection flow screen | P4.3 | `feature/connect/ui/…/progress/`, `strings_connect_progress.xml` | Step indicator; retry; cancel | `CI` |

**G4 (fixes from CI)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P4.19 | Server form test on API 36 | P4.7 | `feature/connect/ui/…/serverform/` (main and test), `docs/PHASES.md` (this row) | The server form tests pass at API 26 and API 36 in CI | `CI` |
| P4.20 | Connection states carry their server | P4.18, P3.13 | `core/remote/…/connection/`, `docs/PHASES.md` (P4.20 and P4.21 rows) | Connected, host-approval and host-key-changed states carry the profile and endpoint; a changed key is replaced atomically by the manager and never for a stale request | `PI` |
| P4.21 | Folder picker uses the connection's server | P4.20, P4.12 | `feature/connect/logic/…/folder/` | The folder picker serves only a connection whose state names the active profile; the generation heuristics are removed | `PI` |
| P4.22 | Folder picker starts at home | P3.12, P4.21 | `core/ssh/…/api/SftpClient.kt`, `core/ssh/…/sftp/`, `core/testing/…` (SFTP fake and contract cases), `core/remote/…/connection/` (wrappers only), `core/remote/…/wiring/` (test SFTP harness), `feature/connect/logic/…/folder/`, `docs/PHASES.md` (this row) | `SftpClient` reports the login home inside its root; the folder picker opens there and falls back to `/` | `PI` |

`CP4`: push, CI green, `PHONE`: connect to a real server.

### P5: Session management

**G1**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P5.1 | `sessions` contract | P3.9, P1.10 | `feature/sessions/logic/…/contract/`, `feature/sessions/ui/…/SessionsGraph.kt`, `feature/sessions/ui/…/SessionsModule.kt`, screen stubs | Contract outputs complete | `PI` |

**G2 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P5.2 | List logic | P5.1 | `feature/sessions/logic/…/list/` | Pagination, search; root sessions only; live updates; tokens and cost on the row | `PI` |
| P5.3 | List screen | P5.1 | `feature/sessions/ui/…/list/`, `strings_sessions_list.xml` | Status badge; empty state; pull to refresh | `CI` |
| P5.4 | Creation logic | P5.1 | `feature/sessions/logic/…/create/` | Folder, agent, model, title; error state | `PI` |
| P5.5 | Creation screen | P5.1 | `feature/sessions/ui/…/create/`, `strings_sessions_create.xml` | Pickers; goes to chat after creating | `CI` |
| P5.6 | Delete and edit logic | P5.1 | `feature/sessions/logic/…/manage/` | Delete (with a warning about child sessions and irreversibility), rename, archive | `PI` |
| P5.7 | Delete and edit screen | P5.1 | `feature/sessions/ui/…/manage/`, `strings_sessions_manage.xml` | Confirmation dialog; naming field | `CI` |

`CP5`: push, CI green.

### P6: Chat core

**G1 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P6.1 | `chat` contract | P2.10, P5.1 | `feature/chat/logic/…/contract/`, `feature/chat/ui/…/ChatGraph.kt`, `feature/chat/ui/…/ChatModule.kt`, `feature/chat/ui/…/ChatScreen.kt`, card stubs | `TimelineItem` sealed; each card is a stub in its own file; `ChatScreen` slots wired | `PI` |
| P6.2 | Markdown component | P1.9 | `core/markdown/` | Headings, lists, tables, code blocks; partial Markdown does not break during streaming; supported code languages are verified; links open after confirmation | `CI` |

**G2 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P6.3 | Timeline logic | P6.1 | `feature/chat/logic/…/timeline/` | Messages turn into items; pagination of older messages; auto-scroll rule | `PI` |
| P6.4 | Timeline screen | P6.1, P6.2, P6.15 | `feature/chat/ui/…/timeline/`, `strings_chat_timeline.xml` | Scrolling does not jump during streaming; user and assistant messages look distinct | `CI` |
| P6.5 | Composer logic | P6.1 | `feature/chat/logic/…/composer/` | Draft; `steer`/`queue` while running; text is not lost on a send failure; stop | `PI` |
| P6.6 | Composer screen | P6.1 | `feature/chat/ui/…/composer/`, `strings_chat_composer.xml` | Send/Stop button; keyboard layout | `CI` |
| P6.7 | Reasoning logic | P6.1 | `feature/chat/logic/…/reasoning/` | Deltas merge; duration is computed; empty reasoning is hidden; expanded/collapsed state | `PI` |
| P6.8 | Reasoning card | P6.1, P6.2, P6.15 | `feature/chat/ui/…/reasoning/`, `strings_chat_reasoning.xml` | Streams live; collapsible; Markdown renders | `CI` |
| P6.15 | Feature screens can use Markdown | P6.2 | `build-logic/`, `docs/PHASES.md` (this row and the P6.4/P6.8 dependencies) | The `phopencode.feature.ui` plugin adds `:core:markdown`; a feature UI module can call `MarkdownView` | `PI` |

**G3 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P6.9 | Tool card logic | P6.1 | `feature/chat/logic/…/tool/` | Shell, edit, read and search summaries; generic display for an unknown tool; error state | `PI` |
| P6.10 | Tool card screen | P6.1 | `feature/chat/ui/…/tool/`, `strings_chat_tool.xml` | Status icon; input/output expand; long output is truncated | `CI` |
| P6.11 | Token logic | P6.1 | `feature/chat/logic/…/usage/` | Input, output, reasoning, cache, cost; context percentage from `limit.context`; hidden if there is no limit | `PI` |
| P6.12 | Token screen | P6.1 | `feature/chat/ui/…/usage/`, `strings_chat_usage.xml` | Top bar; tapping opens a detail page; number format follows the language | `CI` |
| P6.13 | Status logic | P6.1 | `feature/chat/logic/…/status/` | Running, retrying, error, disconnected; retry counter | `PI` |
| P6.14 | Status banner | P6.1 | `feature/chat/ui/…/status/`, `strings_chat_status.xml` | Banner on disconnect; disappears on reconnect | `CI` |

`CP6`: push, CI green, `PHONE`: send a prompt, watch the stream.

### P7: Questions, permissions, subagents

**G1**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P7.1 | Interaction contract | P6.1 | `feature/chat/logic/…/interaction/contract/`, `feature/chat/ui/…/ChatGraph.kt`, `feature/chat/ui/…/ChatModule.kt`, `feature/chat/ui/…/ChatScreen.kt`, card stubs | All cards and pages of this phase are wired into slots as stubs | `PI` |

**G2 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P7.2 | Form logic | P7.1 | `feature/chat/logic/…/form/` | Single and multiple choice; free text; `required`, `when`, min/max; `q<n>` answer is encoded correctly; decline; unknown field types are safe | `PI` |
| P7.3 | Question card | P7.1 | `feature/chat/ui/…/form/`, `strings_chat_form.xml` | Radio button, checkbox, "kendi yanıtın" (your own answer); steps for multiple questions; number and yes/no fields | `CI` |
| P7.4 | Permission logic | P7.1 | `feature/chat/logic/…/permission/` | `once`, `always`, `reject`; rejection message; child session permissions are visible | `PI` |
| P7.5 | Permission card | P7.1 | `feature/chat/ui/…/permission/`, `strings_chat_permission.xml` | Action and resource are spelled out; `always` needs a separate confirmation | `CI` |
| P7.6 | Subagent logic | P7.1 | `feature/chat/logic/…/subagent/` | `parentID` tree; status, duration, tokens; tool progress is mapped; nested subagents | `PI` |
| P7.7 | Subagent screen | P7.1 | `feature/chat/ui/…/subagent/`, `strings_chat_subagent.xml` | List and live badge; tapping opens the child session timeline; return to the parent session | `CI` |

**G3 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P7.8 | Command palette logic | P7.1 | `feature/chat/logic/…/palette/` | `/` for commands and skills, `@` for agents and files; filtering; turns into prompt attachments | `PI` |
| P7.9 | Command palette screen | P7.1 | `feature/chat/ui/…/palette/`, `strings_chat_palette.xml` | List that opens while typing | `CI` |
| P7.10 | Agent/model logic | P7.1 | `feature/chat/logic/…/switcher/` | Agent, model and variant switching; hidden agents are not listed | `PI` |
| P7.11 | Agent/model screen | P7.1 | `feature/chat/ui/…/switcher/`, `strings_chat_switcher.xml` | Bottom sheet picker; current selection is visible | `CI` |
| P7.12 | Turn diff and revert logic | P7.1 | `feature/chat/logic/…/revert/` | Diff per turn; revert, confirm, cancel | `PI` |
| P7.13 | Turn diff screen | P7.1 | `feature/chat/ui/…/revert/`, `strings_chat_revert.xml` | File list; revert needs confirmation | `CI` |

**G4 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P7.14 | Compaction and fork logic | P7.1 | `feature/chat/logic/…/actions/` | Compact; fork from a message; switch to the new session | `PI` |
| P7.15 | Session action menu | P7.1 | `feature/chat/ui/…/actions/`, `strings_chat_actions.xml` | Menu, confirmation and status | `CI` |

`CP7`: push, CI green, `PHONE`: answer a multiple-choice question, watch a subagent.

### P8: File browser

**G1 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P8.1 | File service | P3.3, P3.4, P2.8 | `core/files/` | List, read (size-limited), atomic write, delete, move; name search via API, content search via `rg`/`grep`; paths pass through `ShellQuote` | `PI` |
| P8.2 | `files` contract | P3.9, P1.10 | `feature/files/logic/…/contract/`, `feature/files/ui/…/FilesGraph.kt`, `feature/files/ui/…/FilesModule.kt`, screen stubs | Contract outputs complete | `PI` |
| P8.3 | Code view | P1.9 | `core/codeview/` | sora-editor Compose wrapper; language from the extension; read-only and edit modes; TextMate grammars and their licenses under `assets`; dark/light theme | `EMU` |

**G1b**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P8.16 | Wire the file service | P8.1, P8.2 | `core/remote/…/ConnectionManager.kt`, `feature/files/logic/…/service/`, `feature/files/ui/…/FilesModule.kt` | The ports reach the connected server's file service; no server means NotConnected; errors map completely | `PI` |

**G2 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P8.4 | Tree logic | P8.1, P8.2 | `feature/files/logic/…/tree/` | Sorting; hidden files toggle; git badge; `.gitignore` marker; refresh | `PI` |
| P8.5 | Tree screen | P8.2 | `feature/files/ui/…/tree/`, `strings_files_tree.xml` | Path bar; icons; smooth in large folders | `CI` |
| P8.6 | Viewer logic | P8.1, P8.2 | `feature/files/logic/…/viewer/` | Type detection (text, binary, image, Markdown); warning above the limit; encoding errors are safe | `PI` |
| P8.7 | Viewer screen | P8.2, P8.3, P6.2 | `feature/files/ui/…/viewer/`, `strings_files_viewer.xml` | Highlighted code; Markdown and raw views; image preview | `CI` |
| P8.8 | Editor logic | P8.1, P8.2 | `feature/files/logic/…/editor/` | Dirty state; `mtime` conflict warning; atomic save; line endings are preserved | `PI` |
| P8.9 | Editor screen | P8.2, P8.3 | `feature/files/ui/…/editor/`, `strings_files_editor.xml` | Save; confirmation when leaving without saving | `CI` |

**G2b**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P8.17 | Code view go-to-line | P8.3, P8.7 | `core/codeview/`, `feature/files/ui/…/viewer/` | The viewer opens a file at the requested line; a line past the end opens at the last line; a missing, zero or negative line opens at the top; nothing crashes | `CI` |

**G3 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P8.10 | File operations logic | P8.1, P8.2 | `feature/files/logic/…/ops/` | Delete, rename, create folder; invalid names; folder deletion needs confirmation | `PI` |
| P8.11 | File operations screen | P8.2 | `feature/files/ui/…/ops/`, `strings_files_ops.xml` | Context menu, dialogs | `CI` |
| P8.12 | Transfer logic | P8.1, P8.2 | `feature/files/logic/…/transfer/` | Queue; progress; cancel; overwrite prompt; no partial file remains | `PI` |
| P8.13 | Transfer screen and service | P8.2 | `feature/files/ui/…/transfer/`, `feature/files/ui/src/main/AndroidManifest.xml`, `strings_files_transfer.xml` | Upload/download via the system file picker; foreground service; progress in a notification | `EMU` |
| P8.14 | Search logic | P8.1, P8.2 | `feature/files/logic/…/search/` | Name and content; result limit; `grep` if `rg` is missing | `PI` |
| P8.15 | Search screen | P8.2 | `feature/files/ui/…/search/`, `strings_files_search.xml` | Goes from a result to the file and line | `CI` |

**G4 (CP8 fixes, parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P8.18 | Old-Android crash in atomic writes | P8.1 | `core/ssh/…/sftp/write/SftpWriter.kt`, `core/ssh/src/test/…`, `feature/files/logic/…/viewer/ViewerDetection.kt` and its tests, `docs/PHASES.md` (G4 rows) | No Java API missing below Android 14 is used; no covariant Buffer method is called; an atomic write, an upload and the viewer's text decode work on API 26; the temporary name keeps its form | `EMU` |
| P8.19 | Lint errors | P5.1, P5.3, P6.12, P7.7, P7.13, P8.7 | `feature/sessions/ui/…/SessionsGraph.kt`, `…/list/SessionUsageText.kt`, `feature/chat/ui/…/revert/RevertText.kt`, `…/subagent/SubagentText.kt`, `…/usage/UsageText.kt`, `feature/files/ui/…/viewer/ViewerText.kt`, their tests | `lint` passes in the sessions, chat and files UI modules; numbers and dates follow the app's language when it changes | `CI` |
| P8.20 | List tests on a small screen | P5.3, P7.7, P8.5, P8.15 | the list tests of `feature/sessions/ui`, `feature/chat/ui` and `feature/files/ui` | The list tests pass at API 36 in CI and on a small screen at API 26; rows below the visible part are reached by scrolling the list | `CI` |
| P8.21 | API 36 emulator boot | — | `.github/workflows/emulator.yml` | The API 36 emulator boots in CI and runs the connected tests; the API 26 job is unchanged | `CI` |
| P8.22 | Chat timeline on a short window | P6.1, P7.1 | `feature/chat/ui/…/ChatScreen.kt`, `ChatShortWindowTest.kt` | On a short window the timeline keeps a usable height, pending cards scroll in their own area, and the composer stays visible; tall windows are unchanged | `CI` |

`CP8`: push, CI and emulator green, `PHONE`: upload and download a file.

### P9: Git

**G1 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P9.1 | Git commands | P3.2 | `core/git/…/command/` | Every argument passes through `ShellQuote`; `--` separator; `GIT_TERMINAL_PROMPT=0`; real git tests with `$(...).txt`, `-rf` and file names containing newlines | `PI` |
| P9.2 | Git parsers | P1.1 | `core/git/…/parse/` | `status --porcelain=v2 -z`, `log -z`, branch list, unified diff; with real repository samples | `PI` |
| P9.3 | `git` contract | P3.9, P1.10 | `feature/git/logic/…/contract/`, `feature/git/ui/…/GitGraph.kt`, `feature/git/ui/…/GitModule.kt`, screen stubs | Contract outputs complete | `PI` |

**G2 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P9.4 | Status logic | P9.1, P9.2, P9.3 | `feature/git/logic/…/status/` | Staged, unstaged and untracked separated; ahead/behind; branch name; clean repository | `PI` |
| P9.5 | Status screen | P9.3 | `feature/git/ui/…/status/`, `strings_git_status.xml` | Grouped list; stage/unstage from the row | `CI` |
| P9.6 | Diff logic | P9.1, P9.2, P9.3 | `feature/git/logic/…/diff/` | Hunk model; binary and large file limit; staged and working | `PI` |
| P9.7 | Diff screen | P9.3, P8.3 | `feature/git/ui/…/diff/`, `strings_git_diff.xml` | Line colors; horizontal scrolling; addition/deletion counts | `CI` |
| P9.8 | History logic | P9.1, P9.2, P9.3 | `feature/git/logic/…/log/` | Pagination; commit details and files; branch filtering | `PI` |
| P9.9 | History screen | P9.3 | `feature/git/ui/…/log/`, `strings_git_log.xml` | List; details; from a file to its diff | `CI` |

**G3 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P9.10 | Stage and commit logic | P9.1, P9.3 | `feature/git/logic/…/commit/` | Stage, unstage, discard changes (with confirmation), commit; empty message rejected; hook errors are shown | `PI` |
| P9.11 | Commit screen | P9.3 | `feature/git/ui/…/commit/`, `strings_git_commit.xml` | Message field; discard confirmation | `CI` |
| P9.12 | Branch logic | P9.1, P9.2, P9.3 | `feature/git/logic/…/branch/` | List, create, switch, delete; warning on a dirty tree; deleting an unmerged branch needs confirmation | `PI` |
| P9.13 | Branch screen | P9.3 | `feature/git/ui/…/branch/`, `strings_git_branch.xml` | Local/remote separation; search | `CI` |
| P9.14 | Remote operations logic | P9.1, P9.3 | `feature/git/logic/…/remote/` | Fetch, pull (`--ff-only`), push; no force; credential prompts do not hang, an error is returned; long operations can be cancelled | `PI` |
| P9.15 | Remote operations screen | P9.3 | `feature/git/ui/…/remote/`, `strings_git_remote.xml` | Confirmation before push; explanation on conflict | `CI` |

**G4 (CP9 fixes, parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P9.16 | Git core gaps | P9.6, P9.8, P9.12 | `core/git/…/command/`, `feature/git/logic/…/diff/`, `feature/git/logic/…/log/`, `feature/git/logic/…/branch/`, `docs/PHASES.md` (this block) | Merge commits diff and list files against their first parent; an untracked file's diff shows its content; a remote branch tap tracks it even with branch.autoSetupMerge=false | `PI` |
| P9.17 | Gone upstream | P9.4, P9.5, P9.15 | `feature/git/logic/…/contract/GitModels.kt` (GitBranchStatus field only), `feature/git/logic/…/status/`, `feature/git/ui/…/status/`, `feature/git/ui/…/remote/` (upstream line only), `strings_git_status.xml`, `strings_git_remote.xml` | A deleted upstream shows as gone, not as up to date or as no upstream | `CI` |

**G5 (CP9 fixes)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P9.18 | Optional opencode port | P3.7, P3.9, P4.6, P4.7 | `core/model/…/ServerProfile.kt` (opencodePort only), `core/remote/…/detect/`, `core/remote/…/connection/`, `core/storage/src/test/`, `feature/connect/logic/…/contract/`, `feature/connect/logic/…/serverform/`, `feature/connect/logic/…/progress/`, `feature/connect/ui/…/serverform/`, `feature/connect/ui/…/progress/`, `strings_connect_serverform.xml`, `strings_connect_progress.xml`, `docs/PHASES.md` (this block) | With a port set, only the opencode server on that loopback port is used; with none there the app says so, and starts one on it only when no opencode serve runs; an empty port keeps automatic detection | `CI` |
| P9.19 | Folder listing error detail | P4.12, P4.13 | `feature/connect/logic/…/contract/FolderContract.kt` (errorDetail only), `feature/connect/logic/…/folder/`, `feature/connect/ui/…/folder/`, `strings_connect_folder.xml`, `docs/PHASES.md` (this block) | A generic folder listing failure shows the failing exception class chain, never messages, paths or hosts | `CI` |
| P9.20 | No SSH writes on the caller's thread | P3.1, P3.2, P3.3, P3.4, P3.9, P4.18 | `core/ssh/…/connect/`, `core/ssh/…/sftp/`, `core/ssh/…/exec/` (and their tests), `core/remote/…/connection/`, `docs/PHASES.md` (this block) | Closing SFTP, exec or a connection from the main thread sends no SSH packet from it; a failed socket write ends the session cleanly instead of corrupting it | `CI` |
| P9.21 | Folder picker survives a dropped connection | P4.12, P9.19 | `feature/connect/logic/…/folder/` | A listing whose client the connection closed shows NotConnected, not Failed, and lists again after the reconnect | `CI` |
| P9.22 | Folder picker names the connection error | P9.19, P9.21 | `feature/connect/logic/…/folder/`, `feature/connect/ui/…/folder/`, `core/remote/…/connection/` (ConnectionError.Unexpected cause only), `strings_connect_folder.xml`, `docs/PHASES.md` (this block) | When the picker shows NotConnected and the connection ended in an error, the error type and its cause class chain show, never messages or addresses | `CI` |
| P9.23 | Tunnel streams run on API 26 | P3.6 | `core/ssh/…/tunnel/` (and its tests) | Tunnel socket reads and writes use no API above minSdk 26 and reject bad offsets with IndexOutOfBoundsException | `CI` |
| P9.24 | A stray cancellation does not close the connection manager | P3.9, P9.22 | `core/remote/…/connection/`, `feature/connect/logic/…/folder/`, `feature/connect/logic/…/contract/FolderContract.kt` (KDoc only), `docs/PHASES.md` (this block) | A cancellation that does not come from the app scope or a stop ends the connection with an Unexpected error instead of closing the manager for good; the folder picker names Idle and Closed | `CI` |
| P9.25 | Debug-only detailed connection diagnostics | P9.22, P9.24 | `app/…/di/`, `core/remote/…/connection/`, `feature/connect/logic/…/folder/`, `feature/connect/logic/…/contract/FolderContract.kt`, `feature/connect/ui/…/folder/`, `strings_connect_folder.xml`, `docs/PHASES.md` (this block) | In a debuggable build the folder picker shows the full failure chain with stack frames and why the connection last ended; a release build shows only class names, as before; no password or key appears in either | `CI` |
| P9.26 | App singletons keep the app scope | P4.16, P3.9, P8.2 | `app/…/di/`, `feature/files/ui/…/FilesModule.kt`, feature `*Module.kt` KDoc, `docs/PHASES.md` (this block) | A singleton first created while a screen's presenter is resolved runs on the app scope, not the screen's; leaving that screen does not close the connection manager or the transfer queue | `CI` |
| P9.27 | App logo and launcher icon | P1.10 | `app/src/main/res/drawable/ic_launcher_*.xml`, `app/src/main/res/mipmap-anydpi-v26/`, `app/src/main/res/values/ic_launcher_background.xml`, `app/src/main/AndroidManifest.xml` (icon attributes only), `docs/assets/logo*.svg`, `docs/PHASES.md` (this row) | Vector-only adaptive icon (background, foreground inside the 66 dp safe zone, monochrome) wired as `icon` and `roundIcon`; `docs/assets/logo.svg` is the same mark with no raster, external reference or script; the app builds and lint passes | `CI` |
| P9.28 | App and APK named Phopencode | P1.10 | `app/src/main/res/values*/strings_app.xml` (`app_name`), `app/build.gradle.kts`, `docs/PHASES.md` (this row) | The launcher label is `Phopencode` in English and Turkish; the build writes `Phopencode-debug.apk` and `Phopencode-release.apk`; the Gradle project, modules, packages and application ID keep their names | `CI` |
| P9.29 | Public README | P9.27, P9.28 | `README.md`, `README.tr.md`, `docs/PHASES.md` (this row and the README entry of "Frequently conflicting files") | English `README.md` and Turkish `README.tr.md` with the same content and a language switch; centred logo from `docs/assets/logo.svg`, real CI and MIT badges; what and why, done features and P10–P12 roadmap, how it works over SSH, requirements, building from source, module map, security summary linking `SECURITY.md`, contributing, early status with no release, MIT license, not affiliated with opencode or SST; no real addresses or secrets; every relative link resolves | `LOCAL` |
| P9.30 | Files and git entry points | P5.3, P6.6, P8.5, P9.5 | `feature/chat/logic/…/interaction/contract/ActionsContract.kt`, `feature/chat/logic/…/actions/`, `feature/chat/ui/…/ChatScreen.kt`, `feature/chat/ui/…/ChatGraph.kt`, `feature/chat/ui/src/main/res/values*/strings_chat_actions.xml`, `feature/sessions/logic/…/contract/SessionListContract.kt`, `feature/sessions/logic/…/list/`, `feature/sessions/ui/…/list/`, `feature/sessions/ui/…/SessionsGraph.kt`, `feature/sessions/ui/src/main/res/values*/strings_sessions_list.xml`, their tests, `docs/PHASES.md` (this row) | The chat's top bar has "Open files" and "Open git" icon buttons (48 dp, named in TR/EN) for the session's `directory`, disabled until it is loaded; they open `FilesRoute.Tree(directory)` and `GitRoute.Status(directory)` through `ActionsIntent`/`ActionsEvent.OpenFiles`/`OpenGit`; the child session screen gets none. A session list limited to a folder shows the same two buttons before Refresh, through `SessionListIntent`/`SessionListEvent.OpenFiles`/`OpenGit`; the list of every folder hides them. Navigation only through `core/navigation` routes; boundary and string checks pass; logic, screen and graph tests | `CI` |
| P9.31 | Folder picker hides dot folders | P4.12, P9.25 | `feature/connect/logic/…/contract/FolderContract.kt`, `feature/connect/logic/…/folder/`, `feature/connect/ui/…/folder/`, `strings_connect_folder.xml` (EN and TR), their tests, `docs/PHASES.md` (this row) | Entries whose name starts with `.` are hidden by default; a 48 dp "Show hidden folders" toggle (named in TR/EN, with its on/off state exposed to accessibility) on the picker's top bar reveals them so they can be opened and selected, through `FolderIntent.SetShowHidden`, without listing over SFTP again; the choice holds while the picker is open, across navigation between folders and a refresh; recent folders and typed or selected paths are never filtered; when every entry is hidden the screen says so and offers to show them instead of looking empty; boundary and string checks pass; logic and screen tests | `CI` |
| P9.32 | Built-in slash commands in the chat | P7.8, P7.9, P7.11, P7.13, P7.15, P9.30 | `feature/chat/logic/…/interaction/contract/` (`BuiltInContract.kt`, `PaletteContract.kt`, `ActionsContract.kt`), `feature/chat/logic/…/palette/`, `feature/chat/logic/…/actions/`, `feature/chat/ui/…/palette/`, `feature/chat/ui/…/actions/SessionActionsMenu.kt`, `feature/chat/ui/…/ChatGraph.kt`, `feature/chat/ui/src/main/res/values*/strings_chat_palette.xml`, `strings_chat_actions.xml`, their tests, `docs/PHASES.md` (this row) | The `/` palette lists the app's built-ins between the server's commands and the skills, under the TUI's names with a "Built-in"/"Yerleşik" kind label, a short description and their aliases: `/new` (`/clear`) creates a session in the current session's folder with the server's defaults and switches to it; `/compact` (`/summarize`) and `/fork` request the existing actions with their confirmation; `/undo` opens the latest turn not already staged for revert on the turn diff page, whose revert still asks twice; `/redo` opens the staged revert's page, whose cancel drops it; `/models` and `/agents` open the switcher; `/sessions` (`/resume`, `/continue`) goes back to the session list on the back stack, else opens the folder's list in place of the chat. Built-ins match by a name or alias prefix and show while the server's lists load or after they fail. Sending a draft whose first word is a slash word goes to the palette: an exact server command name runs through `MessageApi.command` with the rest as text, else a built-in name or alias (any case) runs, else the draft is sent as a prompt; a server command of the same name wins, and hides the built-in in the list. Built-ins follow their buttons' enabled rules; one that cannot run keeps the draft and shows a TR/EN notice (unavailable, nothing to undo, nothing to redo); one that runs clears the draft. No new server API; boundary and string checks pass; logic, palette, actions and graph tests | `CI` |
| P9.33 | Skills from the chat | P7.8, P7.9, P6.6, P9.32 | `feature/chat/logic/…/interaction/contract/` (`PaletteContract.kt`, `PromptAttachment.kt`), `feature/chat/logic/…/contract/ComposerContract.kt`, `feature/chat/logic/…/palette/`, `feature/chat/logic/…/composer/`, `feature/chat/ui/…/palette/`, `feature/chat/ui/…/composer/`, `feature/chat/ui/…/ChatGraph.kt`, `strings_chat_palette.xml` and `strings_chat_composer.xml` (EN and TR, only if needed), `core/api/…/MessageApi.kt` (KDoc only), their tests, `docs/PHASES.md` (this row) | Skills are handled by `Skill.id`, the ID `PromptInput.SkillAttachment` takes, not by `Skill.name`: palette skill items carry both, show the name (plus `/id` when it differs, as id `opencode` for name `OpenCode`), match a query against both case-insensitively, and a pick attaches `PromptAttachment.Skill` by ID; chips and the timeline keep working. Sending a draft whose first slash word exactly equals a skill's ID (case-sensitive) and is neither a server command nor a built-in (server command > built-in > skill > plain prompt) sends the rest of the draft as a prompt with that skill attached, together with the composer's attachments, through the composer's normal send path (delivery, busy guard, errors), only while the composer still holds that draft, which clears once accepted; a still-loading skill list is waited for, sharing the palette's request, and skills that cannot be had fall through to a built-in or a plain prompt. A skill attached with nothing typed can be sent, as an empty `text`; no other send guard is weakened. Docs of the palette, attachment, composer and `Prompt.skills` say "by ID". No new server API; boundary and string checks pass; logic tests (id vs name, matching, pick, submit precedence, loading wait, skills failure, empty text) and UI/graph tests (submit to send, empty-text skill send) | `CI` |
| P9.34 | Visual refresh: theme, icons and shared components | P1.6, P1.9 | `core/ui/…/theme/`, `core/ui/…/component/`, `core/ui/…/icon/`, `core/ui/src/main/res/values*/strings_ui_common.xml` (EN and TR), `core/ui/src/test/**`, `app/src/main/res/values*/themes.xml` (window background only), `docs/PHASES.md` (these rows) | New light and dark schemes keep the logo's teal as primary, add a warm coral tertiary accent, softly teal-tinted neutrals, a deep ink (not black) dark background and clearly layered surface containers so cards stand out; every role is set explicitly in both schemes, every existing contrast check still passes and new checks cover the layering, the accent and icon-in-container pairs; status colors are retuned with their checks kept. `PhopencodeShapes` (6, 10, 16, 24, 28 dp) is passed to `MaterialTheme`; typography stays on the system font in `sp` with semi-bold titles and headlines and medium labels, code stays monospace; spacing tokens keep their names and values. `PhopencodeIcons` is a lazy set of 24 dp vectors for the feature screens (Send, Stop, Add, Folder, FolderOpen, Git, Terminal, Chat, Server, Key, Settings, MoreVert, Refresh, Sparkle, Agent, Attach, File, Check, Close, ChevronRight, Edit, History, Search, Warning, Info) with no new icon dependency. `PhopencodeScaffold` stays source-compatible and adds an optional one-line `subtitle`; `EmptyState` stays source-compatible and takes an optional `icon` in a soft tinted circle; `ErrorBanner`, `StatusChip`, `Loading` and `ConfirmDialog` are restyled with the same API, semantics and 48 dp targets. The app window matches the new background in light and dark. Light and dark both work; theme, token, icon and component tests | `CI` |
| P9.35 | Chat top bar and composer redesign | P9.34, P9.33 | `feature/chat/ui/…/ChatScreen.kt`, `…/composer/`, `…/switcher/`, `…/palette/`, `…/usage/UsageBar.kt`, `…/actions/SessionActionsMenu.kt`, `…/subagent/SubagentBadge.kt`, `strings_chat_composer.xml`, `strings_chat_switcher.xml`, `strings_chat_usage.xml`, `strings_chat_actions.xml`, `strings_chat_palette.xml` (EN and TR), their tests, `docs/PHASES.md` (this row) | The chat gets a top bar with a back arrow when a screen is under it, the session's title and a one-line usage subtitle that opens the usage detail, then the subagent badge, files, git and the action menu as icons; the composer is one rounded card: a filled field with a placeholder hint for `/` and `@` instead of a floating label, a round icon button that sends (arrow up) or stops (square), named for TalkBack in TR/EN, and the agent and model as compact chips under the field; steer/queue shows only while running as two small chips with no heading; the palette is a rounded card with a kind icon per item and section headers; attachment chips show a kind icon. Behaviour, enabled rules, tags and accessibility semantics are unchanged; logic is untouched; boundary and string checks pass; screen and graph tests | `CI` |
| P9.36 | Chat timeline and cards redesign | P9.34, P9.33 | `feature/chat/ui/…/timeline/`, `…/reasoning/`, `…/tool/`, `…/permission/`, `…/form/`, `…/status/StatusBanner.kt`, `strings_chat_timeline.xml`, `strings_chat_tool.xml`, `strings_chat_reasoning.xml`, `strings_chat_permission.xml`, `strings_chat_form.xml`, `strings_chat_status.xml` (EN and TR), their tests, `docs/PHASES.md` (this row) | Prompts stay end-side bubbles and replies full-width text, without the visible "You"/"Assistant" captions (TalkBack still hears who wrote each); a successful turn end draws nothing, a failed or interrupted one a compact tinted chip; tool calls are one compact row each (icon, tool name, short target, state) that expands to the details; reasoning is a collapsed "Thinking"/"Thought" row that expands; permission and form cards are rounded, accent-bordered cards with one clear primary button; the status banner is a slim tinted strip; an empty timeline shows a friendly welcome with hints for `/` (commands, skills) and `@` (files, agents). Behaviour, tags and accessibility semantics are unchanged; logic is untouched; boundary and string checks pass; screen tests | `CI` |
| P9.37 | Server and session lists redesign | P9.34 | `feature/connect/ui/…/serverlist/`, `feature/sessions/ui/…/list/`, `feature/sessions/ui/…/create/`, `strings_connect_serverlist.xml`, `strings_sessions_list.xml`, `strings_sessions_create.xml` (EN and TR), their tests, `docs/PHASES.md` (this row) | Servers and sessions are rounded cards: a server shows a letter avatar, its name, its address muted and its mode; a session its title, relative time, its folder when the list spans folders and a running mark; top bar actions are named icons instead of text buttons; the main action is an extended FAB ("Add server", "New chat"); empty lists show `EmptyState` with an icon, a one-line explanation and the main action; the create screen groups its fields in cards. Behaviour, tags and accessibility semantics are unchanged; logic is untouched; boundary and string checks pass; screen tests | `CI` |
| P9.38 | Connection screen shows the failure detail in debug builds | P9.25, P4.14 | `core/remote/…/connection/` (redaction and diagnostic text helpers and their tests only), `feature/connect/logic/…/progress/`, `feature/connect/logic/…/contract/ProgressContract.kt`, `feature/connect/logic/…/folder/DebugDetail.kt` (shared-helper extraction only, no behaviour change), a new shared helper file under `feature/connect/logic/…/`, `feature/connect/ui/…/progress/`, `strings_connect_progress.xml` (EN and TR), `app/…/di/` (wiring only), their tests, `docs/PHASES.md` (this row) | With diagnostics on (debuggable build), a failed connect shows under the short message a collapsible "Details" section, collapsed by default, with a named 48 dp toggle: the failure's chain, each link's class and message, the root cause first, with a limited number of stack frames, and a 48 dp "Copy" button that copies exactly the shown text. With diagnostics off the screen is as before and nothing extra is computed or kept. On top of `DiagnosticText.redact`, the profile's host and SSH user name (case-insensitive, also in `user@host`, URLs and `/home/<user>`), IPv4 and IPv6 literals and `host:port` forms are masked; no password or key appears. A failure without a throwable shows no details section. A retry clears the details; a new failure replaces them. The folder picker is unchanged. TR/EN string parity; boundary and string checks pass; logic tests (on/off, redaction, retry) and screen tests (collapsed/expanded, copy, absent) in both languages | `CI` |
| P9.39 | Keep the connection alive in the background | P4.16, P3.9 | `app/…/keepalive/`, `app/…/di/` (wiring only), `app/…/PhopencodeApplication.kt` (starting the watcher only), `app/src/main/AndroidManifest.xml` (the service and its permissions only), `strings_keepalive.xml` (EN and TR), `app/src/test/**`, `docs/PHASES.md` (this row) | A watcher started once by the Application follows `ConnectionManager.state`: it starts a foreground service on Ssh, HostApproval, Server, Api, Connected and Reconnecting, stops it on Idle, Error and Closed, and repeated states never start a second one. The service is not exported, has type `specialUse` with a `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` that explains it keeps a user-started SSH session to the user's own server open, keeps `stopWithTask` at its default, holds no wake lock and has no time limit; the manifest declares `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE` and `POST_NOTIFICATIONS` (not requested here). Its ongoing, silent notification on a low-importance "Connection" channel reads "Connected to the server", "Reconnecting…" or "Connecting…" and never shows an address, host, port, user or profile name; tapping it opens MainActivity through an immutable PendingIntent, and its one "Disconnect" action calls `ConnectionManager.disconnect()`. A refused start (`ForegroundServiceStartNotAllowedException`, `SecurityException`, `IllegalStateException`) is caught, never retried in a loop, and leaves the connection untouched. TR/EN string parity; a unit test of the start/stop decision for every state; Robolectric tests of the manifest entries, the channel importance, the text per state without an address, the Disconnect action and a refused start | `CI` |
| P9.40 | Fast reconnect after background or network loss | P9.39, P3.13 | `core/remote/…/connection/` (and its tests), `app/…/connection/`, `app/…/di/` (wiring only), `app/…/PhopencodeApplication.kt` (starting the signal sources only), `app/src/main/AndroidManifest.xml` (`ACCESS_NETWORK_STATE` only), `app/src/test/**`, `docs/PHASES.md` (this row) | `ConnectionManager` is told when the default network is available or lost and when the app comes to the foreground; until told otherwise the network counts as available. While the network is known to be unavailable no reconnect attempt is made: the loop waits for the network instead of its timer, stays `Reconnecting` (with `waitingForNetwork`), and the wait does not count toward `maxAttempts`. The network coming back, or the app coming to the foreground, while `Reconnecting` starts the next attempt at once. Coming to the foreground while in `Error` because the retries of a connection that had stood ran out on a retryable error reconnects once more with the same profile and a fresh attempt count; never after `disconnect()`, a non-retryable error, a first connect that never stood, a host-key decision or `close()`, and repeated foreground signals start no parallel connects. A change of the default network to a different one while `Connected` calls `reconnect()` once; the first callback after registering and repeated callbacks for the same network never do, and losing the network while `Connected` disconnects nothing by itself. The Android side registers `registerDefaultNetworkCallback` (manifest declares `ACCESS_NETWORK_STATE`) and counts started activities through `ActivityLifecycleCallbacks`, both started once by the Application after Koin. Nothing logs an address, host, user or secret; a deliberate disconnect still never reconnects. JVM tests with virtual time for the manager; Robolectric tests of the adapters and the permission | `CI` |
| P9.41 | Ask for the notification permission of the keep-alive | P9.39 | `app/…/keepalive/` (the decision, the "already asked" record and the re-post after a grant), `app/…/MainActivity.kt` (hosting the request only), `app/…/di/` (wiring only), `app/src/test/**`, `docs/PHASES.md` (this row) | On API 33 and later, the first time a connection is active (`keepsAlive(state)`) while MainActivity is at least started, `POST_NOTIFICATIONS` is not granted and the app has never asked, the system dialog for it is launched once. The app records that it asked before launching it, in an app-private, not backed-up file that holds no server data and nothing secret, and never asks again by itself, whatever the answer; recomposition, rotation, recreation and a second connect launch nothing. Below API 33, or when the permission is already granted, nothing is shown and nothing is recorded. The request never blocks or delays connecting, and a denial changes nothing else: the service runs and the connection stays up. A grant while a connection is active re-posts the service's current notification once, without a reconnect; a re-post that reaches a service not in the foreground only stops it. No new strings. A unit test of the decision for every API level, permission, record and connection state case; Robolectric tests of the record, the activity wiring (launched once on the first active state, not again after a recreation or a second connect, not while stopped) and the re-post | `CI` |

`CP9`: push, CI green, `PHONE`: commit and push in a test repository.

### P10: Catalog and settings

**G1**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P10.1 | `catalog` and `settings` contract | P3.9, P1.10 | `feature/catalog/logic/…/contract/`, `feature/settings/logic/…/contract/`, `feature/catalog/ui/…/CatalogGraph.kt`, `feature/catalog/ui/…/CatalogModule.kt`, `feature/settings/ui/…/SettingsGraph.kt`, `feature/settings/ui/…/SettingsModule.kt`, screen stubs | Contract outputs complete | `PI` |

**G2 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P10.2 | Skill logic | P10.1 | `feature/catalog/logic/…/skills/` | List cache; search; source path; add to a new prompt | `PI` |
| P10.3 | Skill screen | P10.1, P6.2 | `feature/catalog/ui/…/skills/`, `strings_catalog_skills.xml` | List; Markdown details | `CI` |
| P10.4 | Command, agent, model logic | P10.1 | `feature/catalog/logic/…/registry/` | Three lists; agent permissions; model limits and pricing | `PI` |
| P10.5 | Command, agent, model screen | P10.1 | `feature/catalog/ui/…/registry/`, `strings_catalog_registry.xml` | Tabs; details | `CI` |
| P10.6 | MCP and plugin logic | P10.1 | `feature/catalog/logic/…/status/` | MCP connection status; plugin list; view only | `PI` |
| P10.7 | MCP and plugin screen | P10.1 | `feature/catalog/ui/…/status/`, `strings_catalog_status.xml` | Status badges; error text | `CI` |

**G3 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P10.8 | Settings logic | P10.1 | `feature/settings/logic/…/prefs/` | Language (system, TR, EN), theme, file size limit, delete data | `PI` |
| P10.9 | Settings screen | P10.1 | `feature/settings/ui/…/prefs/`, `strings_settings_prefs.xml` | Language changes instantly; data deletion needs confirmation | `CI` |

**G4 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P10.10 | Apply the stored theme | P10.8 | `app/…/MainActivity.kt`, app tests, `docs/PHASES.md` (P10 rows) | `MainActivity` follows the stored `ThemePreference`: system follows the phone, light and dark force it; changes apply without restarting | `CI` |
| P10.11 | Catalog entry point | P10.3, P10.5, P10.7 | the session list screen and its graph wiring (`feature/sessions/ui/…/list/`, `SessionsGraph.kt`), `strings_sessions_list.xml` | The session list's top bar has a Catalog menu opening Skills, Commands/agents/models and MCP status; TR/EN strings | `CI` |

`CP10`: push, CI green.

### P11: Notifications

**G1 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P11.1 | Service config | P0.1 | `helper/notifyd/config.py`, `helper/tests/test_config.py` | Rejects the file if it is not 0600; error on a missing field; the password never enters logs | `PY` |
| P11.2 | SSE client | P0.1 | `helper/notifyd/sse.py`, `helper/tests/test_sse.py` | Basic auth; comment lines; `types` filter; exponential reconnect; with a local test server | `PY` |
| P11.3 | ntfy sender | P0.1 | `helper/notifyd/ntfy.py`, `helper/tests/test_ntfy.py` | Title, priority, Click; timeout; retry; HTTPS only (except in tests) | `PY` |
| P11.4 | Event rules | P0.1, P1.7 | `helper/notifyd/rules.py`, `helper/tests/test_rules.py` | `form.created`, `permission.asked`, root session finish and error are notified; fixed text; sentinel text in an event never appears in the output; throttling works | `PY` |

**G2 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P11.5 | Service main loop and package | P11.1, P11.2, P11.3, P11.4 | `helper/notifyd/__main__.py`, `helper/tests/test_main.py`, `scripts/build_helper.py` | `zipapp` produces a single file; stdlib only; shuts down cleanly on SIGTERM; waits while there is no server; `ast.parse(feature_version=(3, 9))` test passes | `PY` |
| P11.6 | Install scripts | P11.1 | `helper/install.sh`, `helper/uninstall.sh`, `helper/tests/test_install.py` | `systemd --user`; otherwise `cron @reboot`; tested with a temporary `HOME`; uninstall leaves no trace | `PY` |
| P11.7 | `notify` contract | P3.9, P1.10 | `feature/notify/logic/…/contract/`, `feature/notify/ui/…/NotifyGraph.kt`, `feature/notify/ui/…/NotifyModule.kt`, screen stubs | Contract outputs complete | `PI` |

**G3 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P11.8 | Remote installation | P11.6, P3.2, P3.4 | `core/remote/…/notify/`, `feature/notify/ui/build.gradle.kts`, `feature/notify/ui/…/setup/RemoteNotifyService.kt` and its test, `core/remote/…/connection/` (main and test) | `python3` version is checked; upload, 0600 config, start, status, removal; clear error if missing; `.pyz` is produced by a Gradle task under `build/` and does not enter the repository | `PI` |
| P11.9 | Notification logic | P11.7 | `feature/notify/logic/…/setup/` | Random topic of at least 128 bits; in `SecretStore`; never enters logs; test notification | `PI` |
| P11.10 | Notification screen | P11.7 | `feature/notify/ui/…/setup/`, `strings_notify_setup.xml` | The ntfy requirement is explained; `ntfy://` subscription; status | `CI` |
| P11.11 | Pending items logic | P11.7 | `feature/notify/logic/…/pending/` | Forms and permissions from all sessions are combined; removed once answered | `PI` |
| P11.12 | Pending items screen and deep link | P11.7 | `feature/notify/ui/…/pending/`, `feature/notify/ui/src/main/AndroidManifest.xml`, `strings_notify_pending.xml` | `phopencode://pending` opens the screen; tapping goes to the session | `EMU` |
| P11.13 | Notification entry point | P11.7 | the session list screen and its graph wiring (`feature/sessions/ui/…/list/`, `SessionsGraph.kt`), `strings_sessions_list.xml`, `docs/PHASES.md` (this row) | The session list's top bar menu has Notifications (opens `NotifyRoute.Setup`) and Pending items (opens `NotifyRoute.Pending`); TR/EN strings | `CI` |
| P11.14 | Deep link while running | P11.12 | `app/src/main/AndroidManifest.xml` (MainActivity launch mode), `app/…/MainActivity.kt`, `app/…/navigation/AppNavHost.kt`, app tests, `docs/PHASES.md` (this row) | With the app running, `phopencode://pending` opens the pending list in the existing task on top of the current back stack, without a second activity or a restarted task; a cold start still opens it | `CI` |

`CP11`: push, CI green, `PHONE`: receive a real notification, tap it and switch to the app.

### P12: Release

**G1**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P12.1 | Accessibility and visual review | P11.12, P10.9, P9.15, P8.15, P7.15 | `feature/*/ui/`, `core/ui/` | Content descriptions; large text; 48 dp targets; TalkBack order; empty and error states on all screens | `CI` |

**G2 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P12.2 | Icon and splash screen | P1.10 | `app/src/main/res/mipmap-*/`, `app/src/main/res/drawable/`, `app/src/main/res/values/ic_launcher_background.xml`, `app/src/main/res/values*/themes.xml` | Adaptive icon; splash screen | `CI` |
| P12.3 | License notices | P10.9 | `THIRD_PARTY_NOTICES.md`, `feature/settings/ui/…/licenses/`, `strings_settings_licenses.xml` | All dependencies are listed; LGPL notice; TextMate grammar licenses; viewable on a screen | `CI` |
| P12.4 | Release hardening | P3.10 | `app/build.gradle.kts`, `app/proguard-rules.pro`, `app/src/main/res/xml/data_extraction_rules.xml` | R8 on; backup off; no logs in the release; the `release` build establishes an SSH connection on the emulator | `EMU` |

**G3 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P12.5 | Release workflow `[U]` (signing key) | P12.4 | `.github/workflows/release.yml`, `docs/dev-setup/release.md` | Triggered by a `v*` tag; keystore comes from Secrets and never enters logs; signed APK and SHA-256 are added to the Release; minimal permissions | `PY` |
| P12.6 | User documentation | P11.12, P10.9, P9.15, P8.15 | `README.md`, `docs/INSTALL.md`, `docs/SECURITY-MODEL.md` | Installation, server requirements, ntfy, security model; TR+EN | `LOCAL` |
| P12.7 | End-to-end test | P12.4 | `app/src/androidTest/…/e2e/`, `.github/workflows/emulator.yml` | sshd and opencode on the runner; connect, open/delete a session, upload a file, git status; no LLM | `EMU` |

**G4**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P12.8 | Release audit | P12.5, P12.6, P12.7 | `scripts/audit_release.py`, `scripts/tests/test_audit_release.py` | Secret scan across the full history; license headers; no analytics or tracking; network targets are SSH and ntfy only | `PY` |

**G5**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P12.9 | v0.1.0 preparation `[U]` | P12.8 | `CHANGELOG.md`, `app/build.gradle.kts` | Version number; change list; the user creates the tag, the APK appears in the Release, `PHONE`: clean install | `LOCAL` |

**G6**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P12.10 | Docs for the public release | P12.9 | README.md, README.tr.md, docs/INSTALL*.md, docs/SECURITY-MODEL*.md, scripts/tests/test_user_docs.py | No "no release yet" wording; Releases and CHANGELOG linked; TR+EN | `PY` |

**G7 (make Actions manual-only)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P12.11 | Make Actions manual-only `[U]` (approved: Actions costs money) | P12.10 | `.github/workflows/ci.yml`, `.github/workflows/emulator.yml`, `.github/workflows/release.yml`, `scripts/tests/test_release_workflow.py`, `scripts/tests/test_workflow_triggers.py`, `docs/dev-setup/release.md`, `docs/PHASES.md` (this row, the summary table, the Tags table and the Checkpoints note) | The three workflow files stay and have only `workflow_dispatch`; a comment beside `on:` says why, how to start the run by hand and which triggers to restore; every release job runs only on a `refs/tags/v` ref, so a branch run never signs or publishes; minimal permissions and secret handling unchanged; the release guide says to push the tag and then start the workflow on it | `PY` |

`CP12`: the user pushes the `v0.1.0` tag.

### P13: Live preview

Planned for a release after v0.1.0. The developer runs a web frontend on the server (for example `npm run dev` on `127.0.0.1:8080`); the app shows it live in a screen of its own, through the existing SSH connection, so nothing is exposed on the server's network. No task before P13.19 changes the version, `CHANGELOG.md` or the READMEs.

Rules every task of this phase keeps:

- The app never starts, stops, restarts or kills a process on the server and never uses `sudo`. The user, or opencode, starts the dev server; the app only lists listening ports (read-only) and connects to the one the user picks.
- Targets stay on the server's loopback (`127.0.0.1`, `::1`, `localhost`). Only the preview's own tunnel reaches the port the user picked for that preview, and only while the preview is open; no task lets a tunnel reach a non-loopback host, and neither the general tunnel factory nor `LoopbackTarget`'s host rules change.
- The preview WebView is isolated: no `addJavascriptInterface` or any other bridge into the app; no file or content access; no geolocation, camera, microphone, file chooser, downloads, pop-up windows or saved passwords; its own cookies, storage and cache, all cleared when the preview closes; no access to credentials, keys, the opencode password or the `SecretStore`. Navigation stays on the preview origin; any other `http(s)` link opens outside the app only after a confirmation that shows its full address, and every other scheme (`file:`, `content:`, `intent:`, `javascript:` and the rest) is refused. Requests the page makes off the preview origin are refused, never fetched by the phone.
- Every new user-facing string exists in English and Turkish (`strings_preview_<screen>.xml` under `values/` and `values-tr/`, key prefix `preview_<screen>_`).
- The transport is decided in P13.1 (D9). Text marked "(a)" or "(b)" applies only when that option is chosen; P13.1 strikes the other one.

**G1**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P13.1 | Preview transport decision `[U]` (D9) | P12.10 | `docs/dev-setup/preview-transport.md`, `docs/PHASES.md` (D9 row, "Security decisions" and the P13 rows only) | The doc compares (a) no local port: the WebView's requests are intercepted (`shouldInterceptRequest`) and sent through the tunnel; the security model is unchanged; WebSocket hot reload (Vite/webpack HMR) does not work and the user taps reload; requests with a body (POST/PUT from forms or `fetch`) cannot be forwarded, because the WebView does not hand their body over without a JavaScript bridge, with (b) a temporary HTTP bridge bound to `127.0.0.1` on the phone on a random port, guarded by a random per-session secret of at least 128 bits, listening only while the preview screen is open; HMR and request bodies work; it is a documented exception to "the phone opens no local port". For each option: how a request travels, what works, what the page can reach, what changes in `docs/SECURITY-MODEL*.md`. The user's choice and its date are recorded in D9; the unchosen option's text in P13.10, P13.13, P13.17, P13.18 and P13.20 is struck; if (b) is chosen, "Security decisions" names the exception | `LOCAL` |

**G2 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P13.2 | `preview` modules | P0.4 | `settings.gradle.kts` (the two module lines), `feature/preview/logic/build.gradle.kts`, `feature/preview/ui/build.gradle.kts`, `feature/preview/ui/src/main/AndroidManifest.xml`, `build-logic/src/test/…/buildlogic/ModuleMap.kt`, `build-logic/src/test/…/buildlogic/JvmModuleRulesTest.kt` (the module count only), `docs/PHASES.md` (module map and this row) | `:feature:preview:logic` applies `phopencode.feature.logic` and depends on `:core:remote`; `:feature:preview:ui` applies `phopencode.feature.ui`; `./gradlew jvmCheck` runs `:feature:preview:logic:jvmCheck` without an SDK and skips the UI module; an Android dependency in the logic module fails its build; `check_boundaries.py` treats it as a JVM module; `./gradlew functionalTest` passes; the module map says 34 modules and lists `preview`; no new catalog entry | `PI` |
| P13.3 | Tunnel pinned to one loopback port | P3.5, P3.11 | `core/ssh/…/api/SshConnector.kt` (the new `SshSession` member only), `core/ssh/…/tunnel/`, `core/ssh/…/connect/SshjSession.kt`, `core/ssh/…/connect/SessionFeatures.kt`, their tests, `core/testing/…/ssh/FakeSsh.kt`, `core/testing/…/contract/SshContracts.kt` (pinned tunnel cases), `docs/PHASES.md` (this row) | `SshSession.openLoopbackTunnel(port)` gives an `AutoCloseable` tunnel whose `SocketFactory` reaches only `127.0.0.1`, `::1` or `localhost` on that port; another port, or any non-loopback host (`10.0.0.1`, `192.168.1.10`, a name other than `localhost`), is refused before a channel opens; a port outside 1..65535 is refused at creation; no local port is bound or listened on; closing the tunnel closes its open sockets and refuses new ones; closing the session closes the tunnel; `socketFactory()` and `LoopbackTarget`'s host rules are unchanged and their existing tests pass untouched; tests against the embedded MINA server and the fake's contract | `PI` |
| P13.4 | Listening ports on the server | P3.2 | `core/remote/…/preview/` and its tests | Runs the fixed command `ss -ltnH` through `RemoteExec`, with no `sudo`, no `kill` and no variable part; when `ss` is missing it reads `/proc/net/tcp` and `/proc/net/tcp6` (state `0A`); when neither works the result says unsupported. Parses IPv4, IPv6, `*`, `0.0.0.0`, `[::]`, `[::ffff:127.0.0.1]` and `%lo` scope samples; keeps the ports reachable on loopback (bound to a loopback or wildcard address), drops ones bound only to another address, removes duplicates and sorts them; marks the opencode server's port; caps the output it reads and has a timeout; a failed command maps to a typed error without host names or paths | `PI` |

**G3 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P13.5 | `preview` contract | P13.1, P13.2, P1.10 | `feature/preview/logic/…/contract/`, `feature/preview/ui/…/PreviewGraph.kt`, `feature/preview/ui/…/PreviewModule.kt`, screen stubs with their empty `strings_preview_ports.xml` and `strings_preview_page.xml` pairs, `core/navigation/…/PreviewRoute.kt` and its serialization test, `app/…/navigation/AppNavHost.kt` (the `previewGraph()` call only), `app/…/di/AppModules.kt` (the preview module only), `app/build.gradle.kts` (the `:feature:preview:ui` dependency only), `app/src/test/…/navigation/AllRoutes.kt`, `app/src/test/…/di/AppModulesTest.kt` (the feature module count only), `core/navigation/src/test/…/RouteTest.kt` and `RouteSamples.kt` (the preview entries only), `docs/PHASES.md` (this row) | Contract outputs complete for two screens: `PreviewRoute.Ports` (pick a port) and `PreviewRoute.Page(port: Int)`; the service ports (`PreviewPortsSource`, `PreviewTunnelSource`) and the transport interface of the chosen option are defined in the contract; the state types cover page state, console entries and viewport mode; the app's navigation and Koin verification tests pass with both routes | `PI` |
| P13.6 | Preview tunnel from the connection manager | P13.3, P3.9 | `core/remote/…/connection/ConnectionManager.kt` (preview tunnel only) and its tests, `docs/PHASES.md` (this row) | Opens a pinned tunnel (P13.3) on the current session for a given port; without a connection it fails with NotConnected; the opencode server's port is refused; a dropped or closed connection closes every preview tunnel; after a reconnect a new tunnel opens on the new session; the manager's other states and tests are unchanged | `PI` |

**G4 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P13.7 | Wire the preview services | P13.4, P13.5, P13.6 | `feature/preview/logic/…/service/`, `feature/preview/ui/…/PreviewModule.kt`, their tests | The contract's ports reach the connected server's port listing and preview tunnel; no server means NotConnected; every error of P13.4 and P13.6 maps to a contract error | `PI` |
| P13.8 | Port picker logic | P13.5 | `feature/preview/logic/…/ports/` | Lists the server's listening ports with the opencode port marked and not openable; refresh; manual entry accepts only 1..65535 and opens `PreviewRoute.Page(port)`; an empty list explains that the user or opencode must start the dev server; NotConnected, unsupported and failed states; no command other than the listing is run | `PI` |
| P13.9 | Port picker screen | P13.5 | `feature/preview/ui/…/ports/`, `strings_preview_ports.xml` (EN and TR) | List of ports with the opencode one shown disabled; manual port field with a numeric keyboard and inline validation; refresh; empty, loading, NotConnected and error states; 48 dp targets; TR/EN parity; screen tests in both languages | `CI` |
| P13.10 | Preview transport | P13.1, P13.5 | `feature/preview/logic/…/transport/` and its tests | Both options: requests reach the dev server through the pinned tunnel with `Host: localhost:<port>`, with `Origin` and `Referer` on the preview origin rewritten the same way; `Location` headers naming `localhost`, `127.0.0.1` or `[::1]` on that port map back to the preview origin; every page response carries an added `Content-Security-Policy` that limits `connect-src` to the preview origin, so the page's WebSockets cannot leave it; limits on response size and header count; an unreachable port (channel open refused) is a typed "nothing listens" error. ~~(a): GET, HEAD and OPTIONS are forwarded; a request that needs a body gets a 501 with a typed reason; cookies round-trip through the preview's cookie store; a test asserts that no local port is opened.~~ (b): a `ServerSocket` bound to `127.0.0.1` only, on a random port, created on open and closed on close; every connection must present the per-session secret (a random value of at least 128 bits, given once in the first URL and then held in an `HttpOnly`, `SameSite=Strict` cookie) or gets 403 and is closed before any byte reaches the tunnel; the secret is compared in constant time and never logged; HTTP/1.1 heads are parsed and bodies relayed by `Content-Length` or chunked encoding; a 101 upgrade switches the connection to a raw relay so HMR works; a second preview gets a new port and a new secret; tests prove that a connection without the secret, with a wrong secret and after close is refused | `PI` |

**G5 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P13.11 | Preview page logic | P13.5 | `feature/preview/logic/…/page/` | States: opening, loaded, load error (HTTP status of the main frame, network error, nothing listens on the port), connection lost, closed; reload; the address bar takes a path on the preview origin only and normalizes it; the navigation policy keeps the preview origin, asks before opening another `http(s)` address outside the app and refuses every other scheme; a dropped SSH connection moves to connection lost without retrying on its own, and a reload after the reconnect opens a new tunnel; closing releases the tunnel and asks the screen to clear the WebView's data | `PI` |
| P13.12 | Console logic | P13.5 | `feature/preview/logic/…/console/` | Collects console messages (level, text, source, line), main-frame and sub-resource load errors, HTTP errors and requests refused off the origin; a ring of at most 500 entries, each text cut at 4 KiB; filter by level; clear; an error count for the badge; entries live in memory only, are never logged or written to disk, and are dropped when the preview closes | `PI` |
| P13.13 | Preview screen with an isolated WebView | P13.5, P13.10 | `feature/preview/ui/…/page/`, `strings_preview_page.xml` (EN and TR), `feature/preview/ui/…/PreviewModule.kt` (the bridge binding only) | One factory sets the WebView up: JavaScript on, no `addJavascriptInterface`, `allowFileAccess`, `allowContentAccess` and file-URL access off, mixed content never allowed, geolocation off, permission requests (camera, microphone) denied, file chooser and downloads refused, `setSupportMultipleWindows(false)`, form and password saving off, HTTP auth requests cancelled, TLS errors cancelled, web contents debugging off in release; off-origin requests are refused in `shouldInterceptRequest` and reported to the console; leaving the screen clears cookies, web storage, cache, history and form data and destroys the WebView; reload button and pull to refresh; load error, nothing-listens and connection-lost states with a reload action; another `http(s)` address opens outside the app only after `ConfirmDialog` shows it in full; ~~(a): every request is answered by the transport;~~ (b): the WebView loads the bridge URL and the bridge closes when the screen leaves; `network_security_config.xml` is unchanged; no new dependency; `PreviewBridgeFactory` in `PreviewModule.kt` is bound to the P13.10 bridge; instrumented tests check each setting and the data clearing; TR/EN parity | `EMU` |

**G6 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P13.14 | Console panel | P13.12, P13.13 | `feature/preview/ui/…/page/console/`, `strings_preview_console.xml` (EN and TR), `feature/preview/logic/…/page/DefaultPagePresenter.kt` (handling `Report`, `FilterConsole` and `ClearConsole` only) and `DefaultPagePresenterTest.kt` (console tests only), `feature/preview/ui/…/page/PageScreen.kt` (the console button and panel only) and `PageScreenBehaviorTest.kt` (console tests only), `feature/preview/logic/…/console/ConsoleEntries.kt` (stripping the bridge secret only) and its test `ConsoleSecretTest.kt`, `docs/PHASES.md` (this row) | A collapsible panel over the bottom of the page, fed by `onConsoleMessage` and the load-error callbacks; level icon and colour, source and line; level filter; clear; the toolbar button shows the error count; text is selectable and never sent anywhere; TalkBack reads level and text; 48 dp targets; screen tests in both languages | `CI` |
| P13.15 | Mobile and desktop viewport | P13.11, P13.13 | `feature/preview/logic/…/viewport/`, `feature/preview/ui/…/page/viewport/`, `strings_preview_viewport.xml` (EN and TR), their tests, `feature/preview/logic/…/page/DefaultPagePresenter.kt` (SetViewport only), `feature/preview/logic/…/page/DefaultPagePresenterTest.kt` (the viewport tests and the runtime-built test secret only), `feature/preview/ui/…/page/PageScreen.kt` (the toggle in the top bar only), `feature/preview/ui/…/page/PageScreenBehaviorTest.kt` (the toggle's tests only), `feature/preview/ui/…/page/PreviewWebHolder.kt` (applying the viewport before each load only), `docs/PHASES.md` (this row) | A toolbar toggle (named in TR/EN, its state exposed to accessibility) switches between mobile (the WebView's default user agent and viewport) and desktop (a user agent without `Mobile` and `Android`, wide viewport, overview mode, zoom on) and reloads the page; the choice holds across rotation while the preview is open and resets when it closes; logic and screen tests | `CI` |
| P13.16 | Preview entry points | P13.5, P9.30 | `feature/chat/logic/…/interaction/contract/ActionsContract.kt` (OpenPreview only), `feature/chat/logic/…/actions/`, `feature/chat/ui/…/actions/SessionActionsMenu.kt`, `feature/chat/ui/…/ChatGraph.kt`, `strings_chat_actions.xml`, `feature/sessions/logic/…/contract/SessionListContract.kt` (OpenPreview only), `feature/sessions/logic/…/list/`, `feature/sessions/ui/…/list/`, `feature/sessions/ui/…/SessionsGraph.kt`, `strings_sessions_list.xml` (EN and TR), their tests | The chat's session action menu and the session list's top bar menu have "Live preview", which opens `PreviewRoute.Ports` through `ActionsEvent.OpenPreview` and `SessionListEvent.OpenPreview`; disabled while not connected; navigation only through `core/navigation` routes; boundary and string checks pass; logic, screen and graph tests | `CI` |
| P13.17 | Release audit knows the preview | P13.10, P13.13, P12.8 | `scripts/audit_release.py`, `scripts/tests/test_audit_release.py`, `scripts/tests/test_check_boundaries.py` (the module count only), `docs/PHASES.md` (this row) | `NETWORK_CODE` lists the preview transport and the preview screen's WebView with a reason; `LINK_OPENERS` lists the preview's external-link confirmation; a WebView anywhere else still fails the audit; (b): a `ServerSocket` is allowed only in the bridge file, and the audit fails if it binds anything other than the loopback address; each new rule is tested with a faulty sample; `python3 scripts/audit_release.py` passes on the branch, including P13.4's `core/remote/…/preview/ListenTable.kt` (`java.net.InetAddress` used only to parse address literals, never to look a name up) and the address samples in `ListenTableTest.kt`, each allowed with a reason, without weakening the rules for any other file | `PY` |
| P13.21 | Bridge hardening | P13.10, P13.13 | `feature/preview/logic/…/transport/` and its tests, `feature/preview/logic/…/contract/PreviewBridge.kt` (KDoc only), `docs/PHASES.md` (this row and the "Extra" row's task range only) | The WebView does not call `shouldInterceptRequest` again when an allowed sub-resource is redirected, so the `Content-Security-Policy` the bridge adds to every response, its own answers included, now keeps every fetch directive on the preview origin: `default-src` the origin, `data:` and `blob:`; `script-src` the same plus `'unsafe-inline'` and `'unsafe-eval'`; `style-src` the same plus `'unsafe-inline'`; `connect-src` the origin over http and ws; `form-action` the origin; no source off the origin; the page's own policy is passed through unchanged; tests pin the exact header, that it names no off-origin source, that WebSockets on the origin stay allowed, that a page's own policy is kept and that a response with an off-origin `Location` still carries it; the test that a connection after close is refused checks the bridge's own server socket (closed, accepts nothing, accept thread ended) and the tunnel instead of connecting to a freed port another process may reuse | `PI` |

**G7 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P13.18 | Security model for the preview | P13.13, P13.17 | `docs/SECURITY-MODEL.md`, `docs/SECURITY-MODEL.tr.md` | A "Live preview" section in both languages, with the same heading levels: the app connects only to a loopback port the user picks and never starts or stops the dev server; the WebView's isolation (no bridge, no file or content access, own data cleared on close, no credentials); off-origin requests refused and the added `Content-Security-Policy`; external links only after confirmation; what a hostile page on your own server can and cannot do; ~~(a): the phone still opens no local port;~~ (b): the bridge is the one exception, on `127.0.0.1`, guarded by a per-session secret, only while the screen is open, and "In short" and "What goes over the network" say so; `test_user_docs.py` passes | `PY` |
| P13.19 | User docs for the preview | P13.14, P13.15, P13.16 | `docs/INSTALL.md`, `docs/INSTALL.tr.md`, `README.md`, `README.tr.md`, `CHANGELOG.md`, `scripts/tests/test_changelog.py`, `scripts/tests/test_user_docs.py` (only if a new section needs it) | INSTALL (EN, TR): starting the dev server yourself on `127.0.0.1`, opening the preview, the port list, reload, console, viewport, the limits of the chosen option, troubleshooting "nothing listens on this port"; "What the app does on your server" names the read-only port listing; the READMEs list the feature and `feature/preview` in the project structure; `CHANGELOG.md` gets an `## [Unreleased]` section with the preview under "Added" and the version stays 0.1.0; `test_changelog.py` accepts one leading `## [Unreleased]` heading and still checks every version entry; all doc tests pass | `PY` |
| P13.20 | Preview end-to-end tests | P13.13, P13.14, P13.15, P13.16, P12.7 | `app/src/androidTest/…/e2e/preview/`, `.github/workflows/emulator.yml` (the preview fixture step; the job `env` for `PREVIEW_PORT` only; the sshd step for the preview's `PermitOpen` entry and the `connected-tests.sh` arguments only: `previewPort`, and `notPackage` for the preview tests on releaseCheck), `.github/fixtures/preview/`, `docs/PHASES.md` (this row) | On the runner a static page is served by `python3 -m http.server --bind 127.0.0.1` beside sshd; the test connects, finds the port in the list, opens the preview and sees the page's title; a `console.log` of the page appears in the console panel; an off-origin link asks for confirmation and a refused off-origin request is logged; the desktop toggle changes `navigator.userAgent`; a value stored in `localStorage` is gone after the preview is closed and opened again; a dropped connection shows connection lost and a reload after the reconnect works; (b): a connection to the bridge port without the secret gets 403, and the port is closed after leaving the screen | `EMU` |
| P13.22 | Preview WebRTC and DNS-prefetch hardening | P13.13, P13.20, P13.21 | `feature/preview/ui/…/page/` (main, test, androidTest), `strings_preview_page.xml` (EN and TR), `feature/preview/ui/build.gradle.kts`, `gradle/libs.versions.toml` (the `androidx-webkit` version and library entry only), `feature/preview/logic/…/transport/HeadRewriter.kt` and its tests, `app/src/androidTest/…/e2e/preview/`, `.github/fixtures/preview/`, `docs/SECURITY-MODEL.md` and `docs/SECURITY-MODEL.tr.md` (the Live preview section only), `THIRD_PARTY_NOTICES.md`, `feature/settings/ui/…/licenses/ThirdPartyLibraries.kt` and `feature/settings/ui/src/test/resources/licenses/release-runtime-classpath.txt` (the androidx.webkit entry only), `docs/PHASES.md` (this row and the "Extra" row's task range only) | WebRTC is taken out of every frame of the preview WebView before page scripts run: a document start script (androidx.webkit `WebViewCompat.addDocumentStartJavaScript`, origin rules covering every frame) defines `RTCPeerConnection`, `webkitRTCPeerConnection`, `RTCDataChannel`, `RTCSessionDescription`, `RTCIceCandidate`, `RTCRtpSender`, `RTCRtpReceiver`, `RTCRtpTransceiver`, `RTCCertificate` and similar constructors that can start ICE gathering as `undefined`, non-configurable and non-writable; it is registered once per WebView, before the first `loadUrl`; fail closed: without `WebViewFeature.DOCUMENT_START_SCRIPT` the page is not loaded and a `preview_page_` string (EN and TR) says the system WebView is too old; Robolectric tests pin the script text, the order and the unsupported path; `HeadRewriter` adds `X-DNS-Prefetch-Control: off` to every response, the bridge's own answers included, replacing the page's value, pinned by JVM tests; the e2e test asserts `typeof RTCPeerConnection === "undefined"` in the top frame, an iframe from the preview origin and a script-created `about:blank` iframe read through `contentWindow`, and that assigning or deleting `window.RTCPeerConnection` does not restore it; "Known limits" in the security model (EN and TR) says what is blocked, what may remain and that only the emulator tests check it | `EMU` |

**G8**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P13.23 | First-run flags in settings | P4.2 | `core/storage-api/…/SettingsRepository.kt`, `core/storage/…/repo/DataStoreSettingsRepository.kt` (its Preferences keys and their reading and writing live in this file), `core/testing/…/storage/FakeStorage.kt` (the settings fake only), `core/testing/…/contract/StorageContracts.kt` (the settings cases only), their tests, `app/src/test/…/ThemeSettingsFake.kt` (only to implement the new members), `feature/settings/logic/src/test/…/prefs/DefaultPreferencesPresenterTest.kt`, `feature/settings/logic/src/test/…/contract/PresenterStubsTest.kt` and `feature/settings/ui/src/test/…/SettingsModuleTest.kt` (the two new overrides only), `docs/PHASES.md` (this row) | `AppSettings` gains `guideSeen: Boolean = false` and `previewNoticeAccepted: Boolean = false`; `SettingsRepository` gains `markGuideSeen()` and `acceptPreviewNotice()`; both values persist across a restart of the repository; a settings file written before the change reads as both false; `deleteAllData()` resets both to false; the fake follows the same contract; the existing settings tests pass unchanged | `CI` |

**G9**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P13.24 | Live preview first-visit notice | P13.9, P13.23 | `feature/preview/logic/…/notice/` and its tests, `feature/preview/logic/…/contract/` (the notice types only), `feature/preview/ui/…/notice/`, `feature/preview/ui/…/ports/PortsScreen.kt` (showing the notice only) and its tests (the notice tests only), `feature/preview/ui/…/PreviewModule.kt` (the notice binding only), `feature/preview/ui/src/test/…/PreviewGraphTest.kt`, `feature/preview/ui/src/test/…/ScreenStubsTest.kt` and the port picker's screen tests and their helpers under `feature/preview/ui/src/test/…/ports/` (the notice setup only), `strings_preview_notice.xml` (EN and TR), `docs/PHASES.md` (this row) | The first time the port picker (`PreviewRoute.Ports`) opens while `previewNoticeAccepted` is false, a dialog appears before the port list can be used; calm tone: an information icon, neutral colours, no "danger" or "warning" wording, no red; a short title and a few short points: start the dev server yourself on `127.0.0.1` or `localhost`, not `0.0.0.0`, so it is not exposed on the server's network; open only projects you trust, since the page's JavaScript runs on the phone (isolated from the app's keys and passwords); do not sign in to real accounts or type real passwords, tokens or personal data into the preview page; check the full address before confirming an outside link; the app never starts or stops your dev server, and the preview's data is cleared when you leave it; "I have read and understood" calls `acceptPreviewNotice()` and the dialog never appears again, including after the app restarts; "Not now" (and back) leaves the preview without accepting, so the dialog appears on the next visit; tapping outside does not dismiss it; the text scrolls on small screens; TalkBack reads the title and the points; 48 dp targets; TR/EN parity; logic tests (`PI`) and screen tests in both languages | `CI` |

`CP13`: push, CI and emulator green, `PHONE`: preview a real dev server, change a file through opencode and see the change after a reload (with (b), through hot reload).

### P14: First-run guide

Planned for a release after v0.1.0. A short guide opens by itself the first time the app is launched and teaches how to use it: what to set up on the server, how to add a server, and how to work with sessions, files, Git, notifications and the live preview. Once skipped or finished it never opens by itself again, and it can be reopened from Settings at any time. No new module; nothing changes on the server.

**G1**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P14.1 | First-run guide | P13.23 | `core/navigation/…/SettingsRoute.kt` (the `Guide` entry only), `core/navigation/src/test/…/RouteTest.kt` and `RouteSamples.kt` (the guide entry only), `app/src/test/…/navigation/AllRoutes.kt`, `app/…/navigation/AppNavHost.kt` and `app/…/MainActivity.kt` (the first-launch redirect only) and their tests, `feature/settings/logic/…/guide/`, `feature/settings/logic/…/contract/` (the guide types only), `feature/settings/ui/…/guide/`, `feature/settings/ui/…/SettingsGraph.kt`, `feature/settings/ui/…/SettingsModule.kt`, `feature/settings/ui/…/prefs/` (the "Usage guide" entry only), `feature/settings/logic/…/prefs/` and `contract/PreferencesContract.kt` (opening the guide only), `strings_settings_guide.xml` and `strings_settings_prefs.xml` (EN and TR; in prefs the guide entry only), their tests, `docs/PHASES.md` (this row) | On first launch, while `guideSeen` is false, the app opens `SettingsRoute.Guide` above the server list; a pager of short pages, each with a title, a few lines and an icon: welcome (what the app does); on your server (install opencode; `opencode serve` runs on loopback with a password, started by the app when none runs, as `docs/INSTALL.md` says, or by you; the app reaches it through SSH and opens no port on the server); add a server (address, SSH user, key or password, checking the host key fingerprint on the first connection); sessions and chat (choose a project folder, start a session, answer questions and permission requests); files and Git; notifications through ntfy (optional); live preview (start the dev server yourself on `127.0.0.1`, open it from the session menu); done (the guide stays under Settings); a page indicator, Back, Next, Skip on every page and Start on the last; Skip and Start call `markGuideSeen()` and land on the server list, and the guide never opens by itself again; Settings has a "Usage guide" entry that opens it at any time; the text matches `docs/INSTALL.md` and the real screens and holds no server address, key or topic; the text scrolls on small screens; TalkBack reads each page and the page position; 48 dp targets; TR/EN parity; logic tests (`PI`), navigation tests and screen tests in both languages | `CI` |

**G2 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P14.2 | Docs for the guide and the preview notice | P13.24, P14.1 | `docs/INSTALL.md`, `docs/INSTALL.tr.md`, `README.md`, `README.tr.md` (the feature list only), `CHANGELOG.md` (the `## [Unreleased]` section only), `docs/PHASES.md` (this row) | INSTALL (EN, TR) mentions the first-run guide, where to reopen it, and the live preview notice and its points; the READMEs list the guide; the `CHANGELOG.md` Unreleased "Added" list names both; the version stays 0.1.0; all doc tests pass | `PY` |
| P14.3 | Emulator tests skip the first-run guide and the preview notice | P13.24, P14.1 | `app/src/androidTest/…/e2e/` (including `e2e/preview/`), `docs/PHASES.md` (this row and the counts it changes only) | Before an end-to-end test launches the activity, one shared rule marks the guide seen and the preview notice accepted through the app's `SettingsRepository` from Koin and waits for the write; a test that deletes all data sets both again before the activity is launched again and in its tear-down; no existing assertion is weakened; on a fresh store a launch shows the guide above the server list, Skip lands on the server list and a relaunch does not show it; with the notice not accepted the port picker shows it, "Not now" leaves and the next visit shows it again, "I have read and understood" hides it and a later visit does not show it; elements are found by the guide's and the notice's test tags | `EMU` |

`CP14`: push, CI green, `PHONE`: a fresh install shows the guide; Skip and Start each end it for good; the live preview shows the notice once.

### P15: Full code audit

The whole project is audited for bugs and security problems, module by module or in smaller parts of a module, with both relays: `reviewer` (GPT) looks for real bugs and `security` (GLM) for security problems in the code committed at HEAD, not in a change set. A chunk that is too large for a relay is split and sent again. Each finding is checked against the code, and the real ones become later P15 fix tasks, each with its own tests. No new module; nothing changes on the server.

The verified finding list (IDs such as `A05-2`) lives outside the repository, since it describes weaknesses before they are fixed. Only the findings planned below are fixed; rejected ones (`FALSE`, and `PARTLY` ones not planned here) are left as they are.

**G1**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P15.1 | Whole-code audit mode for the relay scripts | P14.3 | `.claude/scripts/run-review.sh`, `.claude/scripts/run-security.sh`, `.claude/scripts/lib-verdict.sh`, `.claude/agents/reviewer.md` and `.claude/agents/security.md` (the scope only), `scripts/tests/test_relay_audit.py`, `docs/PHASES.md` (this section and the summary counts) | Both scripts accept `--paths P [P ...]`, repeatable, alongside `--dir`, and give the model the whole committed text of the files tracked at HEAD under those paths, with line numbers; untracked, ignored and uncommitted files, symlinks and binary files are never included, and in an audit the security auditor's readable copy holds only files committed at HEAD; the audit prompts ask for real bugs (`run-review.sh`) and for security problems (`run-security.sh`) in existing code; the output contract and exit codes are unchanged; no matching text file exits 3 and a selection over the size cap exits 4, both before any model call; `--print-input` prints the assembled input and exits 0 without calling a model; existing modes behave as before; `security` passes an optional `Scope:` line; the wrapper guard is unchanged and allows the audit commands; tests run with `python3 -m unittest discover -s scripts/tests` and call no model | `PY` |

**G2 (parallel)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P15.2 | Deep tool input is pinned as safe (A05-2, closed as not reproducible) | P15.1 | `core/api-http/src/test/…/message/WireValuesDepthTest.kt` (new), `core/api-http/src/test/…/event/decode/` (a deep-input test only), `docs/PHASES.md` (this row) | A05-2 (a deeply nested tool `input` or part `metadata` overflowing the stack in the recursive `JsonElement.toDataValue()`) was closed as not reproducible: kotlinx-serialization-json rejects nesting beyond its default depth limit (`JsonConfiguration.maxNestingDepth`, 400 in 1.12.0, which `ApiJson` keeps) while parsing, before the converter runs, so no `StackOverflowError` is reachable and no production code changes. The task adds tests that pin this: `WireValuesDepthTest` checks that the parser depth limit stays small enough for the recursive converter (it maps a value at the limit) and rejects deeper arrays and objects; a message list whose tool part's `input` or a part's `metadata` is nested 100,000 levels deep, or one level past the limit, as arrays and as objects, ends as `ApiError.MalformedResponse` and no `Error` escapes; tool input at a realistic depth (50) maps exactly as before (numbers exact, field order kept) and the other messages load; `DeepInputEventTest` checks that an event carrying the same deep input ends as `DecodeResult.Malformed`, not an `Error`, and that realistic depth still decodes. If a library upgrade drops or raises the parser limit, the tests named `parser depth limit` fail first and the converter needs its own depth cap; the existing message and event tests pass unchanged | `PI` |
| P15.3 | Progress follows the reconnect after an accepted host key change (A08-4) | P15.1 | `feature/connect/logic/…/progress/DefaultProgressPresenter.kt`, `feature/connect/logic/src/test/…/progress/DefaultProgressPresenterTest.kt` and `ProgressFixture.kt`, `docs/PHASES.md` (this row) | Test first: after `ConnectionError.HostKeyChanged` the progress presenter keeps observing the manager while it still owns the connect; when the host key screen accepts the new key (`ConnectionManager.acceptChangedHostKey`, which connects again), the error and its actions clear, the steps of that reconnect show, and `ProgressEvent.Connected` is sent exactly once when it stands; a failure of that reconnect shows its own error; `ProgressIntent.Retry` while that reconnect runs starts no second `connect` (the fake manager counts calls), and Retry while the key is still unaccepted connects once, as before; Cancel, leaving the screen and a newer presenter taking over behave as the class comment says, with no extra disconnect; no address, host or fingerprint in the state or its `toString` | `PI` |
| P15.4 | An accepted compaction is held until its event (A22-1) | P15.1 | `feature/chat/logic/…/actions/DefaultActionsPresenter.kt`, `feature/chat/logic/src/test/…/actions/DefaultActionsPresenterTest.kt`, `docs/PHASES.md` (this row) | Test first: the server answers `compact` while the sync holds neither the returned inbox item nor its message and the session is idle; today `compacting` drops at once and a second Compact is sent; after the fix `ActionsState.compacting` stays true, and a Request or Confirm of Compact sends nothing, until the compaction is seen in the sync (inbox item or `Message.Compaction`) and then ends as today (`completed` or `failed`, or idle after busy), or until a terminal state: the session was seen busy and then idle, a resync of the loaded session holds no trace of it, or the chat is no longer live; so it never holds forever; the event arriving before the answer behaves as today; fork and new session are unaffected; the state's `toString` prints no message ID | `PI` |
| P15.5 | The catalog drops the old server's lists when a read after a connection change fails (A26-1, A26-2) | P15.1 | `feature/catalog/logic/…/skills/DefaultSkillsPresenter.kt`, `feature/catalog/logic/…/skills/DefaultSkillCatalog.kt`, `feature/catalog/logic/…/registry/DefaultRegistryPresenter.kt`, `feature/catalog/logic/…/registry/DefaultRegistryCatalog.kt`, `feature/catalog/logic/…/contract/CatalogPorts.kt` (telling which generation a result or failure belongs to, only), their tests under `feature/catalog/logic/src/test/…/skills/` and `…/registry/`, `docs/PHASES.md` (this row) | Test first, with the fake `CatalogConnection`: lists read on generation 1, then a Refresh or Reload whose read on generation 2 fails, today keep generation 1's skills, commands, agents, models, providers and default model; after the fix the presenters learn which generation each result or failure belongs to, and a failed read on another generation than the one the shown data came from clears that data (the skill list and the search's `shown`; the tab's items, and for models also `providers` and `defaultModel`) and shows the error; a failure on the same generation, or with no connection standing, keeps the data as today; a success on the new generation replaces it as today; the presenters' constructors stay as they are, so `CatalogModule` does not change; no skill text, query or model name is logged | `PI` |
| P15.6 | Tooling fixes from the audit (A11-1 to A11-5, relay script path) | P15.1 | `.claude/hooks/guard.py`, `.claude/scripts/lib-verdict.sh`, `.claude/scripts/wrapper-guard.sh` (only if the guard route is chosen), `.claude/agents/orchestrator.md` (the merge steps only), `.claude/agents/reviewer.md` and `.claude/agents/security.md` (the command line only), `scripts/tests/test_guard.py` (new), `scripts/tests/test_wrapper_guard.py` (new), `scripts/tests/test_relay_audit.py` (the index case only), `docs/PHASES.md` (this row) | Tests first, with no model call: `guard.py` checks the body of an unquoted heredoc (`<<EOF`, `<<-EOF`) for `$(...)` and backticks like any other command text, while a quoted heredoc (`<<'EOF'`) stays literal; a `git` command with `--git-dir`, `--work-tree` or a `GIT_DIR=`/`GIT_WORK_TREE=` prefix runs the secret scan on the repository and tree it names, or is denied; a `cd` inside `( ... )` does not change the directory the guard assumes after the subshell; the commands allowed today stay allowed; `lib-verdict.sh` reviews what a commit would take: staged changes that differ from the work tree are included (the index diff and the work tree diff) or the run refuses with a clear message, so a staged-then-reverted edit is never missed; `orchestrator.md` says a coder's conflict resolution that changes code goes through `reviewer` and `security` again before the merge; the reviewer and security relays are never blocked for calling their script by absolute path: the safer option is chosen and written down (relay instructions that name only the relative `.claude/scripts/<script>` path, or `wrapper-guard.sh` also accepting the absolute path of that same script inside the project, never another script or path), and `test_wrapper_guard.py` proves which commands pass and which are blocked; `python3 -m unittest discover -s scripts/tests` passes. Chosen: the guard route, since the relay instructions already named only the relative path and relays still wrote the absolute one; `wrapper-guard.sh` accepts the absolute path of the same script in the project that holds the guard, as one exact string, and nothing else | `PY` |

**G3 (parallel, after G2)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P15.7 | A long chat error keeps the timeline on screen (A24-1) | P15.1 | `feature/chat/ui/…/status/StatusBanner.kt`, `feature/chat/ui/…/ChatScreen.kt` (the banner slot only), `strings_chat_status.xml` (EN and TR, only if strings change), `feature/chat/ui/src/test/…/status/` and `feature/chat/ui/src/test/…/ChatShortWindowTest.kt` (the banner cases only), `docs/PHASES.md` (this row) | Test first: with a loaded session and an error of several thousand characters, on a normal and on a short window, the banner's height is capped (a share of the window, named in the code) and the timeline keeps visible rows; the full text stays reachable, by scrolling inside the banner or through a "Show more"/"Show less" toggle, and the banner's actions (Retry and the rest) stay visible and tappable; the full-screen banner shown with no timeline still scrolls as before; TalkBack reads the full error text and the toggle's state; 48 dp targets; TR/EN parity for any new string; Robolectric screen tests in both languages. Chosen: scrolling inside the banner, no toggle: the failure strip grows with its text up to `FAILED_MAX_WINDOW_SHARE` (a fifth) of the window's height and the text scrolls inside it beyond that; the strip still merges the whole text for TalkBack; the failure strip has no buttons, so no new string or touch target; on a 320 dp window the timeline keeps at least a 48 dp row rather than its usual least height, as the top bar, the strip and the composer leave no more | `CI` |
| P15.8 | State `toString` prints no server text, answer or failure detail (A14-1, A22-3, A08-5) | P15.3, P15.4 | `core/session/…/reducer/SessionState.kt` (`toString` only), `core/session/src/test/…/reducer/SessionStateToStringTest.kt` (new), `feature/chat/logic/…/interaction/contract/FormContract.kt` (`FieldAnswer.YesNo` `toString` only), `feature/chat/logic/src/test/…/interaction/contract/InteractionContractTest.kt`, `feature/connect/logic/…/contract/FolderContract.kt` (`FolderState` `toString` only), `feature/connect/logic/src/test/…/contract/ContractTypesTest.kt`, `docs/PHASES.md` (this row) | Tests first, with marker values assembled at runtime: `SessionState` with `SessionStatus.Retrying(message = …)`, `SessionStatus.Failed(message = …)` or `SessionStatus.Unknown(raw = …)` prints the status kind and counts only, never the message or raw text; `FieldAnswer.YesNo(true)` and `YesNo(false)` print the same masked text (whether picked, never the answer), like `Text(***)`; `FolderState` with `debugDetail` and `debugFailure` set (a throwable whose message holds a marker address and path) prints neither the detail, the throwable's message nor the path and entries (counts and presence only); each class's KDoc says what it prints; nothing else about the classes changes | `PI` |
| P15.9 | One server start per profile at a time, and only reachable preview ports (A02-3, A02-6) | P15.1 | `core/remote/…/connection/ServerResolver.kt`, `core/remote/src/test/…/connection/ServerResolverTest.kt`, `core/remote/…/preview/ListenTable.kt`, `core/remote/src/test/…/preview/ListenTableTest.kt`, `core/remote/src/test/…/preview/ListeningPortListerTest.kt` (the 127.0.0.53 expectation only), `docs/PHASES.md` (this row) | Tests first, with fake `ServerTools` and `SecretStore`: two `resolve` calls for the same profile that both find no server run their start-and-store one after the other, under a lock per profile shared by every resolver in the process; the second looks for a server again once the first is done and uses the running one with the password stored for it, so the stored password always matches the server that runs; after a failed start the next call may start; different profiles do not wait for each other; cancellation releases the lock; `ListenTable` lists only ports bound to `127.0.0.1`, `::1` or a wildcard, so a port bound only to another 127/8 address (for example `127.0.0.53:53`) is not listed, from both the `ss` text and the `/proc/net` tables; the existing tests pass. Chosen: a waiting call looks again only when a start for the profile ended since its own lookup (a counter under the lock), so an uncontended start still makes one lookup; the old `ListenTable` cases that listed `127.0.0.53%lo:53` and `127.1.2.3` as reachable now expect them dropped, as this row requires | `PI` |
| P15.10 | Test cleanup never follows symlinks (`core/ssh`) | P15.1 | `core/ssh/src/test/…/sftp/read/SftpReaderTest.kt` (the tear-down only), other test helpers under `core/ssh/src/test/` with the same pattern (their cleanup only), `docs/PHASES.md` (this row) | First verify the finding: `SftpReaderTest.tearDown` runs `File.walkTopDown()` with `setReadable`/`setExecutable`, then `File.deleteRecursively()`, which may enter directory symlinks; a test that builds a temp tree holding a symlink to a directory outside it and runs the cleanup shows whether the outside directory's modes or files change. If real: the cleanup walks without following links (`Files.walkFileTree` without `FOLLOW_LINKS`, or `Path.deleteRecursively()`), restores modes only on real directories inside the temp folders and deletes links as links; the outside directory is untouched after cleanup; every other cleanup under `core/ssh/src/test` is checked for the same pattern and fixed the same way; no assertion is weakened; `./gradlew :core:ssh:test` passes. Verified real: with `root/to-victim` linking to a folder outside the temp folders, the old tear-down's `deleteRecursively()` deleted the files behind the link, and its `walkTopDown` followed the link so `setReadable`/`setExecutable` turned a `-w-------` file there into `rwx------`. `SftpReaderTest.tearDown` now deletes each temp folder with a small recursion that reads every entry with `NOFOLLOW_LINKS`: owner rwx goes back only on real folders, before they are listed, and links are deleted as links (`Files.walkFileTree` was not used because it opens a folder before `preVisitDirectory` can unlock it); the test `the tear-down leaves the target of a folder link untouched` checks that the outside folder's files and modes stay as they were. The other cleanups were checked: `TestSftpServer` and `WiringServer` use `Path.deleteRecursively()`, which does not follow links, and the `@TempDir` tests rely on JUnit's cleanup, which does not either, so they stay unchanged | `PI` |

**G4 (parallel, after G3)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P15.11 | The connect tests no longer race, so `jvmCheck` passes on master | P15.3, P15.9 | `feature/connect/logic/src/test/…/progress/` (`ProgressFixture.kt`, `DefaultProgressPresenterTest.kt`, `ProgressPresenterDebugDetailTest.kt`, and another test there only if the proof names it; their timing only), `core/remote/src/test/…/connection/ConnectionServerTest.kt` (the waits of the racing tests only), and only if a production seam is truly needed: `core/remote/…/connection/ConnectionManager.kt` (one optional constructor parameter for the scope the releases run on, defaulting to today's `RELEASES`, nothing else), `docs/PHASES.md` (this row) | Seen on 396043b with no change: `./gradlew jvmCheck` fails with 4 failures, all in `ProgressPresenterDebugDetailTest` (the 4 tests that connect expect an error and get `null`), while that class passes alone; `ConnectionServerTest."a disconnect between the accept's checks and the store call stops the replace"` (and once "a disconnect during a replace already in the store waits for it and does not reconnect") fails about 1 run in 3 alone at `assertTrue(disconnected.isCompleted)` after `runCurrent()`. First prove the cause and write it here: (1) the suspected one is that `DefaultProgressPresenter.connectLock` is a companion `Mutex` shared by every presenter in the test JVM, and `release()` (from `leave()` when a screen scope ends, or a Cancel) holds it while `ConnectionManager.disconnect()` waits under `NonCancellable` for the stopped run's job (on the test's `backgroundScope`) and for `Run.stop()`'s release on the real `Dispatchers.IO` scope `RELEASES`; a `DefaultProgressPresenterTest` case that ends with a connect still unfinished (for example at `HostApproval`) would leave the lock held after `runTest` tears down, once the test scheduler no longer runs, so a later connecting test in the same JVM waits for it forever; confirm or refute with a run of both classes together and a temporary, uncommitted check of the lock after each test; (2) run `./gradlew :feature:connect:logic:test` at 4accf26 (before P15.3) and at 62e4202 (P15.3) and record whether P15.3 introduced the failure; (3) for `ConnectionServerTest`, confirm that the disconnect's release runs on a real IO thread that `runCurrent()` does not wait for. Then fix the timing, preferring test-only changes: each presenter test ends its presenters and lets every release finish inside the test body (for example a fixture step that ends the screen scopes and waits, with a bounded real-time timeout, until the manager is idle and the lock is free), so no test leaves the lock held; the `ConnectionServerTest` cases wait for the disconnect with a bounded real-time wait (the test scheduler keeps running meanwhile) before the same `assertTrue(disconnected.isCompleted)`, and the `assertFalse(disconnected.isCompleted)` checks before the gate opens stay as they are. If a production seam is truly needed, it is only the optional release scope above, the app passes nothing new, and its behaviour stays the same. Also judge, from the code, whether in the app a presenter holding the process-wide `connectLock` while the release closes SSH resources on a real thread can block a later connect: the expected outcome is that the wait is bounded by the release (the manager's scope is real and the close does not wait on the lock), and if so a sentence in this row says so and the presenter does not change; if the release can wait without bound (a close with no timeout on a dead network), record it as a new finding for a later task and do not fix it here. No assertion is weakened, removed or given a looser value, and no test is disabled or retried; `./gradlew jvmCheck` passes twice in a row on the Pi, and `./gradlew :feature:connect:logic:test --tests '*ProgressPresenterDebugDetailTest' --rerun-tasks`, `./gradlew :feature:connect:logic:test --rerun-tasks` and `./gradlew :core:remote:test --tests '*ConnectionServerTest' --rerun-tasks` each pass 5 runs in a row. Proven: (1) confirmed: with a temporary check of `connectLock` after each test (`DefaultProgressPresenterTest` and `ProgressPresenterDebugDetailTest` run together on 63eba05), the lock was free after the first five tests, then `a submitted password is wiped once stored, while the connect still waits`, which ends with its connect at `HostApproval`, left it held, still held 3 s later, and every connecting test after it failed (39 of 54): its screen's cleanup, run only when `runTest` cancels `backgroundScope`, waits under the lock in `disconnect()` for the release on `RELEASES` and then resumes on the test's scheduler, which no longer runs; (2) at 4accf26 `:feature:connect:logic:test` passed and the same check found the lock free after all 39 tests of the class; at 62e4202 the module failed (`cancel disconnects and closes` without its `Close`, the same release wait inside one test), so P15.3, which made the first connect an attempt of its own (`launchAttempt`), brought the leak to light; the presenter and its tests did not change from 62e4202 to 63eba05; (3) confirmed: `disconnect()` joins the job `Run.stop()` launches on `RELEASES` (`Dispatchers.IO`); a temporary copy of the replace case run 300 times found the disconnect unfinished after `runCurrent()` 9 times, and all 9 finished within a bounded real-time wait. Fixed in the tests only: `runProgressTest` (in `ProgressFixture.kt`) wraps `runTest` for both presenter classes and, once the body returns or fails, ends every screen scope the test's fixtures made and waits, in real time with the test's scheduler running, at most `CLEANUP_WAIT` (10 s), until each scope's cleanup has finished, or fails; the cases that end a screen or Cancel and then check what the cleanup did wait the same way first (`awaitEnded` for the scope, `awaitEvent` for the Cancel's `Close`); the three `ConnectionServerTest` cases that check `assertTrue(disconnected.isCompleted)` after the gate opens (the two named and `a disconnect between the approval and the store call stops the approval`, which has the same wait) first wait for the disconnect for at most 10 s in real time; no production seam was needed. In the app, a presenter that holds `connectLock` while the release runs blocks a later connect only for as long as that release: the manager's scope is real, the release does not take the lock, and closing the SSH session is bounded (`SshjSession.close()` gives the channel closes a budget, the goodbye 500 ms, then closes the sockets), so the presenter does not change. Runs: the three single-class and module commands each passed 5 runs in a row; `./gradlew jvmCheck --rerun-tasks` passed 2 of 4 runs, and the two failures were only `core/ssh` `CallerThreadWriteTest` timeouts (its 10 s `runTest` limit under load), which P15.13 covers | `PI` |
| P15.12 | An assistant's answer can be copied, whole or in part (user request) | P15.7 | `feature/chat/logic/…/contract/TimelineItem.kt` (`AssistantText` only: a new `answer: String?`, masked in `toString`), `feature/chat/logic/…/timeline/TimelineItems.kt` (the `Message.Assistant` branch only), `feature/chat/logic/src/test/…/timeline/DefaultTimelinePresenterTest.kt` (the answer cases), `feature/chat/logic/src/test/…/contract/ContractTypesTest.kt` (the `toString` case), `feature/chat/ui/…/timeline/TimelineEntry.kt` (`AssistantEntry` only), `feature/chat/ui/…/timeline/TimelineTags.kt`, `feature/chat/ui/…/timeline/CopyText.kt` (new: the clipboard write and the short notice), `feature/chat/ui/…/actions/ActionsIcons.kt` (a Copy path), `feature/chat/ui/…/actions/ActionsTags.kt`, `feature/chat/ui/…/actions/MessageActions.kt` (a Copy button), `feature/chat/ui/…/ChatScreen.kt` (the `userActions` slot only, to pass the prompt's text), `strings_chat_timeline.xml` and `strings_chat_actions.xml` (EN and TR), `feature/chat/ui/src/test/…/timeline/` (`TimelineLanguageContract.kt`, `EnglishTimelineTest.kt`, `TurkishTimelineTest.kt`, `TimelineTestSupport.kt`, `TimelineUserActionsTest.kt`; the copy cases), `feature/chat/ui/src/test/…/actions/` (`ActionsLanguageContract.kt`, `EnglishActionsTest.kt`, `TurkishActionsTest.kt`; the copy case), `feature/chat/ui/src/test/…/AccessibilityAuditTest.kt` (only if the audit needs the new buttons), `docs/PHASES.md` (this row) | Found on 396043b: no screen in `feature/chat/ui` or `core/ui` writes to the clipboard or uses `SelectionContainer`; an assistant message gives one `TimelineItem.AssistantText` per text block, each its own lazy-list item drawn by `AssistantEntry` through `core/markdown`'s `MarkdownView`, with tool and reasoning cards between them; a prompt's long press already opens its `MessageActions`. Test first. Logic: `timelineItems` sets `AssistantText.answer` on the last text item of each finished `Message.Assistant` (`completedAt` set, or an `error`) to the text of all its text blocks in block order, each exactly as the server sent it (Markdown source, not trimmed), joined by one blank line (`"\n\n"`), blank blocks skipped; no tool output, tool input or reasoning; null on every other item, on a message with no non-blank text, and while the message streams; `toString` prints `answer=***` or `null`. Chosen for streaming: the Copy action is hidden until the message is finished, so a copy never silently misses the end. UI: under the item that carries `answer`, an icon button (`ActionsIcons.Copy`, 48 dp target, TalkBack label "Copy answer", a node of its own outside the merged "Assistant" text) puts exactly `answer` on the clipboard as plain text through `LocalClipboard`, as `ConnectGraph` does for the public key; on API 32 (Android 12L) and below a short "Copied" toast follows, on API 33 and above none, since the system shows its own confirmation (tests at `sdk = [26, 36]`, as the timeline's are). Each `AssistantEntry` body is wrapped in its own `SelectionContainer` (per list item, never around the `LazyColumn`), so a long press selects text in that block and the system toolbar copies part of it; tests show that a link tap inside a selectable answer still opens `MarkdownView`'s confirmation dialog, a swipe over the answer still scrolls the list and drives `TimelineIntent.Scrolled` as before, and a long press on an answer opens no prompt actions; `MarkdownView` and `core/markdown` do not change, so the file viewer and the compaction summary stay as they are. Prompts: no `SelectionContainer`, because their long press opens their actions; instead `MessageActions` gets a "Copy" button that puts the prompt's text, as typed, on the clipboard, shows the same notice and closes the actions; a prompt still waiting in the inbox has no actions, as today. TR/EN parity for every new string; Robolectric screen tests in both languages read the clipboard back; nothing of a copied text is logged or kept outside the clipboard; existing timeline, actions and accessibility tests pass. Chosen: the answer sits on the message's last text item even when that block is blank, as the button under it then ends the reply; `rememberCopyText` starts the clipboard write undispatched, in the tap's frame, so the prompt's actions closing right after cannot cancel it, and the notice uses the application context; `MessageActions` takes the prompt's text as an optional last parameter (`text`), and draws Copy only when it is given, so its other callers stay as they are; the partial copy is tested by a long press on the reply and then the copy key (Ctrl+C), which copies the selection the same way the toolbar's Copy does and must put a part of the block on the clipboard (the toolbar itself goes through Compose's new context menu, which a stand-in `LocalTextToolbar` does not reach); the audit checks a finished answer's button and the prompt's actions with Copy | `CI` |

**G5 (after G4)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P15.13 | `CallerThreadWriteTest` no longer times out under load, so `jvmCheck` passes twice in a row | P15.11 | `core/ssh/src/test/…/connect/CallerThreadWriteTest.kt` (its timing only), a test helper under `core/ssh/src/test/` that only it uses (timing only), `docs/PHASES.md` (this row and the P15 summary) | Seen after P15.11: `./gradlew jvmCheck --rerun-tasks` passed 2 of 4 runs, both failures `core/ssh` `CallerThreadWriteTest."closing a process on the main thread writes nothing from it and leaves the session working"` hitting its own 10 s `runTest` timeout (`UncompletedCoroutinesError`) while modules ran in parallel, while the class passed alone. First prove the cause: whether the test is only slow under load or waits on something that can hang (a deadlock or a missed wake-up is a product bug, reported and not hidden by a longer timeout). Then, if it is only slow, give the real-time parts a budget that fits a loaded Pi, with the number and its reason in the code, or restructure the waits so virtual time is not mixed with real-thread work; no assertion is weakened, no test disabled or retried, no production code changes. The class passes 5 runs in a row alone with `./gradlew :core:ssh:test --tests '*CallerThreadWriteTest' --rerun-tasks`, and `./gradlew jvmCheck --rerun-tasks` passes twice in a row on the Pi. Proven: every body of the class runs on `Dispatchers.IO` against a real MINA server and real sshj threads, so `runTest`'s 10 s is wall-clock time for the whole test, while each step that could hang has its own shorter bound (`onMain` 10 s, `eventually` 5 s, the latch waits and `withTimeout` 5 s). The failing case is the class's first test, which pays the JVM's one-time costs: a temporary, uncommitted timing log per step with the process's CPU time showed, without added load, 2.4-4.9 s to build the `ExecTestServer` (BouncyCastle provider, Ed25519 key, MINA start) and 1.1-2.2 s to connect, 4.1-8.0 s for the whole body (about 12 s of process CPU where measured); every step after the connect (open, start, pid line, close on the "main" thread, channel closed, `echo ok`) took 10-270 ms. With eight busy loops on four cores, it failed twice at the 10 s limit, once after the server alone took 6.7 s and once after it took 11.7 s; in a third run the server took 15.9 s of wall time for 7.6 s of process CPU, about the CPU it used without added load. So the time goes to CPU-bound start-up work that waits for a core, not to a wait that can hang, and no product bug was found. Fixed in the test only: `realTime` uses `REAL_TIME_BUDGET` = 45 s, with its reason in the code: with eight busy loops the whole body took 16.5 s and passed, so 45 s leaves room over the worst run seen and stays under the class's 60 s JUnit `@Timeout`, so the coroutine timeout and its dump still come first; the per-step bounds are unchanged. Runs: the class passed 5 runs in a row alone with `--rerun-tasks` (the process case took 4.7-9.2 s); `./gradlew jvmCheck --rerun-tasks` passed twice in a row (19 min 58 s and 19 min 21 s; the process case took 5.5 s and 7.2 s there) | `PI` |

**G6 (after G5)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P15.14 | A reconnect never stops for good on a passing failure, and coming back to the app brings back any connection that stood (user report on 8cff828: the SSH connection is lost after the app was in the background, and only closing and reopening the app helps) | P15.13 | `core/ssh/…/connect/SshjConnector.kt` (the login failure mapping only), `core/ssh/src/test/…/connect/SshjConnectorTest.kt` (the new login-drop cases), `core/ssh/src/test/…/connect/TestSshServer.kt` (a hook that drops the connection during the login check, only if the test needs it), `core/remote/…/connection/ConnectionManager.kt` (the end-or-retry decision in `Run.execute`, `appForegrounded`, a new `resume()`, and the class KDoc), `core/remote/src/test/…/connection/ConnectionManagerTest.kt`, `core/remote/src/test/…/connection/ConnectionSignalsTest.kt`, `docs/PHASES.md` (this row) | Proven on 8cff828 with temporary, uncommitted tests (removed): (1) `SshjConnector.loginFailure` (`SshjConnector.kt:194-199`) maps every sshj `UserAuthException` to `SshException.AuthenticationFailed`, and sshj reports a connection that ends during `client.auth` as a `UserAuthException`: a MINA server that closes the session inside its password check made `connect` fail with `AuthenticationFailed`; (2) `Run.execute` (`ConnectionManager.kt:1143-1146`) ends the reconnect of a connection that stood in `Error` on any error that is not `retryable` (`ConnectionError.kt`: `AuthenticationFailed`, `Unexpected`, `StorageUnavailable`, every `ServerStartFailed`, `ServerDetectionFailed` other than `TimedOut`, `Api` other than `Network`, `Timeout` and `Server`), and `appForegrounded` (`ConnectionManager.kt:387-407`) revives only `exhausted` errors: with the fake connector, a connection that stood, then dropped, whose reconnect failed with `AuthenticationFailed`, stayed in `Error(AuthenticationFailed)` with 2 attempts after `appForegrounded()`, `networkAvailable` and 10 virtual minutes. Such an `Error` also stops the keep-alive service (`KeepAliveStatus.kt`, `keepsAlive`), and no screen connects again (see P15.16), so only a new connect from the server list or a restart helps. A login that the network cuts is likely when the user comes back: the screen turning on is when Wi-Fi reassociates or the default network switches. Tests first. `core/ssh`: a server that drops the connection during its login check, for a password and for a key, makes `connect` fail with `SshException.ConnectionFailed` (or `Disconnected`), never `AuthenticationFailed`, and leaves nothing open; a wrong password, an unknown key, a wrong passphrase and a malformed key still fail with `AuthenticationFailed`, as the existing tests say; rule: `AuthenticationFailed` only when the server refused the login while the transport still runs and no transport, connection or socket failure is in the cause chain, otherwise `networkFailure`. `core/remote`, virtual time: (a) once a connection of the run has stood (its event stream opened; a resumed run counts as stood), a reconnect attempt that fails with an error the user cannot fix (`Unexpected` whose cause is not a `CancellationException`, `StorageUnavailable`, any `ServerStartFailed`, any `ServerDetectionFailed`, `Api` other than `Unauthorized`, `Forbidden` and `VersionTooOld`) waits and tries again like a retryable one, within `maxAttempts`, then ends `exhausted`; the errors that need the user (`AuthenticationFailed`, `HostKeyRejected`, `HostKeyChanged`, `InvalidProfile`, `SecretMissing`, `SecretUnreadable`, `ServerPasswordUnknown`, `OpencodeMissing`, `Api(Unauthorized)`, `Api(Forbidden)`, `Api(VersionTooOld)`), a host key approval and a stray cancellation (P9.24) still end at once, as today; a first connect still ends in `Error` on its first failure; `ConnectionError.retryable` itself does not change. (b) `appForegrounded()` while `state` is an `Error` that ended a run in which a connection stood, whatever the error except those that need the user, reconnects the same profile once with a fresh count, exactly as it does today for an exhausted one (one run for repeated signals, a wait for the network when there is none); never after `disconnect()`, `close()`, a host key decision or a first connect that never stood. (c) A new public `resume(): Boolean` makes the same decision as (b) for a screen's button and returns whether it started a reconnect; it never runs anything on the caller's thread that writes to the network. Existing tests stay as they are, except those whose expectation this row changes, each named in the commit message; `a lasting failure during a reconnect is not retried`, `an event stream failure retrying cannot help ends in an error`, `the foreground never retries an error retrying cannot help` and the P9.24 cancellation tests must pass unchanged. `lastEnd` still records each end while diagnostics are on, and nothing logs an address, user or secret. `./gradlew :core:ssh:test` and `./gradlew :core:remote:test` pass | `PI` |

**G7 (parallel, after G6)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P15.15 | A connection that still shows as connected after the phone slept is checked at once when the app comes back | P15.14 | `core/ssh/…/api/SshConnector.kt` (`SshSession`: one new method with a default), `core/ssh/…/connect/SshjSession.kt`, `core/ssh/src/test/…/connect/SshjConnectorTest.kt` (the probe cases), `core/testing/…/ssh/FakeSsh.kt` (the fake session's probe only), `core/remote/…/connection/ConnectionManager.kt` (`appForegrounded`, `networkAvailable` and the drop watch only), `core/remote/src/test/…/connection/ConnectionSignalsTest.kt`, `docs/PHASES.md` (this row) | Found on 8cff828: `appForegrounded` leaves a `Connected` state alone (`ConnectionManager.kt:394-396`; the test `the foreground leaves a standing connection alone`), and so does the return of the same network after a loss (`networkAvailable`, `ConnectionManager.kt:356-369`); a dead connection is noticed only by the SSH keep-alive (`SshjSession.kt:185-207`, every 30 s, lost after 3 missed, `SshConnector.kt:61-62`, so up to about 120 s) or by the manager's event stream going silent (`EventStream`, `silenceTimeout` 45 s). Both time with `delay` and `withTimeout`, whose monotonic clock stops while the phone sleeps, and the keep-alive service holds no wake lock by design (P9.39), so after a sleep a connection that a NAT timeout, Doze or a Wi-Fi to mobile switch killed still shows `Connected` for up to 45-120 s of awake time once the user is back, while every call waits and the chat shows Disconnected. Tests first. `SshSession.checkAlive(timeout: Duration): Boolean`, with a default that returns `connected.value`, so other implementations compile unchanged: `SshjSession` sends `keepalive@openssh.com` with a reply requested, off the caller's thread, as its keep-alive does; true when the reply comes within `timeout`; false when it does not, and the session then counts as lost (`connected` turns false and it releases itself); false at once once closed or lost. Proven against a real MINA server with the frozen-peer fixtures of `core/ssh` (`OneWayFreezeProxy`): an answering server gives true within the timeout, a frozen one gives false within timeout plus 1 s, and a probe on the main-thread stand-in writes nothing from that thread (as `CallerThreadWriteTest` checks). Manager, virtual time: `appForegrounded()` while `Connected` probes the session with `FOREGROUND_PROBE_TIMEOUT` (10 s, a constant with its reason: well above a mobile network's round trip, well below the 45 s silence limit); a failed probe drops the connection as a `Disconnected` drop, which reconnects at once as `reconnect()` does; an answered probe changes nothing (the test `the foreground leaves a standing connection alone` keeps its expectations: same state, one attempt); repeated signals run at most one probe at a time; a probe never runs on the signal's thread; a `disconnect()`, `connect()` or `close()` during the probe wins and no drop follows. The return of the default network after a loss, while `Connected` on the same network, probes the same way (the test `losing the network while connected disconnects nothing, and its return on the same network neither` keeps its expectations when the probe answers). Nothing logs an address, user or secret. `./gradlew :core:ssh:test`, `./gradlew :core:testing:test` and `./gradlew :core:remote:test` pass | `PI` |
| P15.16 | No screen waits forever on a connection that nobody makes: Reconnect and Retry connect again, and a process that Android ended reconnects when the app is opened again | P15.14 | `feature/chat/logic/…/status/DefaultStatusPresenter.kt`, `feature/chat/logic/src/test/…/status/`, `feature/chat/ui/…/status/StatusBanner.kt` (`ChatStatus.NotConnected`'s `canReconnect` only), `feature/chat/ui/src/test/…/status/` (the Reconnect cases), `feature/sessions/logic/…/list/DefaultSessionListPresenter.kt` (`Retry` while not connected only), `feature/sessions/logic/src/test/…/list/`, `feature/sessions/ui/…/list/SessionListScreen.kt` (`canRetry` for `NotConnected` only), `feature/sessions/ui/src/test/…/list/` (the Retry case), `app/…/MainActivity.kt` (saving and restoring the profile ID only), `app/…/connection/RestoreConnection.kt` (new), `app/…/di/` (wiring only), `app/src/test/**`, `docs/PHASES.md` (this row) | Found on 8cff828: `ConnectionManager.connect` is called only by the connect progress screen (`DefaultProgressPresenter`), which is popped once connected (`ConnectGraph.kt:128-129`). In the chat, `DefaultStatusPresenter.reconnect` (`DefaultStatusPresenter.kt:89-101`) does nothing unless the state is `Connected`, so the Disconnected banner's Reconnect button does nothing while the manager is in `Error` or `Idle`, and `ChatStatus.NotConnected` shows no Reconnect at all (`StatusBanner.kt:133-141`, "the way back is the server list"); the session list shows `SessionsFailure.NotConnected` without Retry (`SessionListScreen.kt:647-652`). After Android ends the process in the background (a refused or killed keep-alive service, an OEM battery manager), the NavHost restores the back stack (`rememberNavController`, `AppNavHost.kt`) onto the chat or session list with a fresh manager in `Idle`, and nothing connects; `ChatRoute.Chat` holds only the session ID. Tests first. Chat: `StatusIntent.Reconnect` while `Connected` to the bound server behaves as today; while the manager is not `Connected` it calls `ConnectionManager.resume()` (P15.14) once, which reconnects only the profile of the last connection that stood, so a bound chat never reaches another server through it (`ChatAvailability.OtherServer` still follows if it does); `ChatStatus.NotConnected` shows Reconnect. Session list: `Retry` while `NotConnected` calls `resume()` and the error clears once a connect starts; `NotConnected` gets the Retry button. App: `MainActivity` keeps the profile ID of the last `Connected` state in its saved instance state only (a `Bundle`, never on disk, no address, user or secret); on a recreation with saved state while the manager is `Idle` and nothing was disconnected on purpose in this process, `RestoreConnection` reads that profile from `ProfileRepository` and calls `connect` once; a profile that no longer exists, or a restore whose connect stops on a host key approval or an error, takes the user back to the server list with the back stack cleared, never to a screen that waits; a rotation, a configuration change or a recreation while the process lived connects nothing. TR/EN parity for any new string (none expected: the existing Reconnect and Retry texts are reused); Robolectric tests in both languages for the new buttons; JVM tests for the presenters; a Robolectric test of the restore with a fake manager (connects once, and not after a rotation). Phone evidence (cannot be checked on the Pi): after P15.14 to P15.16, the user runs the checks given with this plan on the phone (Android version and maker, whether the "Connected to the server" notification shows while the app is in the background, the battery setting of the app, the screen shown when it breaks, and `adb logcat -s phopencode ActivityManager` lines around the drop, which in a debug build include the manager's `lastEnd` traces); if the process is still being killed with the service running, that is a new finding for a later task (for example an OEM that ignores foreground services), not part of this row | `CI` |

**G8 (after G7)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P15.17 | Release v0.2.0, signed with a new key (the v0.1.0 key was lost; the user creates the new key and replaces the repository secrets) | P15.15, P15.16 | `app/build.gradle.kts` (the `versionCode` and `versionName` lines only), `CHANGELOG.md`, `docs/PHASES.md` (this row and the P15 summary) | `versionName = "0.2.0"`, `versionCode = 2`; the `[Unreleased]` content becomes `## [0.2.0] - 2026-11-30` under an empty `## [Unreleased]`; the section opens with a visible notice that the signing key changed, that an installed v0.1.0 cannot be updated and must be uninstalled first, which deletes saved servers, keys and settings, and that the v0.1.0 APK was withdrawn; it lists, in user-facing words, every user-visible change since v0.1.0 (`git log v0.1.0..HEAD`, P9.39 to P15.16), at least copying answers and prompts, the connection staying alive and recovering, and the capped error banner, and no internal test or audit work; a `[0.2.0]` link reference and an `[Unreleased]` link that compares v0.2.0 with HEAD; no server address, host, user, key or password; `python3 -m unittest scripts.tests.test_changelog` passes (the newest entry equals versionName). No tag, push, workflow or secret change; the applicationId stays | `LOCAL` |

`CP15`: every module audited by both relays, each finding fixed or rejected with a reason, CI green.

### P16: Security hardening, feature fixes and release hygiene

Addresses every verified security, functional, release-gate and documentation finding from the post-v0.2.0 audit, ordered in five sequential steps (`G1` to `G5`): (1) live preview hardening, (2) SSH, core networking, helper and dependency security, (3) broken user-facing features and functional bugs, (4) cryptographic wipe, complete `deleteAllData()`, `FLAG_SECURE`, API 26-32 locale switching and intent hardening, and (5) release audit gate, CI/workflow hardening and v0.2.0 user documentation. No new module.

**G1 (Step 1 — parallel): Live preview security hardening**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P16.1 | Live preview bridge transport hardening: strip out-of-band egress headers, fix `enter()` open redirect, and harden HTTP/1.1 framing | P15.17 | `feature/preview/logic/…/transport/` (`HeadRewriter.kt`, `BridgeConnection.kt`, `BridgeSecret.kt`, `BodyRelay.kt`, `HttpHead.kt`), `feature/preview/logic/src/test/…/transport/`, `docs/PHASES.md` (this row) | Tests first: `HeadRewriter.response` strips `Reporting-Endpoints`, `Report-To`, `NEL`, `Link`, `Clear-Site-Data`, `Content-Security-Policy-Report-Only`, and strips `report-uri` and `report-to` directives from any upstream `Content-Security-Policy` header while keeping the page's other directives and the bridge's added policy; `BridgeConnection.respond` drops `103 Early Hints` instead of relaying it without CSP, and caps relayed `1xx` informational heads per request (at most 5), failing closed if exceeded; `BridgeConnection.exchange` rejects `CONNECT` and non-origin-form targets before `enter()` runs, and invokes `enter()` only for `GET`/`HEAD` when a URL `phopencode_secret` parameter itself matched the secret (a cookie-authenticated request carrying `?phopencode_secret=dummy` is forwarded normally instead of hijacked into a `302`) and only when the stripped target starts with `/` and not `//` or `/\`; every HTTP/1.1 request must carry exactly one `Host` header matching `127.0.0.1:<bridgePort>` (case-insensitive); empty tokens in `Transfer-Encoding` and comma-separated `Content-Length` are rejected or canonicalized to a single header before forwarding; `101 Switching Protocols` raw relay is allowed only for `Upgrade: websocket` with matching upstream `Upgrade` and `Connection` headers; `Upload` enforces a total body-transfer wall-clock deadline so a trickling client cannot hold a slot indefinitely; `./gradlew :feature:preview:logic:test` passes. Chosen: empty `Transfer-Encoding` tokens, repeated/non-final `chunked`, and comma-separated or duplicate `Content-Length` headers are rejected (`400` on requests, `502` + `MalformedResponse` on responses), and forwarded request `Transfer-Encoding` is canonicalized to `chunked`; the 5-head `1xx` cap counts all non-`101` informational heads (including dropped `103`) to prevent unbounded `103` loops; `Upload` enforces a total wall-clock deadline of `3 * BridgeLimits.clientIdleMillis` (90 s default, under `upstreamIdleMillis` 120 s) alongside the per-read `clientIdleMillis` idle timeout without changing `BridgeLimits` | `PI` |
| P16.2 | Live preview WebView isolation: `ServiceWorkerController`, external-link TOCTOU/BiDi protection, crash-safe wipe and lifecycle | P15.17 | `feature/preview/logic/…/page/` (`NavigationPolicy.kt`, `DefaultPagePresenter.kt`), `feature/preview/logic/…/contract/` (a `WebViewTooOld` intent only if needed), `feature/preview/logic/src/test/…/page/`, `feature/preview/ui/…/page/` (`PreviewWebViews.kt`, `PreviewWebClients.kt`, `PreviewWebHolder.kt`, `PageScreen.kt`), `feature/preview/ui/src/test/…/page/`, `core/ui/…/component/ConfirmDialog.kt`, `core/ui/src/test/…/component/`, `docs/PHASES.md` (this row) | Tests first: `PreviewWebViews` configures `ServiceWorkerController.getInstance()` with `allowFileAccess = false`, `allowContentAccess = false`, and a `ServiceWorkerClient` whose `shouldInterceptRequest` enforces `RequestGate.mayFetch` against the active preview origin and returns an empty 403 off-origin (or blocks network loads when no preview is active); `PreviewWebViewClient.shouldOverrideUrlLoading` requires `request.hasGesture()` (and rejects non-gesture redirects) before emitting `RequestExternal`, and `DefaultPagePresenter.requestExternal` ignores new requests while `pendingExternal != null` so an active confirmation dialog can never be swapped underneath a tap; `NavigationPolicy.parseHttp` canonicalizes accepted external URLs with `uri.toASCIIString()` (blocking BiDi control spoofing) and enforces a max URL length; `ConfirmDialog` wraps its message body in a vertically scrollable container so long URLs never hide the host or push actions off-screen; `PreviewWebViews.create` clears WebView cookies, web storage, HTTP cache and database before loading a fresh preview session so crash/LMK leftovers never leak `127.0.0.1` cookies across sessions or servers; `WebViewTooOld` notifies the presenter so the loopback bridge and SSH `PreviewTunnel` close at once; `PreviewWebHolder` calls `webView.onPause()` / `onResume()` on detach/attach and activity lifecycle pause/resume; JVM and Robolectric tests in both languages pass | `CI` |

**G2 (Step 2 — parallel, after G1): SSH, core networking, helper and dependency security**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P16.3 | Harden SSH algorithms, non-POSIX login-shell wrapping, keyboard-interactive auth, SFTP/tunnel safety and server stop | P15.17 | `core/ssh/…/connect/` (`SshjConnector.kt`, `LoginSecret.kt`, `HostKeyGate.kt`, `SshjSession.kt`), `core/ssh/…/exec/ProcessHeader.kt`, `core/ssh/…/sftp/` (`SftpReader.kt`, `SftpWriter.kt`, `SshjSftpClient.kt`), `core/ssh/…/tunnel/` (`TunnelChannel.kt`, `TunnelSocket.kt`), `core/ssh/src/test/**`, `core/remote/…/start/` (`ServerStarter.kt`, `StartScript.kt`), `core/remote/src/test/…/start/`, `core/files/…/RemoteFileService.kt`, `core/files/…/SearchCommand.kt`, `core/files/src/test/**`, `docs/PHASES.md` (this row) | Tests first: `SshjConnector` replaces stock `DefaultConfig()` with a hardened `Config` that excludes RC4 (`arcfour*`), 64-bit and CBC ciphers (`3des-cbc`, `blowfish-cbc`, `cast128-cbc`, `idea-cbc`, `aes*-cbc`), MD5/SHA-1/96-bit MACs, 1024-bit/SHA-1 KEX, `ssh-dss`, SHA-1 `ssh-rsa` and unvalidated `*-cert-v01@openssh.com` host keys, ordering AEAD/CTR ciphers and SHA-2 EtM MACs first; `ProcessHeader.wrap` passes the inner command to `sh` in a form containing no quotes, backslashes, whitespace or newlines for the remote login shell to misparse (safe under `fish` and `csh`/`tcsh` as well as POSIX `sh`), and `killCommand` stays safe across shells; `SshCredential.Password` falls back to single-prompt non-echoing `AuthKeyboardInteractive` when `password` auth is refused; `SshjSession.checkAlive` rejects non-positive or infinite timeouts; `SftpReader.list` rejects server-returned names that are empty or contain `/`, `\u0000` or lone surrogates; `TunnelChannel`/`TunnelSocket` detaches (`conn.forget(this)`) on early cancel or close before `CHANNEL_OPEN` is sent; `SftpWriter` bounds total symlink resolution hops to 40, handles dangling symlinks in `mkdir(..., parents = true)`, checks coroutine cancellation in `childNames`, and shares one resolved `realRoot` with `SftpReader`; `ServerStarter.start` skips `stop(pid)` in `catch` when `StartScript` already reported a terminal exit or stop (`port-in-use`, `exited`, `timeout`), preventing PID-reuse kills, and strips ANSI escapes before parsing `readyPort`; `RemoteFileService.findByName` passes paths to `RemotePath.resolve` without `trimStart('/')` so out-of-root absolute paths are dropped (computing `truncated` after filtering), `download()` returns `FileError.NotAFile` for directories, and `SearchCommand.outcome` tolerates unrelated shell-startup lines on stderr; `./gradlew :core:ssh:test :core:remote:test :core:files:test` pass | `PI` |
| P16.4 | Bound HTTP, JSON, SSE and session-resync resources, harden path segments, and preserve `statusStamp` on resync | P15.17 | `core/api-http/…/base/` (`HttpTransport.kt`, `PathSegments.kt`), `core/api-http/…/message/WireValues.kt`, `core/api-http/…/event/decode/JsonReads.kt`, `core/api-http/…/event/stream/` (`HttpSseConnector.kt`, `SseParser.kt`), `core/api-http/src/test/**`, `core/session/…/sync/SessionSync.kt`, `core/session/src/test/…/sync/`, `docs/PHASES.md` (this row) | Tests first: `HttpTransport.readReply` enforces an explicit maximum response byte cap on 2xx bodies (failing with a typed `ApiError` instead of unbounded `bytes()`) and `ReplyCallback` no longer swallows `Error` subclasses; `message/WireValues.kt` uses a shared `DeepRecursiveFunction` and bounded `BigDecimal` (both text length and `scale()`), and `event/decode/JsonReads.kt` bounds `BigDecimal.scale()` too; `PathSegments.checked` rejects `/`, `\`, `\u0000` and ASCII control characters at every decode pass (blocking `../other` and `..%2Fother`); `HttpSseConnector` bounds total buffered bytes on the SSE channel and `SseParser.reset` replaces its `StringBuilder` when capacity exceeds a modest threshold; `SessionSync.finish` applies `truth.activity` without downgrading `SessionReducer.statusStamp` to `Stamp(null, null)` (so out-of-order older events cannot overwrite live status) and `SessionSync.allMessages` caps pagination pages/messages; `./gradlew :core:api-http:test :core:session:test` pass | `PI` |
| P16.5 | Harden Python notification helper (`notifyd`) and install/uninstall scripts | P15.17 | `helper/notifyd/` (`config.py`, `sse.py`, `ntfy.py`, `__main__.py`), `helper/install.sh`, `helper/uninstall.sh`, `helper/tests/**`, `core/remote/…/notify/NotifyCommands.kt`, `core/remote/src/test/…/notify/`, `docs/PHASES.md` (this row) | Tests first: `config.py` and `sse.py` allow plaintext `http://` for `server_url` on loopback hosts (`127.0.0.1`, `::1`, `localhost`) only, requiring `https://` for non-loopback hosts; non-ASCII URLs are rejected during validation instead of triggering infinite retries; TLS contexts explicitly set `minimum_version = ssl.TLSVersion.TLSv1_2`; `NtfySender.send` aborts retries cleanly when stop is signalled instead of firing remaining retries with 0 s delay during shutdown; `sse.py` `_LineReader` uses `bytearray` instead of O(N^2) `bytes += chunk`; `install.sh` and `NotifyCommands.kt` launch `notifyd.pyz` in Python isolated mode (`-I`) and `pgrep` patterns in `install.sh`/`uninstall.sh` match both with and without `-I`; `install.sh` rejects symlinks on `$DATA`, `$UNIT_DIR` and `$LOG`, uses `mktemp` instead of `.$$`, guards `nohup`, and strips trailing slashes (matching `NotifyCommands.kt` stripping repeated trailing slashes on `$TMPDIR`); `uninstall.sh` reads `installed-dirs` without unquoted glob expansion, rejects `.`, `..` and `//` in `safe_path`, and cleans leftover `"$UNIT_DIR/.$UNIT_NAME.*"` temp files; `PYTHONPATH=helper python3 -m unittest discover -s helper/tests` and `./gradlew :core:remote:test` pass | `PY` |
| P16.6 | Upgrade Bouncy Castle from `1.84` to `1.85+` (`CVE-2026-14682`) | P15.17 | `gradle/libs.versions.toml` (`bouncycastle` version only), `app/build.gradle.kts` (`META-INF/LICENSE.md` packaging exclude only), `THIRD_PARTY_NOTICES.md` (Bouncy Castle rows and note only), `feature/settings/ui/…/licenses/ThirdPartyLibraries.kt` (Bouncy Castle entries only), `feature/settings/ui/src/test/resources/licenses/release-runtime-classpath.txt` (Bouncy Castle lines only), `docs/PHASES.md` (this row) | `bouncycastle` in `gradle/libs.versions.toml` is upgraded to `1.85` (or latest `1.85+` compatible with `sshj 0.41.2`, resolving `CVE-2026-14682`, `CVE-2026-12185`, `CVE-2026-12803` and `CVE-2026-59645`); `THIRD_PARTY_NOTICES.md`, `ThirdPartyLibraries.kt` and `release-runtime-classpath.txt` match the new version; `./gradlew jvmCheck functionalTest` passes on the Pi, and Android `ThirdPartyNoticesTest`, `BouncyCastleTest` and `ProviderReplacementTest` pass in CI. Chosen: upgraded to `1.87` (latest stable release compatible with `sshj 0.41.2`, resolving `CVE-2026-14682`, `CVE-2026-12185`, `CVE-2026-12803`, `CVE-2026-59645` and `1.86`/`1.87` security fixes) and excluded `META-INF/LICENSE.md` in `app/build.gradle.kts` because `bcprov-jdk18on`, `bcutil-jdk18on` and `bcpkix-jdk18on` 1.85+ each bundle it and AGP 9.5.0 does not exclude `.md` license files by default | `CI` |

**G3 (Step 3 — parallel, after G2): Broken user-facing features and functional bugs**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P16.7 | Wire file size limit setting, bind transfer queue to server profile, fix `TransferService.cancelAll` race and report actual search tool | P16.3 | `feature/files/logic/**`, `feature/files/ui/**`, `docs/PHASES.md` (this row) | Tests first: `FilesModule` reads `SettingsRepository.settings` (`fileSizeLimitBytes`) and supplies it to `DefaultViewerPresenter` and `DefaultEditorPresenter` so changing the limit in Settings governs file open, warning and edit thresholds; `DefaultTransferQueue` tags every job with the `ServerProfileId` and connection generation it was queued on and never runs or displays Server A's queued or `AwaitingOverwrite` jobs against Server B; `TransferService.onStartCommand` and `cancelAll()` call atomic `queue.cancelAll()` and compute `summary` after cancelling so `stopIdle()` runs without a scheduling race; `ConnectionFileService.searchContent` returns the actual tool (`rg` or `grep`) reported by `RemoteFileService`, so the UI never claims "Searched with ripgrep" when `grep` ran and avoids a duplicate SSH exec when both tools are absent; JVM and Robolectric tests pass | `CI` |
| P16.8 | Carry selected skill into new chat sessions ("Use in a new session") and align chat external form URL checks | P16.4 | `core/navigation/…/ChatRoute.kt`, `core/navigation/src/test/**`, `app/src/test/…/navigation/AllRoutes.kt` (route sample only if needed), `feature/sessions/logic/…/create/`, `feature/sessions/logic/…/contract/` (`OpenChat` only), `feature/sessions/logic/src/test/…/create/`, `feature/sessions/ui/…/SessionsGraph.kt`, `feature/sessions/ui/src/test/**`, `feature/chat/logic/…/composer/`, `feature/chat/logic/…/form/FormFields.kt`, `feature/chat/logic/src/test/**`, `feature/chat/ui/…/ChatGraph.kt`, `feature/chat/ui/…/ChatModule.kt`, `feature/chat/ui/…/form/FormCard.kt`, `feature/chat/ui/src/test/**`, `docs/PHASES.md` (this row) | Tests first: tapping "Use in a new session" on a skill passes `skillId` from `SessionCreate` through `SessionCreateEvent.OpenChat` and `ChatRoute.Chat` (optional parameter, keeping existing callers intact) into the chat composer so the chosen skill is attached to the first message, matching the screen's copy; `FormCard.webPage` and `FormFields.isWebUrl` share consistent trimming and non-blank `URI.host` validation so the "Open" button is never enabled for a URL that silently does nothing on tap; navigation, JVM and Robolectric tests pass | `CI` |
| P16.9 | Fix process-death `FolderPicker` restore, `HostKeyScreen` Back hang, `KeepAliveService` notification race and `ForegroundSignalSource` | P16.3 | `app/…/connection/` (`RestoreConnection.kt`, `ForegroundSignalSource.kt`), `app/…/di/RestoreModule.kt`, `app/…/keepalive/KeepAliveService.kt`, `app/src/test/…/connection/`, `app/src/test/…/keepalive/`, `feature/connect/logic/…/folder/DefaultFolderPresenter.kt` (only if reading `ActiveServer` or connected profile), `feature/connect/logic/src/test/…/folder/`, `feature/connect/ui/…/hostkey/HostKeyScreen.kt`, `feature/connect/ui/src/test/…/hostkey/`, `docs/PHASES.md` (this row) | Tests first: when `RestoreConnection` reconnects after process death, `ActiveServer` is populated (or `DefaultFolderPresenter` derives the serving profile cleanly) so returning to or opening `FolderPicker` shows folders and recent folders instead of sticking on `FolderError.NotConnected`; pressing system Back on `HostKeyScreen` invokes `rejectHostKey` via `BackHandler` so `ProgressScreen` does not hang forever on `HostApproval`; `KeepAliveService.stop(startId)` cancels `scope` immediately when `stopIfLatest` returns true, checks `inForeground` and null-safely calls `NotificationManager?.notify`, and cancels `NOTIFICATION_ID` in `onDestroy()` when not in foreground so an ongoing notification can never stick; `ForegroundSignalSource` emits `appForegrounded()` even after a configuration change followed by backgrounding; JVM and Robolectric tests pass | `CI` |
| P16.10 | Fix Git detached-HEAD branch listing and discard probes, and `Notify` `SetupScreen` load-error recovery | P16.5 | `core/git/…/command/` (`GitCommands.kt`, `GitRunner.kt`), `core/git/src/test/…/command/`, `feature/notify/logic/…/setup/DefaultSetupPresenter.kt`, `feature/notify/logic/src/test/…/setup/`, `feature/notify/ui/…/setup/SetupScreen.kt` (load-error retry and disabled controls only), `feature/notify/ui/src/test/…/setup/`, `docs/PHASES.md` (this row) | Tests first: `GitCommands.branchList` uses `git for-each-ref … refs/heads refs/remotes` matching `BranchParser`, so detached `HEAD` repositories parse cleanly without `GitParseException`; `GitRunner.discardWorktree` fails closed when directory or ancestor probes hit unreadable directories or non-repo symlinks rather than only refusing exit 0; on `SetupScreen`, a `SetupStep.Load` error offers a Retry action (`RefreshStatus`) and disables Install, Send test and Save controls while `topic == null` so taps never fail silently; JVM and Robolectric tests in both languages pass | `CI` |

**G4 (Step 4 — parallel, after G3): Cryptographic wipe, full `deleteAllData()`, `FLAG_SECURE`, API 26-32 locale and intent hardening**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P16.11 | Cryptographic-first `TinkSecretStore.deleteAll`, complete `deleteAllData()` wipe, `FLAG_SECURE` and API 26-32 locale switching | P16.2, P16.7, P16.9 | `core/storage/…/secret/TinkSecretStore.kt`, `core/storage/…/repo/DataStoreSettingsRepository.kt`, `core/storage/src/test/**`, `feature/settings/logic/…/prefs/DefaultPreferencesPresenter.kt`, `feature/settings/logic/…/contract/` (wipe hook port only if needed), `feature/settings/logic/src/test/…/prefs/`, `feature/settings/ui/…/prefs/AppCompatLocaleApplier.kt`, `feature/settings/ui/src/test/…/prefs/`, `feature/catalog/logic/…/skills/DefaultSkillCatalog.kt`, `feature/catalog/logic/…/registry/DefaultRegistryCatalog.kt`, `feature/catalog/logic/src/test/**`, `feature/files/logic/…/transfer/DefaultTransferPresenter.kt` (clear-all wipe hook only), `feature/files/logic/src/test/…/transfer/`, `app/…/MainActivity.kt`, `app/…/navigation/AppNavHost.kt`, `app/…/di/` (`AppModules.kt`, `CoreModules.kt`, `KeepAliveModule.kt`, `RestoreModule.kt`), `app/…/keepalive/NotificationPermission.kt`, `app/…/connection/RestoreConnection.kt` (clearing `FileDisconnectRecord` on wipe only), `app/src/test/**`, `docs/PHASES.md` (this row) | Tests first: `TinkSecretStore.deleteAll` sets `data = null`, deletes the Android Keystore master key, deletes `keysetFile` and any orphaned `keyset*.tmp` files, and deletes entry files using best-effort error collection so a single unlink error never skips cryptographic erasure; `Settings -> Delete all data` clears `noBackupFilesDir/keepalive_notifications_asked`, `noBackupFilesDir/restore_disconnected`, `cacheDir`, `DefaultTransferQueue` (releasing SAF URI grants), singleton catalog caches, persisted WebView cookies/storage/cache, and resets the in-memory first-launch guide gate in `AppNavHost` so the guide reappears without a cold restart; `MainActivity` sets `WindowManager.LayoutParams.FLAG_SECURE` (globally or on sensitive credential, key, host-key and notify routes) so secrets are excluded from Recents thumbnails and screen capture; changing the in-app language applies the chosen locale on Android 8.0-12L (API 26-32) as well as API 33+, matching `minSdk = 26`; JVM and Robolectric tests (including API 26 and API 36) pass | `CI` |
| P16.12 | Harden `ntfy://` intent dispatch and Markdown/CodeView link opening and size limits | P16.10 | `core/markdown/…/` (`MarkdownView.kt`, `LinkConfirmation.kt`, `CodeBlock.kt`), `core/markdown/src/test/**`, `core/codeview/…/CodeView.kt`, `core/codeview/src/test/**`, `feature/notify/ui/…/setup/SetupScreen.kt` (the "Open in ntfy" intent only), `feature/notify/ui/src/test/…/setup/`, `docs/PHASES.md` (this row) | Tests first: confirmed Markdown links open with `Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)` (matching `ExternalLinks.kt`); `CodeBlock` caps syntax-highlighting input length (falling back to `PlainCode` above the cap), `MarkdownView`/`LinkConfirmation` cap extreme input/URL sizes, and `CodeView` caps per-line TextMate tokenization length so minified single-line files do not stall `joni`; "Open in ntfy" on `SetupScreen` targets the official ntfy package (`io.heckel.ntfy`) when installed (or requires explicit chooser/confirmation rather than silently handing the 132-bit secret topic to an arbitrary app claiming `ntfy://`); Robolectric tests pass | `CI` |

**G5 (Step 5 — parallel, after G4): Release gate, CI/workflow hardening, wrapper check and v0.2.0 docs**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P16.13 | Repair `audit_release.py` and close script/hook audit blind spots | P16.11, P16.12 | `scripts/audit_release.py`, `scripts/check_boundaries.py`, `scripts/check_strings.py`, `scripts/capture_fixtures.py`, `.claude/hooks/guard.py`, `.claude/scripts/run-security.sh`, `scripts/tests/` (`test_audit_release.py`, `test_check_boundaries.py`, `test_check_strings.py`, `test_guard.py`, `test_relay_audit.py`), `docs/PHASES.md` (this row) | Tests first: `audit_release.py` updates `HISTORY_COMMIT_ALLOWLIST` from the non-existent SHA to `c45a92cfc2b1821ced1df82043e6de4d571e9ee3` so `python3 scripts/audit_release.py` exits 0 on `master`; `audit_network_config` checks all `<base-config>` elements and rejects `<trust-anchors>` user/custom CAs; `audit_app_network` and `audit_helper` cover `java.net.URI`, `DownloadManager`, `LocalSocket`, `ServiceWorkerController`/`CookieManager`/`WebStorage`, `asyncio` and `subprocess`; `check_boundaries.py` handles 4+-quote Kotlin raw strings, lowercase shell secrets, multiline assignments and `ntfy://` links; `check_strings.py` tokenizes string literals inside `${...}` and checks format-specifier parity (`%1$s`, `%d`, etc.) across EN/TR; `capture_fixtures.py` checks `is_symlink()` before `is_file()`; `guard.py` fails closed on `git add --dry-run` failures, blocks `notifyd.json` and `google-services.json`, and parses attached `-C`/`-c` flags; `run-security.sh` passes `--verbatim-files-from` to `tar`; `python3 scripts/audit_release.py`, `check_boundaries.py`, `check_strings.py` and `python3 -m unittest discover -s scripts/tests` all exit 0 | `PY` |
| P16.14 | `[U]` Harden CI, release workflow, emulator credential scan and Gradle wrapper verification | P16.11, P16.12 | `.github/workflows/ci.yml`, `.github/workflows/release.yml`, `.github/workflows/emulator.yml`, `gradle/verify-wrapper.sh`, `docs/dev-setup/release.md`, `scripts/tests/test_release_workflow.py`, `scripts/tests/test_workflow_triggers.py`, `docs/PHASES.md` (this row) | Tests first: `ci.yml` runs `python3 scripts/audit_release.py` (with full history or `--skip-history` where shallow) and `python3 scripts/capture_fixtures.py --check --self-test` in `checks`, and removes the stale `if [ ! -d helper/tests ]; then exit 0; fi` fallback in `helper`; `release.yml` binds signing steps to a protected GitHub `environment: release` (user creates the environment and expected signer certificate SHA-256 variable on GitHub before the next release, documented in `docs/dev-setup/release.md`), runs boundary/string/audit checks before signing, verifies the expected signing certificate SHA-256 fingerprint (not only `CN=Android Debug`), and in `publish` verifies `sha256sum -c "Phopencode-$TAG.apk.sha256"` and exact filenames without blind `--clobber` overwrites; `emulator.yml` masks the ephemeral base64 SSH key and scans reports/logs for base64 Basic Auth credentials as well as the raw password; `gradle/verify-wrapper.sh` passes `--proto '=https' --proto-redir '=https' --max-time 30` to `curl` and rejects unrecognized arguments instead of silently passing offline; `gradle/verify-wrapper.sh` and `python3 -m unittest discover -s scripts/tests` pass | `PY` |
| P16.15 | Sync user documentation, security policy and stale comments with v0.2.0 and P16 hardening | P16.11, P16.12 | `SECURITY.md`, `README.md`, `README.tr.md`, `docs/INSTALL.md`, `docs/INSTALL.tr.md`, `docs/SECURITY-MODEL.md`, `docs/SECURITY-MODEL.tr.md`, `app/src/main/res/xml/network_security_config.xml` (comment only), `feature/preview/ui/…/PreviewGraph.kt` (stale comment/dead `OpenExternal` branch cleanup only), `scripts/tests/test_user_docs.py`, `docs/PHASES.md` (this row and the P16 summary) | Tests first: `SECURITY.md` updates "Supported versions" to reflect published releases (`v0.2.0`) instead of "There are no releases yet"; `README.md`, `README.tr.md`, `docs/INSTALL.md`, `docs/INSTALL.tr.md` and `scripts/tests/test_user_docs.py` match `app/build.gradle.kts` `versionName` (`v0.2.0`), remove stale "in the next release / Unreleased" tags on Live preview and Usage guide, and list v0.2.0 features (keep-alive connection, chat copy, process-death restore); `docs/SECURITY-MODEL.md` and `docs/SECURITY-MODEL.tr.md` stay structurally identical and document `KeepAliveService`/`TransferService`, `guideSeen`/`previewNoticeAccepted`, `ServiceWorkerController`, response header stripping, `FLAG_SECURE` and complete `deleteAllData()` behavior; `network_security_config.xml` comment reflects the live preview loopback bridge and `PreviewGraph.kt` drops the stale comment; `python3 -m unittest scripts.tests.test_user_docs` and `python3 scripts/check_boundaries.py` pass | `PY` |

`CP16`: push, `ci.yml` (including `audit_release.py`) and `emulator.yml` green, `PHONE`: verify live preview isolation and external link confirmation, file size limit in Settings, "Use in a new session" for skills, process-death folder restore, language switching on API 26-32 and complete "Delete all data".

### P17: Optional port knocking (`knockd`)

P17 adds optional `knockd` support in development builds, after v0.2.0. Each server profile defaults to off. When enabled, the app stores the TCP/UDP sequence encrypted in `SecretStore` and sends it only to the resolved IP used for that SSH attempt, including on reconnect after sleep or a network change. Only an explicit disconnect triggers a best-effort close sequence. Knocks can be replayed and never replace SSH authentication. No new module or dependency; `D10` limits the `DatagramSocket` exception to `PortKnocker.kt`.

**G1 (contract and encrypted profile storage)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P17.1 | Port knock model, `ServerProfile` secret reference and encrypted codec | P16.15 | `core/model/…/ServerProfile.kt` (`portKnock: SecretRef? = null` only), `core/model/…/PortKnock.kt` (new), `core/model/src/test/**`, `core/storage-api/…/PortKnockCodec.kt` (new), `core/storage-api/src/test/**`, `core/storage/…/repo/ProfileFile.kt` (backward-compatible field handling only if explicit mapping is used), `core/storage/src/test/**`, `docs/PHASES.md` (this row) | Tests first: `PortKnockStep(port, protocol)` validates `port in 1..65535` and `PortKnockProtocol` (`TCP`, `UDP`); `PortKnockConfig(openSteps, closeSteps = emptyList(), stepDelayMillis = 150, postKnockDelayMillis = 400)` validates `openSteps.size in 1..8`, `closeSteps.size in 0..8`, `stepDelayMillis in 0..2_000` and `postKnockDelayMillis in 0..5_000`, and its `toString` prints step counts only (never port numbers); `ServerProfile` gains `portKnock: SecretRef? = null` so pre-existing stored profiles read cleanly as `null` with no secrets in plain DataStore; `PortKnockCodec` round-trips `PortKnockConfig` to and from `SecretStore` bytes, rejects malformed or oversized payloads, and wipes temporary byte buffers; JVM and storage tests pass | `CI` |

**G2 (parallel, after G1): SSH knocker, `ConnectionManager` reconnect wiring and ServerForm UI**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P17.2 | SSH `PortKnocker` (`core/ssh`) and single-IP pre-connect knocking in `SshjConnector` | P17.1 | `core/ssh/…/api/SshConnector.kt` (`SshConnectOptions.portKnock` and optional best-effort close-knock helper), `core/ssh/…/connect/SshjConnector.kt`, `core/ssh/…/knock/PortKnocker.kt` (new), `core/ssh/src/test/…/knock/` (new), `core/ssh/src/test/…/connect/SshjConnectorTest.kt`, `core/testing/…/ssh/FakeSsh.kt` (recording knock options if needed), `docs/PHASES.md` (this row) | Tests first: `SshjConnector` resolves `target.host` once and passes that exact `InetAddress` to `PortKnocker.knock` before `client.connect(address, target.port)` so knock packets and SSH always hit the same IP (never a second DNS lookup and never another host); TCP steps open a short-timeout `Socket` to `(address, port)` and close immediately (treating `ConnectException`/timeout on closed ports as expected); UDP steps send an empty datagram via an ephemeral `DatagramSocket` and close immediately (`D10`); `stepDelayMillis` waits between steps and `postKnockDelayMillis` waits after the last step, all inside the connect `Budget` and honouring coroutine cancellation; optional close-sequence helper runs best-effort within a short bounded timeout; nothing logs ports or addresses; tests against local loopback TCP and UDP listeners verify exact step order, timing, single-IP delivery, closed-port tolerance and cancellation; `./gradlew :core:ssh:test :core:testing:test` pass | `PI` |
| P17.3 | Wire encrypted port knocking into `ConnectionManager` (connect, reconnect, explicit disconnect) and profile deletion | P17.1 | `core/remote/…/connection/ConnectionManager.kt`, `core/remote/src/test/…/connection/`, `feature/connect/logic/…/serverlist/DefaultServerListPresenter.kt` (deleting `profile.portKnock` secret on profile delete only), `feature/connect/logic/src/test/…/serverlist/`, `docs/PHASES.md` (this row) | Tests first: before every SSH connect attempt (initial connect, manual retry, automatic reconnect, foreground/network resume and process-death restore), `ConnectionManager` loads and decodes `profile.portKnock` from `SecretStore` (failing cleanly with `SecretMissing` or `SecretUnreadable` if the referenced secret is missing or corrupt rather than silently skipping it), passes it in `SshConnectOptions` and wipes temporary bytes in `finally`; optional `closeSteps` run best-effort only on explicit user `disconnect()`, never on unexpected network drops or reconnects; deleting a server profile deletes its `portKnock` secret from `SecretStore`; `./gradlew :core:remote:test :feature:connect:logic:test` pass | `PI` |
| P17.4 | Server form UI for optional port knocking (`knockd`) | P17.1 | `feature/connect/logic/…/contract/ServerFormContract.kt`, `feature/connect/logic/…/serverform/DefaultServerFormPresenter.kt`, `feature/connect/logic/src/test/…/serverform/`, `feature/connect/ui/…/serverform/`, `feature/connect/ui/src/test/…/serverform/`, `strings_connect_serverform.xml` (EN and TR), `docs/PHASES.md` (this row) | Tests first: `ServerFormScreen` adds a collapsible optional "Port knocking (knockd)" section (off by default) with an ordered list of 1 to 8 open steps (port number and TCP/UDP selector), step delay and post-knock delay fields, and an optional close sequence (0 to 8 steps); input validation rejects out-of-range ports, more than 8 steps and out-of-range delays; editing a profile loads its existing knock config from `SecretStore` without printing ports in state `toString`; saving writes the encoded config to `SecretStore` and stores only its `SecretRef` on `ServerProfile`, and turning port knocking off deletes the old secret; a short calm note states that `knockd` hides the SSH port from scanners and does not replace SSH keys; TR/EN parity, 48 dp targets, TalkBack, JVM and Robolectric tests in both languages pass | `CI` |

**G3 (after G2): Release audit exception (`D10`) and documentation**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P17.5 | Release audit exception (`D10`) and docs for optional port knocking (`knockd`) | P17.2, P17.3, P17.4 | `scripts/audit_release.py` (narrow `NETWORK_CODE` and `DatagramSocket` allowance for `core/ssh/…/knock/PortKnocker.kt` only), `scripts/tests/test_audit_release.py`, `docs/SECURITY-MODEL.md`, `docs/SECURITY-MODEL.tr.md`, `docs/INSTALL.md`, `docs/INSTALL.tr.md`, `README.md`, `README.tr.md`, `CHANGELOG.md` (the `## [Unreleased]` section only), `scripts/tests/test_user_docs.py`, `docs/PHASES.md` (this row and the P17 summary) | `audit_release.py` permits `Socket` and `DatagramSocket` strictly inside `core/ssh/…/knock/PortKnocker.kt` (`D10`) and still fails if a `DatagramSocket` or listening socket appears anywhere else (pinned by a faulty-sample test in `test_audit_release.py`); `SECURITY-MODEL.md` and `SECURITY-MODEL.tr.md` document that knock sequences are stored encrypted in `SecretStore`, sent only to the profile's resolved SSH host IP, are not an encrypted authentication mechanism (passive observers can replay them; never a substitute for SSH keys or VPNs), and note mobile CGNAT/UDP caveats; `INSTALL*.md`, `README*.md` and `CHANGELOG.md` (`## [Unreleased]` -> `Added`) document optional `knockd` support in both languages with matching heading structure; `python3 scripts/check_boundaries.py`, `python3 scripts/check_strings.py`, `python3 scripts/audit_release.py` and `python3 -m unittest discover -s scripts/tests` all exit 0 | `PY` |

`CP17`: push, `ci.yml` and `emulator.yml` green, `PHONE`: connect and automatically reconnect after sleep/network switch to a real server protected by `knockd` (mixed TCP/UDP sequence), and verify profile deletion removes the stored knock secret.

### P18: Native Compose visual refresh, biometric app lock, one-tap send to chat and image attachments

P18 refreshes the shared Compose theme and top bars in development builds after v0.2.0 and adds an optional biometric / device-credential app lock. "Send to chat" adds preview console entries, file excerpts and Git diffs to the active draft without submitting it. File and diff actions also attach the project-relative path separately. Chat prompts can include up to four images from the Android picker or live preview viewport, prepared in memory without EXIF/GPS metadata. No new module; one new AndroidX dependency (`androidx.biometric:biometric`) added in its own group (`G1`).

**G0 (independent after P17.5): Native Compose visual refresh — can ship ahead of G1–G4**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P18.10 | Refresh light and dark themes and improve top-bar contrast | P17.5 | `core/ui/…/theme/`, `core/ui/…/component/PhopencodeScaffold.kt`, `feature/chat/ui/…/ChatScreen.kt` (top bar only), `feature/chat/ui/…/actions/` (top-bar actions only), corresponding UI tests in `core/ui/src/test/` and `feature/chat/ui/src/test/` | Tests first: Chat and Sessions use shared light/dark foreground colors on subtly tinted top bars. Robolectric tests verify live theme changes, contrast against the bar (at least 4.5:1 for text and 3:1 for enabled Files, Git and overflow icons), visibly distinct disabled states, 48 dp targets and TR/EN TalkBack labels and states. | `CI` |

**G1 (new dependency — runs alone)**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P18.1 | Add `androidx.biometric` to the version catalog, `:app` and license notices | P17.5 | `gradle/libs.versions.toml` (`androidx-biometric` version and library entry only), `app/build.gradle.kts` (the `androidx.biometric` dependency only), `THIRD_PARTY_NOTICES.md` (the `androidx.biometric` entry only), `feature/settings/ui/…/licenses/ThirdPartyLibraries.kt` (the `androidx.biometric` entry only), `feature/settings/ui/src/test/resources/licenses/release-runtime-classpath.txt` (the `androidx.biometric` line only), `docs/PHASES.md` (this row) | `androidx.biometric:biometric:1.4.0` (Apache-2.0) is added to `gradle/libs.versions.toml` and `app/build.gradle.kts`, and recorded in `THIRD_PARTY_NOTICES.md`, `ThirdPartyLibraries.kt` and `release-runtime-classpath.txt`; no JVM module gains an Android dependency; `./gradlew jvmCheck functionalTest`, `python3 scripts/check_boundaries.py`, `python3 scripts/audit_release.py` and Android `ThirdPartyNoticesTest` pass | `CI` |

**G2 (parallel, after G1): Contracts, storage and opencode image-attachment API**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P18.2 | App lock settings in storage and Settings UI | P18.1 | `core/storage-api/…/SettingsRepository.kt`, `core/storage/…/repo/DataStoreSettingsRepository.kt`, `core/testing/…/storage/FakeStorage.kt` (settings fake only), `core/testing/…/contract/StorageContracts.kt` (settings cases only), `app/src/test/…/ThemeSettingsFake.kt` (new members only), `feature/settings/logic/…/contract/PreferencesContract.kt`, `feature/settings/logic/…/prefs/DefaultPreferencesPresenter.kt`, `feature/settings/logic/src/test/**`, `feature/settings/ui/…/prefs/` (`PreferencesScreen.kt`, `PreferencesTags.kt`), `feature/settings/ui/…/SettingsModule.kt`, `feature/settings/ui/src/test/**`, `strings_settings_prefs.xml` (EN and TR), `docs/PHASES.md` (this row) | Tests first: `AppSettings` gains `appLockEnabled: Boolean = false` and `appLockGraceSeconds: Int = DEFAULT_APP_LOCK_GRACE_SECONDS` (options: immediate `0`, `60`, `300`); `SettingsRepository` gains `setAppLock(enabled, graceSeconds)`; settings files written before the change read as `false` / default; `deleteAllData()` resets both to defaults; the Settings screen adds an App lock toggle and grace-period selector; enabling checks device authentication availability through a `BiometricManager` port (`BIOMETRIC_STRONG or DEVICE_CREDENTIAL`, with API 26-29 fallback `BIOMETRIC_WEAK or DEVICE_CREDENTIAL`) and refuses with a clear message if no screen lock is enrolled (so a user cannot lock themselves out); disabling requires passing an authentication prompt first; TR/EN parity, 48 dp targets, TalkBack, JVM and Robolectric tests in both languages pass | `CI` |
| P18.3 | In-memory `ChatHandoff` contract and snippet formatters in `core/navigation` | P17.5 | `core/navigation/…/ChatHandoff.kt` (new), `core/navigation/src/test/…/ChatHandoffTest.kt` (new), `docs/PHASES.md` (this row) | Tests first: pure-JVM `ChatHandoffPayload` carries an optional text snippet (capped at 8 KiB), an optional project-relative file path and an optional in-memory `PendingImage(bytes, mimeType, fileName)` (capped at 4 MiB, allowed types `image/png`, `image/jpeg`, `image/webp`); `toString` masks text and image bytes; `ChatHandoffStore` keeps at most one pending payload per `sessionId` in memory only (never serialized to disk or Android `Bundle`), supports `offer`, single-shot `consume` and `clear`; pure formatting helpers build bounded Markdown snippets for preview console entries (with secrets already stripped) and file/diff excerpts; `./gradlew :core:navigation:test` passes | `PI` |
| P18.4 | Verify opencode V2 image attachment wire format and extend `MessageApi` and `HttpMessageApi` | P16.4 | `docs/opencode-api-notes.md` (the image attachment contract only), `core/api/…/MessageApi.kt`, `core/api-http/…/message/` (`RequestBodies.kt`, `HttpMessageApi.kt`, `MessageWire.kt`), `core/api-http/src/test/…/message/`, `core/testing/…/` (prompt fakes and contract cases only), `docs/PHASES.md` (this row) | First verify against opencode 2.2+ how `POST /api/session/{id}/prompt` accepts image attachments (e.g., `data:<mime>;base64,...` in `PromptInput.FileAttachment.uri` or an explicit MIME/data object) and document the verified wire shape and limits in `docs/opencode-api-notes.md`. Tests first: `Prompt` gains `images: List<PromptImage> = emptyList()` where `PromptImage(bytes, mimeType, name)` enforces allowed image MIME types (`image/png`, `image/jpeg`, `image/webp`) and a max payload size cap, and masks bytes in `toString`; `HttpMessageApi.prompt` encodes attached images into the verified wire shape on the non-repeatable `POST`, leaves the body unchanged when `images` is empty, and logs neither bytes nor base64 text; `./gradlew :core:api:test :core:api-http:test :core:testing:test` pass | `PI` |

**G3 (parallel, after G2): App lock overlay, chat image picker and one-tap send-to-chat integrations**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P18.5 | Biometric / device-credential app lock controller and `MainActivity` lock overlay | P18.1, P18.2 | `app/…/lock/` (new: `AppLockController.kt`, `BiometricAuthenticator.kt`, `LockOverlay.kt`, `LockTags.kt`), `app/…/MainActivity.kt` (hosting lock overlay and foreground/background lock checks), `app/…/di/AppLockModule.kt` (new), `app/…/di/AppModules.kt` (registering `appLockModule` only), `app/src/main/res/values/strings_app.xml` and `values-tr/strings_app.xml` (lock strings only), `app/src/test/…/lock/`, `docs/PHASES.md` (this row) | Tests first: `AppLockController` (tested with a fake monotonic clock) starts locked on cold launch when `appLockEnabled` is true, locks after returning from background once elapsed time exceeds `appLockGraceSeconds`, and never re-locks on configuration changes (rotation); while locked, `LockOverlay` covers `AppNavHost` completely (including deep links such as `phopencode://pending`), hides underlying nodes from TalkBack (`invisibleToUser` / modal cover), shows only the app logo, title and an "Unlock" button (zero host, server, session or chat content), and triggers `BiometricPrompt` (`BIOMETRIC_STRONG or DEVICE_CREDENTIAL`, API 26-29 fallback `BIOMETRIC_WEAK or DEVICE_CREDENTIAL`) on resume and button tap; unlocks only on authentication success; never stores a PIN or password of its own; handles OS screen-lock removal gracefully without exposing content; TR/EN parity, 48 dp targets, TalkBack, Robolectric tests in both languages pass | `CI` |
| P18.6 | Chat composer: consume `ChatHandoff` and attach images via Photo Picker with EXIF/GPS stripping | P18.3, P18.4 | `feature/chat/logic/…/contract/ComposerContract.kt`, `feature/chat/logic/…/composer/DefaultComposerPresenter.kt`, `feature/chat/logic/src/test/…/composer/`, `feature/chat/ui/…/composer/` (`Composer.kt`, `ComposerTags.kt`, `ImageAttachmentReader.kt` [new]), `feature/chat/ui/…/ChatGraph.kt` (consuming `ChatHandoffStore` and image picker only), `feature/chat/ui/…/ChatModule.kt`, `feature/chat/ui/src/test/…/composer/`, `strings_chat_composer.xml` (EN and TR), `app/…/di/CoreModules.kt` (binding singleton `ChatHandoffStore` and clearing it on server switch / wipe only), `docs/PHASES.md` (this row) | Tests first: opening or resuming `ChatRoute.Chat` consumes any pending `ChatHandoffStore` payload for that `sessionId` (appending text snippet cleanly after any existing draft, attaching file path and/or image); composer adds an "Attach image" button using Android's `PickVisualMedia` picker (requiring no storage permission); `ImageAttachmentReader` reads off the main thread, rejects non-image MIME types and oversized streams, downscales to at most 2048 px on the long edge and re-encodes to PNG/JPEG/WebP under 4 MiB, stripping all EXIF/GPS metadata; composer displays removable thumbnail chips (up to 4 images per prompt, clear error on rejected files), allows sending an image with or without draft text, sends through `MessageApi.prompt`, and clears in-memory image bytes on send, remove or screen close (never writing images to disk cache); `ChatHandoffStore` clears on server switch and `deleteAllData()`; TR/EN parity, 48 dp targets, TalkBack, JVM and Robolectric tests in both languages pass | `CI` |
| P18.7 | Send live preview console entries and viewport screenshots to the active chat | P18.3, P18.4 | `feature/preview/logic/…/contract/PageContract.kt`, `feature/preview/logic/…/page/DefaultPagePresenter.kt`, `feature/preview/logic/src/test/…/page/`, `feature/preview/ui/…/PreviewGraph.kt` (detecting an active `ChatRoute.Chat` on the back stack and popping back to it), `feature/preview/ui/…/PreviewModule.kt`, `feature/preview/ui/…/page/` (`PageScreen.kt`, `PageTags.kt`, `PreviewScreenshot.kt` [new], `console/`), `feature/preview/ui/src/test/…/page/`, `strings_preview_page.xml` (EN and TR), `docs/PHASES.md` (this row) | Tests first: when `ChatRoute.Chat` is on the back stack, (1) every console entry in the preview console panel offers a "Send to chat" action that formats the secret-redacted entry (`level`, `kind`, redacted `url`, `message`), offers it to `ChatHandoffStore` for that chat's `sessionId` and pops back to `ChatRoute.Chat`; (2) the preview top bar/menu offers "Send screenshot to chat" that captures only the visible `PreviewWebView` viewport into a bounded in-memory PNG/JPEG (at most 2048 px and 4 MiB, never writing to disk, never capturing app chrome, failing cleanly with a short notice if the view is not ready), offers it to `ChatHandoffStore` and pops back to `ChatRoute.Chat`. Both actions are hidden when no `ChatRoute.Chat` is on the back stack (for example when opened from `SessionList`). Neither the bridge secret nor screenshot bytes are logged; TR/EN parity, 48 dp targets, TalkBack, JVM and Robolectric tests in both languages pass | `CI` |
| P18.8 | Send file viewer lines and Git diff hunks to the active chat | P18.3 | `feature/files/ui/…/FilesGraph.kt` (detecting active `ChatRoute.Chat` on the back stack and returning to it), `feature/files/ui/…/viewer/` (`ViewerScreen.kt`, `ViewerText.kt`), `feature/files/ui/src/test/…/viewer/`, `strings_files_viewer.xml` (EN and TR), `feature/git/ui/…/GitGraph.kt` (detecting active `ChatRoute.Chat` on the back stack and returning to it), `feature/git/ui/…/diff/` (`DiffScreen.kt`, `DiffSupport.kt`, `DiffTags.kt`), `feature/git/ui/src/test/…/diff/`, `strings_git_diff.xml` (EN and TR), `docs/PHASES.md` (this row) | Tests first: when `ChatRoute.Chat` is on the back stack, (1) `ViewerScreen` offers "Send to chat" (for the file or a selected line/excerpt, bounded in length) that puts the project-relative path and optional formatted excerpt into `ChatHandoffStore` for that chat and pops back to `ChatRoute.Chat`; (2) `DiffScreen` offers "Send to chat" per file and per hunk (bounded in length, keeping file path and hunk header) that puts the formatted diff excerpt and file path into `ChatHandoffStore` and pops back to `ChatRoute.Chat`. Both actions are hidden when opened from `SessionList` with no `ChatRoute.Chat` on the back stack; no file or diff text is logged; TR/EN parity, 48 dp targets, TalkBack, Robolectric tests in both languages pass | `CI` |

**G4 (after G3): Documentation, security model and release audit**

| Task | Goal | Depends on | Owned paths | Acceptance tests | Test |
|---|---|---|---|---|---|
| P18.9 | Update docs, security model, changelog and release audit for P18 | P18.5, P18.6, P18.7, P18.8, P18.10 | `docs/SECURITY-MODEL.md`, `docs/SECURITY-MODEL.tr.md`, `docs/INSTALL.md`, `docs/INSTALL.tr.md`, `README.md`, `README.tr.md`, `CHANGELOG.md` (the `## [Unreleased]` section only), `scripts/audit_release.py` (only if new biometric/picker checks are needed), `scripts/tests/test_user_docs.py`, `docs/PHASES.md` (this row and the P18 summary) | `SECURITY-MODEL.md` and `SECURITY-MODEL.tr.md` document the optional biometric / device-credential app lock (replacing "has no lock of its own"), EXIF/GPS stripping and in-memory-only handling of chat image and preview screenshot attachments, and bounded in-memory chat handoff; `README*.md`, `INSTALL*.md` and `CHANGELOG.md` (`## [Unreleased]` -> `Added`) describe the three new features in both languages with matching heading structure; the changelog also notes the visual refresh under `Changed`; `python3 scripts/check_boundaries.py`, `python3 scripts/check_strings.py`, `python3 scripts/audit_release.py` and `python3 -m unittest discover -s scripts/tests` all exit 0 | `PY` |

`CP18`: push, `ci.yml` and `emulator.yml` green, `PHONE`: switch between light and dark themes in Chat and Sessions and check Files, Git and overflow for contrast, enabled/disabled states and TalkBack feedback; enable biometric app lock and verify lock after grace period and on deep link; send a preview console error, a preview screenshot, a file excerpt and a Git diff hunk to an active chat; attach a phone photo and confirm EXIF/GPS metadata is stripped before sending.

## Parallelism summary

| Phase | Tasks | Groups (task count) | Widest group | On Pi | CI/EMU only |
|---|---|---|---|---|---|
| P0 | 7 | 3, 1, 3 | 3 | 6 | 1 |
| P1 | 10 | 1, 6, 2, 1 | 6 | 7 | 3 |
| P2 | 11 | 1, 4, 4, 2 | 4 | 11 | 0 |
| P3 | 10 | 1, 4, 3, 1, 1 | 4 | 9 | 1 |
| P4 | 15 | 3, 6, 6 | 6 | 7 | 8 |
| P5 | 7 | 1, 6 | 6 | 4 | 3 |
| P6 | 14 | 2, 6, 6 | 6 | 7 | 7 |
| P7 | 15 | 1, 6, 6, 2 | 6 | 8 | 7 |
| P8 | 15 | 3, 6, 6 | 6 | 8 | 7 |
| P9 | 15 | 3, 6, 6 | 6 | 9 | 6 |
| P10 | 11 | 1, 6, 2, 2 | 6 | 5 | 6 |
| P11 | 12 | 4, 3, 5 | 5 | 10 | 2 |
| P12 | 11 | 1, 3, 3, 1, 1, 1, 1 | 3 | 6 | 5 |
| P13 | 24 | 1, 3, 2, 4, 3, 5, 4, 1, 1 | 5 | 15 | 9 |
| P14 | 3 | 1, 2 | 2 | 1 | 2 |
| P15 | 17 | 1, 5, 4, 2, 1, 1, 2, 1 | 5 | 14 | 3 |
| P16 | 15 | 2, 4, 4, 2, 3 | 4 | 7 | 8 |
| P17 | 5 | 1, 3, 1 | 3 | 3 | 2 |
| P18 | 10 | 1, 1, 3, 4, 1 | 4 | 3 | 7 |
| Total | 227 | 80 groups | 6 | 140 | 87 |

`logic` and `ui` tasks run at the same time after the contract. The group limit is for the Pi; on a stronger machine, consecutive groups of the same phase can be merged, since the dependency column is sufficient.

Phases run in numerical order. For a phase to finish, its checkpoint must also be green.

## Traceability

| No | Request | Tasks |
|---|---|---|
| 1 | Connecting through `opencode serve` and running the project | P2.1-P2.11, P3.7-P3.9, P4.12-P4.15, P6.3-P6.6, P6.9, P6.10, P6.13, P6.14 |
| 2 | Using and seeing all features | P2.7, P7.4-P7.5, P7.8-P7.15, P10.2-P10.7 |
| 3 | Token usage | P1.1, P2.9, P5.2, P6.11, P6.12 |
| 4 | AI reasoning | P2.9, P6.7, P6.8 |
| 5 | Viewing folders, highlighting, Markdown | P8.1, P8.3-P8.7, P8.14, P8.15, P6.2 |
| 6 | SSH connection | P3.1-P3.10, P4.1, P4.2, P4.4-P4.11 |
| 7 | Opening sessions, seeing subagents in detail | P5.4, P5.5, P7.6, P7.7 |
| 8 | Nice UI | P1.6, P1.9, P4.5, P6.4, P12.1, P12.2, P18.10 |
| 9 | Answering multiple-choice questions | P2.6, P7.2, P7.3 |
| 10 | Creating and deleting sessions | P2.4, P5.2-P5.7 |
| 11 | File transfer | P3.4, P8.8-P8.13 |
| 12 | Managing Git changes and history | P2.8, P9.1-P9.15 |
| Extra | Notification service | P11.1-P11.12 |
| Extra | Turkish/English UI | P0.7, P1.10, P10.8, P10.9, the `strings_*.xml` pair of each screen |
| Extra | GitHub Actions and Releases | P0.6, P3.10, P12.5, P12.7, P12.9 |
| Extra | MIT, README, repository skeleton | P0.1, P12.3, P12.6 |
| Extra | Security and release audit | P12.4, P12.8 |
| Extra | Live preview of a web frontend running on the server | P13.1-P13.22 |
| Extra | First-run guide and a one-time live preview notice | P13.23, P13.24, P14.1-P14.3 |
| Extra | Post-v0.2.0 security hardening, feature fixes and release hygiene | P16.1-P16.15 |
| Extra | Optional port knocking (`knockd`) | P17.1-P17.5 |
| Extra | Biometric app lock, one-tap send to chat and image attachments | P18.1-P18.9 |
| Extra | Infrastructure and contracts | P0.2-P0.5, P1.2-P1.5, P1.7, P1.8, P4.3, P5.1, P6.1, P7.1, P8.2, P10.1 |

## Out of scope (first release)

- Terminal from the phone (PTY).
- Git stash, merge conflict resolution, rebase.
- Adding or connecting MCP servers, provider credential management.
- UnifiedPush and built-in push; notifications arrive through the ntfy app.
- Building the APK on the Pi.
- opencode V1 support (if D1 went the other way, the P2 and P11 endpoints would change according to the V1 column in the notes; the task structure stays the same).
