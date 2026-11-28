# Releasing Free My TV

Releases ship one file: the generic `FreeMyTV.apk` (plus its `SHA256SUMS`).
There are two paths: the **label gate** (merge a labeled PR) and **manual
preparation** with `scripts/release.sh` — required for the first release,
`1.1.0`. Both end in `release-android.yml`, which builds the APK and publishes
only after the download verifies.

The LG `.ipk` and Samsung `.wgt` are not part of this pipeline: they ship
through the webOS Homebrew Channel and TizenBrew (see "Releases" in
`CLAUDE.md`), never through a GitHub release.

## Label-gated releases

Merge a PR into `main` with exactly one of `release:patch`, `release:minor`
or `release:major`. The gate (`release-gate.yml`) reads the current
`android:versionName` from `app/AndroidManifest.xml`, applies the semver bump
(and bumps `android:versionCode` by one), commits the manifest, tags `main` as
`vX.Y.Z`, creates a **draft** release with generated notes, then calls
`release-android.yml` with the tag. Anything else — no label, two labels, or
an unlabeled merge — is a no-op with a summary line.

- With no previous version tag the gate stops: the first release is manual
  (below). It never creates `1.1.0`.
- If `main` is protected and the push is rejected, the gate pushes a
  `chore: release X.Y.Z` branch and opens a PR instead. Label that PR with the
  same `release:*` label and merge it; the gate tags the existing bump rather
  than bumping twice. Never push tags by hand.
- Never move a released tag to fix application code. Use a new version.

### Author notes: the `### My take` section

Every release notes draft has three sections:

- **Highlights** — written by the PR author. Add a `### My take` section to
  the PR body describing the change from the user's point of view (the PR
  template already has the heading). The gate renders that section inside a
  fenced block with links, images and HTML stripped, so author markdown can
  never become release-notes structure; without it the notes say so.
- **Credits** — author plus commit contributors, collected via `gh`.
- **Changes** — commit subjects since the previous tag.

## Manual releases, including the first 1.1.0

### Prerequisites

Bash, Python 3, Git and GitHub CLI with repository write access. Run from a
clean tracked working tree on `main`, synchronized with `origin/main`, with
green application CI. By default `gh` targets the Free My TV repository
(`kolisachint/free-my-tv`). Set `FREEMTV_REPO` (or edit `REPO` in the script)
to aim elsewhere.
Python 3.11 or newer runs the publication gate on the GitHub runner; the
preparation script itself uses Bash.

Merge the new release scripts and workflows into `main` before making the
first release with this process. `release-android.yml` must be available on
the default branch and on `main`; the tag being built must contain
`scripts/publish-release.py`. Older tags without these files cannot use this
pipeline unchanged.

### The signing key

Updates install over the release APK only when the signing key matches, so
every release is signed with the same key, kept as repository secrets. The
local throwaway `freemytv.keystore` that `build.sh` makes is gitignored and
must never sign a release.

Add these in **Settings → Secrets and variables → Actions** (repository secrets):

| Name | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | base64 of the release `.keystore` (`base64 -i release.keystore`) |
| `ANDROID_KEY_ALIAS` | key alias inside the keystore |
| `ANDROID_KEYSTORE_PASSWORD` | keystore password |
| `ANDROID_KEY_PASSWORD` | key password |

The build fails closed without them: a missing secret stops the workflow
instead of shipping a build nobody can update from. Never commit a keystore
or a password.

### Prepare and publish

```bash
# Safe local rehearsal, on any clean branch. Never tags, pushes or contacts GitHub.
# Needs what build.sh needs (JDK 17, Android SDK); the version files are restored after.
DRY_RUN=1 scripts/release.sh X.Y.Z

# First release, then every manual release: from synchronized main.
scripts/release.sh 1.1.0

# Later manual releases (the gate normally handles these).
scripts/release.sh X.Y.Z

# Optional: supply the exact release notes in a local file.
scripts/release.sh X.Y.Z /path/to/notes.md
```

Notes come from the matching changelog section when a `CHANGELOG.md` exists,
otherwise from commit subjects since the previous tag. A first release without
previous tags is supported. A supplied notes file takes precedence.

Simulation restores `app/AndroidManifest.xml` on success, test failure or
interruption. Normal preparation also restores an uncommitted bump if it
fails. Once a version commit has succeeded, it is retained for recovery; the
script does not rewrite committed history.

The release APK is a **generic build**: no `config.properties` is committed,
so it ships without a TMDB key (trending picks need the user's own build with
a key) and takes the city from the TV's time zone. Signing uses the release
keystore from secrets, never the local throwaway.

The local script returns after the workflow has been dispatched, **before
publication finishes**. Follow **Actions → Android release**, or use:

```bash
gh run list --workflow release-android.yml
gh run watch RUN_ID --exit-status
```

The orchestrator validates the numeric `vX.Y.Z` tag, its manifest version and
the draft state, and requires the tag to be reachable from `main`
(`git merge-base --is-ancestor`): a tag cut anywhere else is refused. The
build job installs the JDK and SDK the README asks for, restores the release
keystore (fail closed), runs `tools/check.sh android` and uploads
`FreeMyTV.apk` as a workflow artifact without changing a release. The final
job runs only after validation and build both succeed, rejects a missing,
empty or unexpected file, generates `SHA256SUMS`, uploads the APK to the
draft, checks its exact name and size remotely, then downloads every attached
asset and compares SHA-256 digests against the local build. Only then does
it publish, passing `--latest` only when the tag is the highest published
(non-draft) version, so backports never steal the latest pointer.

## Recover without a new version

If local preparation committed the bump but died before tagging, just run
the same command again: the untagged `chore: release X.Y.Z` commit is reused
instead of bumping `versionCode` twice. If it stopped after tagging, inspect
its error and use:

```bash
RESUME=1 scripts/release.sh X.Y.Z
```

This requires the existing local tag, a checkout still carrying that version
and a non-divergent `main`. It preserves the tag and existing draft notes,
finishes any missing push/draft step and dispatches the workflow again. A
public release is refused before local mutation. Authentication or API failure
is an error, not evidence that a release is absent.

If preparation finished and only the build or upload failed, fix the
environment or transient issue and **Re-run failed jobs** in the same Actions
run. Successfully uploaded workflow artifacts are retained for seven days. Once
they expire, rerun all jobs, or dispatch a fresh complete build:

```bash
gh workflow run release-android.yml --ref main -f tag=vX.Y.Z
```

Runs for the same tag are serialized. Each fresh run downloads only its own
packaging artifact. A failed upload can be retried against the draft; the
expected asset is replaced and checked before publication. Unexpected stale
release assets must be reviewed and removed explicitly before retrying. The
workflow refuses to overwrite a release that is already public.

Old public releases can still be inspected and downloaded normally; this
workflow intentionally does not rebuild or overwrite them.

### Protect the tag namespace

Tags are the release trigger, so restrict who can create them: add a tag
protection rule for `v*` (Settings → Tags) limited to maintainers and the
release automation, and keep branch protection on `main`. The gate refuses
any tag that is not reachable from `main`, but that check only works if
untrusted branches cannot mint `v*` tags and `main` cannot be rewritten
around them. Never push tags by hand; `release-android.yml` refuses tags
whose release is already public, and it runs its scripts from `main`,
reading only the manifest and APK from the tag under test.

## Build the APK without publishing

```bash
tools/check.sh android   # ./build.sh plus the data-layer tests
```

Local builds sign with your own `freemytv.keystore` (created once on first
build; updates need the same key). To sign with another keystore, point
`build.sh` at it:

```bash
FREEMYTVO_KEYSTORE=/path/to/release.keystore FREEMYTVO_KS_ALIAS=myalias \
  FREEMYTVO_KS_PASS=... FREEMYTVO_KEY_PASS=... ./build.sh
```

There is no standalone packaging workflow: dispatching `release-android.yml`
always ends in publication, and it refuses tags whose release is already
public.

## Test the release machinery

```bash
bash -n scripts/release.sh
python3 scripts/bump-version.py show app/AndroidManifest.xml
python3 scripts/test-release.py
python3 scripts/test-publish-release.py
```

The first Python suite uses temporary repositories and mocked `tools/check.sh`
and GitHub tools. The second checks the publication gate, including
incomplete builds, public releases, failed uploads and retry. Neither suite
publishes or modifies the real repository history. **Release checks** runs all
four on relevant pushes and pull requests.

These tests exercise orchestration, not a real device build or a live GitHub
workflow. The first hosted run remains necessary to validate runner
dependencies, permissions and packaging end to end.

The explicit dispatch avoids depending on [draft release
events](https://docs.github.com/en/actions/reference/workflows-and-actions/events-that-trigger-workflows)
or a recursive event generated by `GITHUB_TOKEN`. Publication uses [GitHub
CLI draft editing](https://cli.github.com/manual/gh_release_edit).
