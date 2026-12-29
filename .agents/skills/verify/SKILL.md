---
name: verify
description: Verify a FieldSpottr change with the smallest check that proves it. Use after any code edit in this repo, before reporting a change as done, and when asked to test, run, or show the app on an emulator, simulator, or device.
---

# Verify

Find each area you touched below and run its checks in order. Stop at the first failure and fix it before you continue.

The change is verified when every check for every touched area passes. Report which checks ran, and name any check you skipped with the reason.

Quote every `--tests` filter. Test names are backticked sentences with spaces.

## `data-core`

1. `./gradlew :data-core:jvmTest --tests '<filter>' -q` for the tests near the change.
2. `./gradlew :data-core:jvmTest -q` for the whole module (about 1,200 tests).
3. `./gradlew :data-core:compileTestKotlinIosSimulatorArm64 :shared:compileKotlinJvm -q`. CI compiles no iOS test sources, so this is their only check.

For code that several threads can reach, also run `./gradlew :data-core:lincheckTest --tests '<filter>' -q` for the races near the change. It puts each `raceTest` race and each `*LincheckTest` class through Lincheck's model checker, up to 1,000 schedules a race by default, and prints the interleaving that fails. A race marked `modelChecked = false` runs on real threads there too. The whole task takes about 9 minutes, so `check` leaves it out and CI runs it in its own `lincheck` job. `jvmTest` and `testAndroidHostTest` repeat each race on real threads.

Before a PR, run the full command at the end of `data-core/README.md`.

## Repositories and SQLDelight in `shared`

1. `./gradlew :shared:jvmTest --tests '<filter>' -q`
2. For a schema change, `./gradlew :shared:verifySqlDelightMigration`.
3. For WorkManager or Android SQLite code, `./gradlew :shared:testAndroidHostTest`.

## Shared UI

1. `./gradlew :shared:compileKotlinJvm -q`
2. `./gradlew :shared:jvmTest --tests '<filter>' -q`. Compose UI tests live in `shared/src/jvmTest`.
3. For a change to layout or motion, look at the app (below).

## Android-only code

1. `./gradlew :shared:compileAndroidMain :android:compileDebugKotlin -q`
2. `./gradlew :shared:testAndroidHostTest`

## iOS-only code

1. `./gradlew :shared:compileKotlinIosSimulatorArm64 -q`
2. For a Swift edit, build the Xcode project as described under iOS below. Nothing else compiles Swift.

## Generator and data files

1. `./gradlew :generator:test`
2. For an updater script, `scripts/update-bbp-schedule-test.sh`.
3. Regenerate with `scripts/update-availability.sh` and read the diff in `areas.json` and `availability/`.

## Look at the app

Run the app when the user asks, or when tests cannot judge the change, such as layout or motion. For other changes, compile and test, and say that you did not run the app.

### Android

1. `./gradlew :android:assembleDebug -Pfs_repo_data_ref=main -q`
2. `adb install -r android/build/outputs/apk/debug/android-debug.apk`
3. `adb shell am start -n dev.zacsweers.fieldspottr.debug/dev.zacsweers.fieldspottr.MainActivity`
4. Inspect the screen. `adb exec-out uiautomator dump /dev/tty` gives the view tree, and a screenshot shows layout. `adb logcat -b crash -d` shows crashes. `adb emu fold` and `adb emu unfold` switch a foldable emulator.

### iOS

Build `FieldSpottr/FieldSpottr.xcodeproj` with scheme `FieldSpottr` through the iOS Simulator tool, launch the built app, and take a screenshot.

The Xcode build runs Gradle itself and passes no data ref, so the app downloads data from the current branch on GitHub. An empty app on a local-only branch means that branch has no data URL yet.

### Desktop

Run `./gradlew :shared:run -Pfs_repo_data_ref=main -q` only when the user asks for the desktop app. Quit it when you finish.

The desktop database is in the user config directory and ships nowhere. Delete it when a schema change leaves it stale.
