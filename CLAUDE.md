# phopencode

Public Android app for managing, from a phone, opencode running on a server with `opencode serve`.

Stack: Kotlin + Jetpack Compose, Android only.

## Build

Needs JDK 21 (`docs/dev-setup/jdk.md`). No Android SDK on the Pi: Android modules are included in Gradle only when `ANDROID_HOME`, `ANDROID_SDK_ROOT` or `sdk.dir` in `local.properties` names an existing directory.

- `./gradlew jvmCheck`: tests all JVM modules and checks the wrapper and the version catalog. Needs no SDK.
- `./gradlew :<module>:test`: one module, for example `:core:api-http:test` or `:feature:chat:logic:test`.
- `./gradlew functionalTest`: runs copies of the real build to prove the module map, the Android guard and library compatibility. Slow (minutes); run it after changing `build-logic/`, the catalog or a module build file.
- `gradle/verify-wrapper.sh --online`: compares the wrapper with the hashes Gradle publishes. Run it after a wrapper upgrade, before `./gradlew`.

Modules apply convention plugins from `build-logic/`, never AGP or Kotlin directly: `phopencode.jvm.library`, `phopencode.feature.logic`, `phopencode.serialization`, `phopencode.android.library`, `phopencode.android.compose`, `phopencode.feature.ui`, `phopencode.android.application`. A JVM module that takes an Android dependency, directly or transitively, fails its own compile.

## Tasks

The task list is in `docs/PHASES.md`; IDs have the form `P<phase>.<number>` (e.g. `P2.3`).

## Agents

- `orchestrator`: inherits the main session's model and effort (`model: inherit`); writes no code; assigns tasks (in parallel when possible), manages the PR branch, pushes completed tasks, and triages Kerpeten PR review findings on GitHub.
- `coder`: runs on `claude-opus-5-5` with `effort: high`; writes tests and code in an isolated worktree, fixes accepted review findings, and commits when told to.

Code and security review happen on the GitHub PR via Kerpeten, following `REVIEW.md` and `.kerpeten.yml`.

## Task flow

1. Create one branch from `development` and one GitHub PR against `development` per assigned unit of work (a single task gets a task branch/PR such as `task/p16.1`; a phase or parallel group gets a phase/group branch/PR such as `phase/p16`). Never push to `master` or directly to `development`; only push to branches created from `development`.
2. `orchestrator` assigns tasks from `docs/PHASES.md` to `coder`. Independent tasks in the same parallel group run concurrently in separate worktrees.
3. `coder`: test first, then code, strictly inside the task's owned paths, and run the relevant tests.
4. `orchestrator` verifies scope and diff, has `coder` make one commit per task (not per test), brings the commit onto the PR branch, pushes the branch, and opens or updates the PR against `development`.
5. Kerpeten reviews the PR on GitHub. `orchestrator` inspects Kerpeten's comments:
   - Real issues worth fixing: `orchestrator` sends them to `coder`, verifies tests and scope, commits and pushes the fix to the PR branch, and rechecks Kerpeten's review.
   - Findings not worth fixing: `orchestrator` does not change code; it replies briefly on the GitHub PR comment with the reason and notes them in the summary to the user.
6. Leave the PR open once review is settled; never merge a PR without the user's explicit approval, and never push to `master` or directly to `development`.

## Rules

- Language: everything in the repository is in English: code, commit messages, agent, skill and hook instructions, and documents. The app's user-facing strings ship in Turkish and English, because `docs/PHASES.md` requires TR/EN string parity.
- Secrets: the repository is public. Never commit server addresses, keys, passwords or the ntfy topic.
- Commit trailers: never add a `Claude-Session:` trailer (a claude.ai session link) to commit messages or pull request descriptions. `Co-Authored-By` stays allowed.
