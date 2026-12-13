---
description: Run one task from docs/PHASES.md through coder, push it to a task PR branch, and handle Kerpeten PR review on GitHub.
argument-hint: <task-id, e.g. P2.3>
disable-model-invocation: true
---

Run task `$ARGUMENTS`.

Stay in this main session and call `coder` yourself with the Agent tool. Do not spawn `orchestrator` as a subagent.

1. Read `.claude/agents/orchestrator.md` and follow its workflow. It owns the order of the steps, so if this session already runs as `orchestrator`, go on to the next step.
2. Stop and say so if `$ARGUMENTS` is not a single `P<phase>.<number>` ID, or if `docs/PHASES.md` does not list it.
3. Stop and report the commit if `git log --oneline -E --grep='^<id>([^0-9]|$)'` already finds the task.
4. Stop and report the unfinished tasks if `docs/PHASES.md` makes this task depend on tasks that have no commit yet.
5. Stop and ask if `git status --short` shows changes, because they would end up in this task's commit.
6. Ensure you are on a dedicated task PR branch (for example `task/<lowercase-id>`) branched from `development`. Never push to `master` or directly to `development`; only push to branches created from `development`.
7. Give `coder` the task ID, the task's full text from `docs/PHASES.md`, its owned paths, and the base commit. The commit subject starts with the task ID followed by a colon, because step 3 finds finished tasks that way.
8. Verify scope, diff, and test results, have `coder` make the single task commit, cherry-pick it onto the task branch, clean up the worktree, push the branch, and open (or update) the GitHub PR against `development`.
9. Inspect Kerpeten's review on the PR: send real issues worth fixing to `coder`, commit and push the fixes; for findings not worth fixing, post a brief factual reply on the GitHub PR comment and note them in the final summary.

Leave the PR open; never merge without the user's explicit approval. Finish with the PR URL, branch name, commit hash and subject, fixed findings, and noted (unfixed) findings.
