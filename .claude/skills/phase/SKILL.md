---
description: Run every unfinished task of a phase from docs/PHASES.md, group by group with independent tasks in parallel, push each task to a phase PR branch, and handle Kerpeten PR review on GitHub.
argument-hint: <phase-number, e.g. 2>
disable-model-invocation: true
---

Run phase `$ARGUMENTS`.

Stay in this main session and call `coder` yourself with the Agent tool. Do not spawn `orchestrator` as a subagent.

## Before the first group

1. Read `.claude/agents/orchestrator.md` and follow its workflow for every task. It owns the order of the steps, so if this session already runs as `orchestrator`, go on to the next step.
2. Read the phase in `docs/PHASES.md` and list its parallel groups in order. Stop and say so if the phase is missing or its groups are unclear.
3. Drop every task that `git log --oneline -E --grep='^<id>([^0-9]|$)'` already finds.
4. Stop and ask if `git status --short` shows changes, because they would end up in a task's commit.
5. Ensure you are on the phase PR branch (for example `phase/p<phase-number>`) branched from `development`. Never push to `master` or directly to `development`; only push to branches created from `development`.

Give every `coder` the task ID, the task's full text from `docs/PHASES.md`, its owned paths, and the base commit. Each commit subject starts with the task ID, followed by a colon, because step 3 finds finished tasks that way.

## Each group

Finish a group completely before starting the next one, because later groups build on its commits.

Run the tasks left in the group concurrently (at most 6 tasks and at most 4 running Gradle on the Pi). `coder` always works in its own worktree, because tasks would otherwise share one index and one set of uncommitted changes.

1. Start one `coder` per task in a single message. Record each task's agent ID, worktree path, and branch from the result.
2. Inspect each finished worktree with `git status --short -uall` and `git diff` to verify owned paths, task scope, and tests. Send any scope or test issues back to the same `coder` with SendMessage.
3. Tell each verified `coder` (using SendMessage and its agent ID) to make the one task commit.
4. Leave the worktrees in place until all tasks in the group have committed (or stopped).

Then bring the commits onto the phase PR branch one at a time, in the order `docs/PHASES.md` lists the tasks:

1. Run `git cherry-pick <branch>`. On a conflict, run `git cherry-pick --abort`, keep that worktree, and tell the same `coder` with SendMessage to rebase onto the phase branch, resolve the conflict, rerun the tests, and report the new commit. Inspect `git show <new-commit>` to verify scope, then repeat this step. A conflict alone does not fail the task.
2. Remove the worktree with `git worktree remove .claude/worktrees/<name>`.
3. Delete its branch with `git branch -D <branch>`.
4. Push the phase branch (`git push -u origin <phase-branch>`) and open the GitHub PR against `development` if it does not exist yet.

## Kerpeten PR review

After pushing the completed tasks to the phase PR, inspect Kerpeten's review and inline comments on GitHub:

- Real issues worth fixing: send them to `coder`, verify diff/scope and tests, commit and cherry-pick the fix onto the phase branch, and push so Kerpeten re-reviews (up to 3 fix rounds).
- Findings not worth fixing: do not change code; post a brief factual reply on the GitHub PR comment explaining why, and include them in the final report.

## When a task fails

Let the other tasks of the group finish and bring their commits onto the phase branch, then stop. Do not start the next group, since it may depend on the failed task.

## Report

Leave the PR open; never merge without the user's explicit approval. Finish with the PR URL, branch name, one line per task (commit hash or why it stopped), any worktree kept, Kerpeten findings fixed, and Kerpeten findings intentionally left unfixed with reasons.
