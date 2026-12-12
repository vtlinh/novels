---
name: post-push-review
description: Run six cheap Haiku reviewers in parallel over the commits just pushed (goals, AGENTS.md rules, engineering, adversarial, reuse, Android lifecycle and threading) and collect their findings. Reports problems, not fixes; the caller verifies each one. Invoke after every push to a PR branch, as the Workflow section of AGENTS.md says, or when asked to review a push.
---

# Post-push review

A quick, wide look at what one push changed, by reviewers that have not seen
the work. Adapted from the `post-push-review` workflow in
[ntucker/user-kit](https://github.com/ntucker/user-kit) (MIT, see
`.claude/user-kit-LICENSE`).

It does not replace `code-review` (bug hunting with evidence and mutation) or
`simplify` (cleanup). Haiku reviewers are often wrong: each finding is a lead
to check, not a request.

## Input

- **Range**: only the pushed commits, `<sha before push>..HEAD`. For a whole
  branch, `origin/main...HEAD` (three dots). Take it from the arguments, or
  from the push you just made.

## Run

Launch the six reviewers below as subagents **in one message, in parallel**,
each with `model: haiku`. Give each the shared brief with `<RANGE>` filled
in, followed by its focus. Skip none: a reviewer with nothing to review says
so itself.

Do not launch them while the person is writing in your thread: subagents can
pick up the message and reply in your name.

### Shared brief

> You are reviewing a pushed change in this repository (a native Android app
> in Kotlin under `android/`, plus a dev-only Cloudflare Worker and Python
> tools). Start with `git log <RANGE with .. >` for intent and
> `git diff --stat <RANGE>` for scope, then read `git diff <RANGE> -- <paths>`
> for the files that matter, and open the surrounding code as needed. Skip
> captured pages (`*.html.zip`), lockfiles and generated files.
>
> Rules:
> - Review only what the diff changes or breaks. Problems it doesn't touch are
>   out of scope.
> - Do not review changes to text written for agents (`AGENTS.md`,
>   `CLAUDE.md`, `GOALS.md`, files under `.claude/`, prompts inside
>   workflows). Read it as context only. If the diff changes nothing else,
>   answer `SKIPPED: <reason>`.
> - Report real problems only, each with evidence from the code, and leave the
>   fix to the caller. No praise, no summary, no restating the diff.
> - Nothing found is a valid answer: say `NO FINDINGS`.
> - If git cannot read the range, say so as a blocker.
> - Do not edit files, commit, push, or message anyone.
>
> Answer with one line per finding:
> `[blocker|major|minor|nit] path:line — claim — evidence`.

### Focuses

1. **goals** — Read `GOALS.md`. Does the change serve those goals? Flag what
   works against one (added complexity, new dependencies, weaker guarantees,
   risk to the user's files, chapters or translation spend), and changes that
   miss what the commits say they set out to do.
2. **rules** — Load every rule an agent here must follow: `AGENTS.md` (and
   any `AGENTS.md` or `CLAUDE.md` in a directory above a changed file), and
   each skill under `.claude/skills/` those rules point to for a task this
   diff performs. Flag each required step the change skipped or got wrong
   (for example a missing `android/changelog/notes.tsv` row, a site adapter
   without captured pages, a selector outside its site's directory), naming
   the rule and quoting it. A rule can require work outside the touched
   files; check the whole branch (`git diff origin/main...HEAD`) before
   flagging it.
3. **engineering** — Unclear names, functions doing several things or mixing
   levels of abstraction, logic away from the concept that owns it,
   duplication within the change, dead or speculative code, needless
   indirection, missing why-comments where intent is not obvious, and tests
   that don't cover the change's behaviour. Load skill `clean-code` for the
   standard.
4. **adversarial** — Break the change. Edge cases (empty, null, huge,
   repeated, out of order, concurrent), regressions in callers of changed
   code, wrong assumptions about a site's HTML or the device, error paths.
   Give the concrete input or sequence that triggers each finding and what
   the user loses.
5. **reuse** — Search the whole repo for existing functions, types, views,
   resources and helpers that already do what the change built; name the
   existing one and its path. A new dependency needs a strong case.
6. **android** — Activity and Service lifecycle (state lost on rotation or
   process death, leaks of a Context or view), threading (blocking work on the
   main thread, UI touched off it, coroutine scope and cancellation), and
   Storage Access Framework use. If the diff touches no Android code, answer
   `SKIPPED`.

## After they return

1. Note any reviewer that failed or returned nothing. If all failed, the
   review did not happen: say so, don't treat it as clean.
2. Verify every finding against the code before acting on it.
3. Fix the real ones in the PR, as the follow-ups rule in `AGENTS.md` says.
   Reject the rest with a one-line reason.
4. Push the fixes as one round. That push gets its own post-push review.
