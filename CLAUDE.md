# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Repository purpose

Reference addons for [Code on the Go](https://github.com/appdevforall/CodeOnTheGo). Addons live under four area directories — `plugins/`, `templates/`, `snippets/` and `code-actions/`. One unmigrated addon (`pebble-custom-function-template-installer`) is still at the repository root; that is the only reason `addons discover` still globs `*/build.gradle.kts`.

**The four areas are not alike.** A plugin is a Gradle project that compiles to a `.cgp`; a template is a plain-text tree that zips to a `.cgt`. They share the gallery metadata (`addon.json`), the naming rule and the publish path, and almost nothing else.

## Which kind of addon?

Read the area's own README before working in it. This file holds only what is true for all four.

| Area | What it is | Artifact | Guidance |
|---|---|---|---|
| `plugins/` | Code that runs inside the IDE. An Android application module | `.cgp` | [`plugins/README.md`](plugins/README.md) |
| `templates/` | A project skeleton on the New Project screen. Plain text, no build | `.cgt` | [`templates/README.md`](templates/README.md) |
| `snippets/` | Reusable editor snippets. Placeholder — nothing here yet | `.cgs` | [`snippets/README.md`](snippets/README.md) |
| `code-actions/` | Editor quick-fixes. Placeholder — nothing here yet | — | [`code-actions/README.md`](code-actions/README.md) |

Working on a plugin means reading `plugins/README.md` first: the `libs/` coupling, the credential store, the manifest shape, build provenance and the tooltip wiring all live there, and each has a failure that a green build does not catch.

`templates/README.md` is both halves: how to write a template, then the `.cgt` format reference. The format has no other written specification.

## Git workflow

- **Always work on a branch.** Never commit directly to `main` — branch first (`git switch -c ...`) even for a one-line fix. Working on `main` is almost never right for this repo.
- **Fetch before you diff against `main`.** Any time you compute or reason about a diff against `main` (code review, PR base, "what changed"), run `git fetch origin` first and compare against `origin/main`. A stale local `main` produces phantom findings — a `/code-review` here once flagged 3 issues that were outside the actual PR diff because local `main` was ~50 files behind `origin/main`. When a diff-against-main is requested, suggest fetching first.

## The check every addon passes

```sh
uv run --directory tools/addons addons --root "$PWD" check
```

Run it from the repository root. `--root` must be absolute: `--directory` moves uv into `tools/addons`, so `--root .` resolves there and finds no addons. It is the same gate `check-toolchain.yml` runs on every pull request, it costs a second, and it names the exact file and value it wants. **Treat it as the authority — do not restate its rules here, or the two copies drift.**

Naming is derived, not chosen twice: the directory name in MixedCase with single hyphens is the one human decision, and the slug, display name, page file name and artifact name all follow from it. See `docs/addon-naming-standards.md`.

## Publishing

Every addon publishes to `addons.appdevforall.org` through Cloudflare R2, by the **Publish addons** workflow. The catalog, the gallery page and the download all derive from the directory name and `addon.json`. Nothing needs wiring up by hand.

Build artifacts are **never committed**.

## Building

Each kind has its own script. Each script builds only its own kind and ignores a name of the other kind, so both take the same arguments. An unknown name fails.

| Kind | Script | What it does |
|---|---|---|
| Plugin | `scripts/build-plugins.sh [--ref R \| --local PATH] [--out DIR] [NAME...]` | `assemblePlugin` per plugin, to `.cgp`. With `--ref`/`--local` it first calls `scripts/update-libs.sh` to refresh `libs/` from Code on the Go; without either it uses the committed `libs/` |
| Template | `scripts/build-templates.sh [NAME...]` | `scripts/build-cgt.sh` per template, to `dist/<slug>.cgt`. Needs no Code on the Go jars and no Gradle |
| Plugin unit tests | `scripts/test-plugins.sh [NAME...]` | `testDebugUnitTest` per plugin that has `src/test`, against the committed `libs/`. A named plugin without `src/test` fails |

`update-libs.sh` is plugin-only and builds nothing by itself. The scripts take their lists from `addons discover --kind plugin|template`, which is the single definition of each kind and matches a NAME by directory name or slug, in any case. Every workflow (**Build addon artifacts**, **Publish addons**, **Update libs from CodeOnTheGo**, **Check toolchain**, **Plugin unit tests**) calls these scripts, so a local build and a CI build run the same code.

## Versioning

**Any change to a plugin increments its version**, following [Semantic Versioning](https://semver.org/): MAJOR for an incompatible change (removed features or settings, a raised `plugin.min_ide_version`), MINOR for a backwards-compatible feature, PATCH for a backwards-compatible fix. The version is `versionName` in the plugin's `build.gradle.kts`, which the builder substitutes for `${pluginVersion}` in the manifest; increment `versionCode` by one in the same change. Bump once per pull request, not once per commit.

**Exception: community-contributed addons** — `"origin": "community"` in `addon.json` — keep the version their contributor gives them. Do not bump it for them; their versioning is theirs, as their naming is (R38 in `docs/superpowers/specs/2026-08-27-addon-distribution-prd.md`).

## Verification

**A successful build is not verification.** It only proves the addon compiles or packages. Real verification is device-level: install on a connected emulator or device, exercise the feature end to end, and observe the expected behaviour (UI element appears, file written, build hook fires, DB row replaced, template generates a project that opens).

If device verification isn't possible in-session, say so explicitly rather than calling the change verified. This applies especially to addons that mutate IDE state (`documentation.db`, settings, filesystem, project structure).

**Launching Code on the Go via adb.** Do **not** launch with `monkey` or a bare LAUNCHER intent (`adb shell monkey -p org.appdevforall.codeonthego …`) — debug builds bundle **LeakCanary**, which registers its own launcher activity, so the intent can open LeakCanary's "Leaks" screen or a disambiguation chooser instead of the IDE. Start the explicit component: `adb shell am start -n org.appdevforall.codeonthego/.activities.SplashActivity`. When re-verifying a plugin **icon** change under the same plugin id, note that the Plugin Manager caches icons via Glide (`cache/image_manager_disk_cache`) keyed by path without mtime invalidation — the old icon persists until that cache is cleared (`adb root`, delete the dir, restart) or you install on a clean device.

## Plugin review skill

`.claude/skills/plugin-review/` contains the `cogo-plugin-review` skill — invoke via `/plugin-review` or `/cotg-plugin-review` when the user asks to review, audit, or check a Code on the Go plugin for submission readiness. It builds, audits security, and scores against the submission rubric.

**Proactively offer `/plugin-review`** (don't wait for the user to ask) after any substantive change to a plugin: importing a new plugin folder, modifying dependencies, touching the `IPlugin`/`PluginContext` API surface, adding shipped assets, or updating `libs/`. It has caught real defects (resource leaks, missing manifest entries, missing in-IDE help HTML) that aren't visible from a clean `assemblePlugin` build.

The rubric is written for plugins. It does not apply to a template.

### Jira tickets — read, and keep updated

**Read the ticket before you start work.** Any authenticated route is fine — the local `jira` CLI (`jira issue view ADFA-1234`), the Atlassian MCP server, or the REST API. Pick whatever is already working; don't burn time switching tools.

**Post progress as you go.** The team wants visibility into in-progress work, not just a final drop. When you start a ticket, hit a notable blocker or decision, or finish a meaningful chunk, add a short comment (`jira issue comment add ADFA-#### "…"`). Keep it crisp — status, what changed, what's next.

**Status progression.** Every ADFA issue type moves through the same states:

`To Do` → `In Progress` → `Code review` → `QA` → `Ready to merge` → `Done`

The names are case-sensitive as written — note the lowercase `review` and `merge`. When a ticket looks ready to advance, **offer** to move it; don't transition it silently. Typical triggers: you begin work → `In Progress`; the PR is open → `Code review`; a review comes back with no outstanding critical, high, or medium findings → `QA`; QA passes → `Ready to merge`.

**Steps to QA.** The `Steps to QA` field is what QA works from, so it matters. When it's empty, offer to write it for the user as Gherkin — Given / When / Then. When you test a ticket yourself, read `Steps to QA` and cover it *in addition to* whatever the user asked you to check.

**Stay on the ticket you were given.** Comment on, transition, or edit only that ticket. Reading a related ticket for context is fine; writing to one is not - if another ticket needs a comment or a status change, say so and let the user decide.

Only open new tickets when the human tells you to.

### Pull requests

**Open the PR body with the Jira link.** The first line is `[ADFA-####](https://appdevforall.atlassian.net/browse/ADFA-####)` with nothing above it - no heading, no summary - so a reviewer reaches the ticket in one click. Everything else follows below it.
