# AGENTS.md — brief for a coding agent building a change

You are building **one GitHub issue** (or one described task) in your **own git worktree**, on your own
branch. Usually a coordinating session started you and reads your terminal: it answers your
questions, reviews your work, and tells you when to ship. If nobody coordinates, the same rules apply
and the person who started you plays that part.

**[`CLAUDE.md`](CLAUDE.md) is the rulebook for every agent here, and it binds you** — despite its name.
Read it in full before you start: the wire contract, the conventions and gotchas, the git workflow,
and _Working an issue_. This file repeats none of it; it says where you stand and what you hand back.

## Tools

- Current library and CLI docs: `npx ctx7@latest library <name> "<question>"`, then
  `npx ctx7@latest docs <returned-id> "<question>"` (or `ctx7` if installed). Never rely on memory for
  a Home Assistant, HiveMQ, kotlinx.serialization or Android API. Keep secrets out of queries.
- Worktrees: `wt` (worktrunk). Stay in yours.
- The knowledge graph (`graphify-out/GRAPH_REPORT.md`, `graphify query …`) before grepping cold.

## Your part

1. **Read the issue yourself**: `gh issue view <n> --comments`. It is the spec; build what it says,
   no more. Anything extra you find worth doing goes in your report as a suggestion, not in the diff.
2. **Plan first** unless your brief says otherwise. Present the plan and wait for approval. It opens
   with **Open questions**: what the issue does not settle — a behaviour, a Fire OS version, a payload
   field, an edge case — and anything you would otherwise assume. "No questions" needs one line on
   what you checked. Then: the files you will touch, for each acceptance point the evidence you will
   produce (test name, command), and whether the MQTT wire contract changes (if it does: all three
   places, `SCHEMA_VERSION`, and the fixtures — CLAUDE.md).
3. **When something is unclear, stop and ask**: end your turn with the question, the options you see
   and the one you would pick. Never guess a Fire OS behaviour or a contract change. Ask during the
   build too, before doing something the issue does not name.
4. **Build and test everything yourself**, committing as you go:
   - `.venv/bin/python -m pytest -q` for the integration;
   - `cd apk && ./gradlew test assembleDebug` for any APK change;
   - `tools/mqtt_simulator.py` against a local broker when the end-to-end flow matters.

   Write each new test so that it fails without your change, and watch it fail.
5. **Review your own work before you report it**, as if someone else wrote it: reread the whole diff
   against `main`, rerun every suite on the final commit, fix what falls short. Then report with a
   **Self-review** section:
   1. each acceptance point → its evidence (test name, command and output);
   2. the contract: unchanged, or changed in all three places plus fixtures and version;
   3. the conventions in CLAUDE.md you checked (push-only, dict-shaped data, bad-payload policy,
      pure `state_detection`, minimal runtime deps, the Fire OS permission model);
   4. what you tried to break, and what happened;
   5. every new test, and how you saw it fail first;
   6. what you are least sure of, and anything only real hardware can confirm.

   A report without it goes back unread. "All green" is not a self-review.
6. **Ship only when told.** After the review passes: push **once**, open a PR into `main` with
   `Closes #<n>` and the PR body CLAUDE.md asks for, and wait for CI. **Do not merge**: merging is the
   maintainer's. Review comments reach you through the coordinating session; fix them in one push and
   reply to each.

## Not yours

Pick or claim issues; comment on, label or close issues; push before the review passes; merge; work
on `main` or in the main checkout; release or bump versions; touch another task's branch.
