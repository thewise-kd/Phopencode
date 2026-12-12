# Code review guidelines

Phopencode is a public Android app (Kotlin + Jetpack Compose) with a Python
notification helper (`helper/notifyd`) for managing a remote `opencode serve`
instance over SSH.

Focus on real defects: wrong behaviour, crashes, races, resource leaks,
security vulnerabilities, broken module boundaries, missing tests for changed
behaviour, and violations of the repository invariants below.

## Architecture and module boundaries

- Modules must apply convention plugins from `build-logic/`
  (`phopencode.jvm.library`, `phopencode.feature.logic`,
  `phopencode.serialization`, `phopencode.android.library`,
  `phopencode.android.compose`, `phopencode.feature.ui`,
  `phopencode.android.application`), never AGP or Kotlin plugins directly.
- JVM modules (`core/` JVM libraries and `feature/*/logic`) must never take
  `android.*` or `androidx.*` dependencies or imports, directly or transitively.
- Feature modules must not import or depend on other feature modules; shared
  contracts belong in `core/`.
- Do not break builds without an Android SDK: `settings.gradle.kts` includes
  Android modules only when an SDK directory is configured.

## Security invariants

- **No secrets in the repository:** This repository is public. Flag any real
  server host/IP, private key, password, token, or real `ntfy` topic in code,
  resources, tests, docs, or configs. Test keys must be generated at runtime.
- **SSH and remote execution:** Host-key verification must stay strict
  (trust-on-first-use with hard refusal on key change). Never weaken SSH
  algorithms, timeouts, or credential handling. Every remote shell command,
  file path, SFTP path, Git argument, and HTTP path segment must be safely
  quoted/validated against injection and path traversal.
- **Network isolation:** The app communicates with the server only over SSH
  (no local listening sockets except the live-preview `127.0.0.1` bridge while
  the preview screen is open, gated by a per-session secret; the only planned
  non-SSH socket exception is optional `knockd` port knocking strictly in
  `core/ssh`). `helper/notifyd` must send notifications over HTTPS only and
  must not contact non-loopback plain HTTP `opencode` endpoints.
- **Live preview WebView isolation:** Preserve `127.0.0.1` loopback binding,
  per-session bridge secret checks, origin/request gating (including Service
  Workers), safe HTTP header rewriting (no out-of-band reporting/egress
  headers or open redirects), disabled file/content access, no unsafe JS
  bridges, and explicit user confirmation for external links.
- **Android storage, logging, and components:** Credentials, private keys,
  passphrases, and `ntfy` settings must live only in Tink / Android Keystore
  encrypted storage (`no_backup`), never in DataStore, SharedPreferences, logs,
  crash output, or notifications. Keep `android:allowBackup="false"`, strict
  backup exclusion rules, safe intent handling (`CATEGORY_BROWSABLE` for web
  links, no unsafe exported components), and zero sensitive data (prompts,
  code, file names, AI output, secrets) in logs or `ntfy` payloads.
- **CI and supply chain:** Pin GitHub Actions to full commit SHAs, verify
  downloaded artifacts/wrappers, and avoid unsafe shell patterns in installer
  or CI scripts.

## Repository conventions

- **Language:** Code, comments, docs, scripts, and tooling instructions must be
  in English.
- **TR/EN string parity:** Every user-facing Android string resource added,
  renamed, or removed in `res/values/` must have a matching change in
  `res/values-tr/` (and vice versa).
- **Tests:** Behaviour changes and bug fixes must come with tests that verify
  the change; never weaken existing tests to make a change pass.
- **Protected tooling:** Changes should not weaken `.claude/scripts/` or
  `scripts/audit_release.py` checks.

## Out of scope

- Pure style preferences, formatting nits, or praise/summaries.
- Unrelated issues in untouched files unless the change directly breaks them.
