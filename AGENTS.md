# AGENTS.md

See @README.md and @UPDATING.md for what the app does and how its data refreshes.

## Layout

Module names say most of it. These parts are easy to get wrong.

- `:android` is a shell with a manifest and build types. It has no Kotlin. `MainActivity` and the application class are in `shared/src/androidMain`.
- `:shared` holds all UI, Metro DI, the SQLDelight database, the repositories, the desktop app, and the iOS framework.
- `FieldSpottr/` is the Xcode project. Its Swift files only host the Compose view controller. iOS logic is in `shared/src/iosMain` and `shared/src/nativeMain`.
- `:data-core` is a standalone query and outbox library with its own README. `:data-core-testing` holds its fakes and contract tests.
- `areas.json` and `availability/` are generator output that shipped apps download from GitHub. To change them, edit the catalog in `models/` or the generator, then regenerate as `UPDATING.md` describes. `data/bbp` and `data/hrp` are checked-in generator inputs.

## Verify

Use the `verify` skill before you call a change done. It names the smallest check for each kind of change and how to look at the app on a device.

## Build rules

- Local builds download data from the GitHub branch that `-Pfs_repo_data_ref` names. The default is the current git branch. Pass `-Pfs_repo_data_ref=main` to Android and desktop builds when the branch is not pushed.
- The Kotlin return-value checker runs in full mode, tests included. Bind an unused result with `val _ =` or mark the function `@IgnorableReturnValue`.
- `isDebug` follows the `RELEASING` environment variable. The Android build type has no effect on it.
- Test names are backticked sentences. Quote every `--tests` filter.
- New Robolectric tests pin `@Config(sdk = [33])`, like the existing ones.
- The pre-commit hook runs kempt, which formats staged Kotlin and adds the license header. Leave formatting to the hook.

## Working style

- A failing build or test is a bug in the change. Find the cause. `clean` and cache flags are not fixes.
- Fix a crash at its cause and add a regression test for it.
- Do side work in a separate git worktree so the current branch keeps its work in progress.
- Commit in logical groups, one change per commit.
- Launch the desktop app only when asked, and quit it when you finish. Its window stays on top of everything. Leave emulators and simulators running.
- Name branches `z/<topic>`.
