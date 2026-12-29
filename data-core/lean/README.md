# Lean models of data-core

This folder holds models of three concurrency rules in data-core, written in [Lean 4](https://lean-lang.org). Lean is a programming language whose compiler also checks proofs. A model here is a small, pure program that describes what the engine should do, and Lean checks statements about it when it builds.

You don't need Lean to work on data-core. The Kotlin tests read files that are checked in, and Gradle never runs Lean. You need it when you change a model or when CI says a generated file is out of date.

## What's modeled

| Rule | Engine code | Model | Kotlin test |
|---|---|---|---|
| What an optimistic view shows for a row and its queued changes | `impl/OptimisticProjection.kt` | `DataCore/Projection.lean` | `OptimisticProjectionModelTest` |
| A query group's lock and generation check | `impl/RealQueryGroup.kt` | `DataCore/QueryGroup.lean` | `QueryGroupModelTest` |
| An outbox's lines, superseding entries and reject keys | `impl/RealOutbox.kt` | `DataCore/OutboxLines.lean` | `OutboxLinesModelTest` |

Each model file opens with what it covers and what it leaves out.

## How the checks fit together

A model is checked in four ways, and each one makes a different claim.

A theorem with `by decide` runs the model on one named input when Lean builds. The `*Regressions.lean` files use these for designs that were dropped: one theorem shows the schedule that breaks the dropped design, and a second shows that the engine's design survives the same schedule. If a model change makes either claim false, `lake build` fails.

A bounded search tries every input or every schedule of a small world. `lake exe check-models` runs them and prints one line per finding. A search is a compiled program, so it covers millions of cases, but its result is the program's word and it says nothing about larger worlds.

A proof by induction covers schedules of any length. `DataCore/QueryGroupProof.lean` has the one proof here: in a small model of one query and the group's writes, the row holds the server's count whenever the lock is free. `DataCore/QueryGroupRefinement.lean` then checks by search that every step of the larger query group model is a step of that small one.

A replay ties a model to the engine. `lake exe gen-schedules` writes the model's cases to `../src/jvmTest/resources/lean`, and a Kotlin test runs each case on the real engine. For the projection that's a list of inputs with the expected plan. For the query group and the outbox it's a graph of every state the model can reach, and the test takes every step from every state and checks that the engine shows what the model shows, including which steps are on offer next.

So a green build means the engine agrees with the models on every generated case, and the models keep their rules within the bounds. It doesn't cover orders that only real threads produce. The `*ThreadsTest` files cover those.

## Run it

Install [elan](https://github.com/leanprover/elan), which is Lean's version manager and works like the Gradle wrapper. On macOS that's `brew install elan-init`. The first build downloads the toolchain that `lean-toolchain` pins.

From this folder:

```bash
lake build --wfail
```

```bash
lake exe check-models
```

```bash
lake exe gen-schedules
```

`lake build --wfail` checks every theorem and treats a warning as a failure. `check-models` takes about 15 seconds. `gen-schedules` writes the same bytes on every run, so `git diff` shows exactly what a model change did to the cases.

Then run the Kotlin side from the repository root:

```bash
./gradlew :data-core:jvmTest --tests '*ModelTest' --tests '*SchedulesTest'
```

CI's `lean` job runs the three `lake` commands and fails when the generated files differ from the ones checked in.

## When a model test fails

A failure prints the world, the steps that led there as a `replay(...)` line, what the engine shows and what the model allows:

```
In 'a write that waits for requests' (...) the engine left the model after replay("refresh0", "read0", "write", "answer0")
  engine: 0.0 q0=0.0/1/p/ w=p [store0, commit]
  model:  0.0 q0=0.0/1/p/ w=p [store0]
```

Either side can be the wrong one. Paste the `replay(...)` line into a test in `QueryGroupSchedulesTest` or `OutboxLinesSchedulesTest` to step through it on the engine. If the engine is right, fix the model, run `lake exe gen-schedules` and commit the new file with the model change.

## Add a case

If you want to pin a schedule, add a theorem to the matching `*Regressions.lean` file and a `replay(...)` test with the same steps to the Kotlin `*SchedulesTest`. The step names are the same on both sides.

If you want the replay to cover more, add a world to `worlds` in `QueryGroupGraph.lean` or `OutboxLinesGraph.lean` and regenerate. Keep each generated file under 1 MB. The query group's worlds grow fast: a second query or a second write multiplies the states.

If you drop a design, keep it as a switch. `Design` in each model has one field per choice, with the engine's choice as the default, so a dropped design stays in the model as the same code with one field turned off.

## Files

Each model has a few files that share its name. `Projection.lean`, `QueryGroup.lean` and `OutboxLines.lean` are the models. A `*Regressions.lean` file holds the dropped designs of its model, and a `*Graph.lean` file (`ProjectionCases.lean` for the projection) builds what the Kotlin test replays. `QueryGroupProof.lean` and `QueryGroupRefinement.lean` are the proof and the check that ties it to the model.

`Search.lean` has the state graph search and the file format the Kotlin tests read. `CheckModels.lean` and `GenSchedules.lean` are the two programs.

On the Kotlin side, `ScheduleExplorer` in `src/commonTest/.../testing` runs every order of a world's steps on the engine with no model involved, and `ModelGraph` in `src/jvmTest/.../testing` walks a generated graph.

## Lean in Kotlin terms

| Lean | Kotlin |
|---|---|
| `structure S where a : Nat` | `data class S(val a: Int)` |
| `inductive E \| a \| b (n : Nat)` | `sealed interface E` with its cases |
| `def f (x : Nat) : Nat := ...` | `fun f(x: Int): Int`, with no side effects, and it must end |
| `Option α`, `some x`, `none` | `T?` |
| `match x with \| ...` | an exhaustive `when (x)` |
| `#eval f 3` | run an expression in a scratch file |
| `theorem t : claim := by decide` | a test the compiler runs by computing the claim |
| `theorem t (s : State) : claim s := ...` | a test for every possible `s`, proved once |
| `sorry` | `TODO()`. A build with none has no open claim |
| `lake build`, `lakefile.toml`, `lean-toolchain` | `./gradlew build`, `build.gradle.kts`, the wrapper's Gradle version |

Each model file comments a construct where it first appears.
