# Lean models of data-core

This folder holds models of eight concurrency rules in data-core, written in [Lean 4](https://lean-lang.org). Lean is a programming language whose compiler also checks proofs. A model here is a small, pure program that describes what the engine should do, and Lean checks statements about it when it builds.

You don't need Lean to work on data-core. The Kotlin tests read files that are checked in, and Gradle never runs Lean. You need it when you change a model or when CI says a generated file is out of date.

## What's modeled

| Rule | Engine code | Model | Kotlin test |
|---|---|---|---|
| Which command holds a key, and what a new command replaces, joins or is turned away by | `impl/RealActionRunner.kt` | `DataCore/Runner.lean` | `ActionRunnerModelTest` |
| What an optimistic view shows for a row and its queued changes | `impl/OptimisticProjection.kt` | `DataCore/Projection.lean` | `OptimisticProjectionModelTest` |
| Which fetch a request shares, takes over or replaces, when a value is stored as stale, and the order of save follow-ups | `impl/RealDataQuery.kt` | `DataCore/QueryFetch.lean` | `QueryFetchModelTest` |
| A query group's lock and generation check, and when a second refresh shares a request | `impl/RealQueryGroup.kt` | `DataCore/QueryGroup.lean` | `QueryGroupModelTest` |
| An outbox's lines, superseding entries and reject keys | `impl/RealOutbox.kt` | `DataCore/OutboxLines.lean` | `OutboxLinesModelTest` |
| What a caller can rely on when an outbox's send fails: the backoff, the attempt count, a network drop, `retry` and `discard` | `impl/RealOutbox.kt` | `DataCore/OutboxRetries.lean` | `OutboxRetriesModelTest` |
| What a caller can rely on when an outbox's owner stops and a new one starts, when the handle attaches late, and when the store fails an insert or a commit's write | `impl/RealOutbox.kt` | `DataCore/OutboxStore.lean` | `OutboxStoreModelTest` |
| What an optimistic store shows, lists and commits when the base's write throws or the owner stops first | `impl/RealOptimisticQueryStores.kt` | `DataCore/OutboxCommit.lean` | `OutboxCommitModelTest` |

Each model file opens with what it covers and what it leaves out.

## How the checks fit together

A model is checked in four ways, and each one makes a different claim.

A theorem with `by decide` runs the model on one named input when Lean builds. Most `*Regressions.lean` files use these for designs that were dropped: one theorem shows the schedule that breaks the dropped design, and a second shows what the engine's design does in the same spot. Where the engine's design allows the whole schedule, the second theorem runs the same steps and gets the right result. Where it refuses one of them, the theorem stops before that step and names what's on offer instead. If a model change makes either claim false, `lake build` fails. `OutboxCommitRegressions.lean` has no dropped design, so its theorems each pin one schedule and its result.

A bounded search tries every input or every schedule of a small world. `lake exe check-models` runs them and prints one line per finding. A search is a compiled program, so it covers millions of cases, but its result is the program's word and it says nothing about larger worlds.

A proof by induction covers schedules of any length. There are two here. Each is about a small model, and a bounded search ties it to the larger model that the Kotlin test replays.

`DataCore/QueryGroupProof.lean` proves that the row holds the server's count whenever the lock is free, in a small model of one query and the group's writes. `DataCore/QueryGroupRefinement.lean` ties it to the larger query group model. In four worlds with one query, no saves and no failed writes, the larger model starts where the small one does, and each of its steps either changes nothing the small model can see or is one step of the small model. None of those worlds lets a query refresh again while its request is in flight, so the proof says nothing about a second refresh that shares or replaces the first. The searches and the replay cover that.

`DataCore/RunnerProof.lean` proves the runner's rule for one key, with any number of commands. At most one block holds the key, no block starts while a command ahead of it still waits, and a command that was replaced or cancelled while it waited never starts. Its small model has the runner's claim and its turn rule, and it lets any waiting command be replaced at any time. So the proof holds for every mode, and it says nothing about which commands a new one replaces or joins. The searches and the replay cover that part. `DataCore/RunnerRefinement.lean` checks that every event of the runner model, in each world the Kotlin test replays, is a run of the small model's steps on each key.

The query, query group and outbox models take the runner's rule as given. A group's writes run one at a time, and so do a query's commands and an outbox line's drains. `Runner.lean` checks that rule, but no Lean statement connects it to those models.

`DataCore/QueryFetch.lean` covers one query without a group. It keeps the query's tickets as the engine does, but its rules are written in terms a caller can see. The model counts the `invalidate()` calls and notes that count when each server call starts and when it reads. So a rule reads like "a request that succeeds leaves a value that was read after the newest `invalidate()` call before it", and the tickets have to make it true. The clock stands still in this model, so the freshness window, the hold-off after a failed fetch and a collector's automatic checks are outside it. `QueryFetchSchedulesTest` has two worlds with a collector.

`DataCore/OutboxRetries.lean` takes its rules from this module's README, the public KDoc and the owner's answers. It has no copy of the engine's drain, timers or maps, and its state is what a caller can see: each entry's row, its apply and revert calls, the requests the server got, its handles and the backlog. So its replay checks the engine against its documented behavior, and its searches check that the rules agree with each other. If that replay fails, ask the owner which side is wrong before you change a rule. The KDoc of `OutboxRetryWorld` lists each rule with the sentence it comes from, and the cases the docs don't settle. The model covers one plain outbox whose store never fails and whose owner never stops.

`DataCore/OutboxStore.lean` and `DataCore/OutboxCommit.lean` are written the same way, from the README and the public KDoc alone. The first covers a plain outbox whose owner stops and restarts and whose store can fail an insert or the write that marks an entry committed. The second covers an optimistic store whose base can fail a commit's write. The KDoc of `OutboxStoreWorld` and `OutboxCommitWorld` lists each rule with its sentence. Neither model has a retry delay that the store failed to write, since the docs give that entry no time it must send by, and `OutboxStoreSchedulesTest` covers it without a model.

One rule of `OutboxStore.lean` fails on the engine, and the owner hasn't decided which side changes. `OutboxEntry.isOwed` says a handle settles the entries that wait for it when it attaches. If a request on the same key is with the server at that moment, the engine settles them when the request ends. `Bounds.attachesMidSend` keeps that step out of the worlds the Kotlin test replays, and `Design.settlesAtAttach` keeps the engine's behavior in the model, so `OutboxStoreRegressions.lean` shows what that design allows in the model: an owner that stops before the request ends leaves the entry uncommitted, though its handle was attached.

Two rules of the optimistic store fail on the engine in one case too, and that case is also waiting on the owner. The README says an operation "succeeds when delivery succeeds", and `Mutations.pending` lists the changes that still have to be sent. While the base's write for a commit is in progress, the engine keeps the operation running and the change listed. `OutboxCommit.lean` has no step for a slow write. The Kotlin world has one behind `CommitConfig.parks`, which no test turns on, and its KDoc gives the schedule.

Two rules of `OutboxRetries.lean` fail on the engine in a few cases, and those wait on the owner as well. One is a superseding entry that arrives behind a waiting entry which `retry` requeued, or which had another entry stored behind it during a send: the new entry should drop the waiting one. The other is what the scheduler hears when a backoff's deadline passes while the network is down, and when a call like `discard` leaves nothing that can send. The KDoc of `OutboxRetryWorld` gives each schedule with its sentence. `RetryConfig.supersedesRetried` and `RetryConfig.checksEveryCall` turn two of the cases on, and no test sets them.

A replay ties a model to the engine. `lake exe gen-schedules` writes the model's cases to `../src/jvmTest/resources/lean`, and a Kotlin test runs them on the real engine. For the projection that's a list of inputs with the expected plan, and the test checks every one. For the runner, the query, the query group and the four outbox models it's a graph of the states the model can reach, and the test walks that graph on the engine. After each step the engine must show what the model shows there, including which steps are on offer next. The runner's graph and the query's are each walked twice, on the test dispatcher and on one that resumes a coroutine inside the call that woke it, and the model has one answer for both.

The walk has two limits. It reaches each state by one order of steps, and trusts that another order to the same state leaves the engine the same. And a step of the query group model can have several outcomes, because the engine's dispatcher picks which of two ready coroutines goes first. The test accepts any of those outcomes, so a state behind such a choice (marked `?` in the file) may go unvisited. Every other state (marked `!`) must be reached.

So a green build means the engine agrees with the models along every path the replay takes, and the models keep their rules within the bounds. It doesn't cover orders that only real threads produce. The `*ThreadsTest` files cover those.

`DataCore/ReleaseTail.lean` is the one model that looks at such orders. It takes each read and each compare-and-set of the runner's `releaseTail` loop as a step and searches every order of them. Nothing replays it on the engine, so it only says what the loop as written in the model can do.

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

`lake build --wfail` checks every theorem and treats a warning as a failure. `check-models` takes about 30 seconds. `gen-schedules` writes the same bytes on every run, so `git diff` shows exactly what a model change did to the cases.

Then run the Kotlin side from the repository root:

```bash
./gradlew :data-core:jvmTest --tests '*ModelTest' --tests '*SchedulesTest'
```

CI's `lean` job runs the three `lake` commands and fails when the generated files differ from the ones checked in.

## When a model test fails

A failure prints the world, the steps that led there as a `replay(...)` line, what the engine shows and what the model allows:

```
In 'one refresh and one write' (queries=1 refreshes=1 writes=1 saves=0 failures=0 waits=false needs=false shares=false) the engine left the model after replay("refresh0", "read0", "write", "answer0", "commit", "edit")
  engine: 1.1 q0=1.0/1/p/ w=s [store0]
  model:  1.1 q0=1.0/2/p/ w=s [read0]
```

This one came from an engine with the generation check taken out. A write ran during the request, so the model's fetch asks again (`read0`), and the broken engine went on to store the old answer (`store0`).

Either side can be the wrong one. Paste the `replay(...)` line into a test in the `*SchedulesTest` of the same part, like `ActionRunnerSchedulesTest` or `OutboxStoreSchedulesTest`, to step through it on the engine. If the engine is right, fix the model, run `lake exe gen-schedules` and commit the new file with the model change.

## Add a case

If you want to pin a schedule, add a theorem to the matching `*Regressions.lean` file and a `replay(...)` test with the same steps to the Kotlin `*SchedulesTest`. The step names are the same on both sides.

If you want the replay to cover more, add a world to `worlds` in `RunnerGraph.lean`, `QueryFetchGraph.lean`, `QueryGroupGraph.lean`, `OutboxLinesGraph.lean`, `OutboxRetriesGraph.lean`, `OutboxStoreGraph.lean` or `OutboxCommitGraph.lean` and regenerate. Keep each generated file under 1 MB. The query group's worlds grow fast: a second query or a second write multiplies the states.

If you drop a design, keep it as a switch. `Design` in `Runner.lean`, `QueryFetch.lean`, `QueryGroup.lean` and `OutboxLines.lean` has one field per choice, with the engine's choice as the default, so a dropped design stays in the model as the same code with one field turned off. `Design` in `OutboxRetries.lean` holds the two behaviors the owner ruled out in the same way, and `Design` in `OutboxStore.lean` holds the one the owner hasn't decided. The projection has one switch of that kind, `LandingRule`. Its other regression is an input the engine no longer builds, so it needs no switch.

## Files

Each model has a few files that share its name. `Runner.lean`, `Projection.lean`, `QueryFetch.lean`, `QueryGroup.lean`, `OutboxLines.lean`, `OutboxRetries.lean`, `OutboxStore.lean` and `OutboxCommit.lean` are the models. A `*Regressions.lean` file holds its model's pinned schedules, which for most models are the dropped designs, and a `*Graph.lean` file (`ProjectionCases.lean` for the projection) builds what the Kotlin test replays. A `*Proof.lean` file and its `*Refinement.lean` file are a proof and the check that ties it to the model. `ReleaseTail.lean` stands alone.

`Search.lean` has the state graph search and the file format the Kotlin tests read. `CheckModels.lean` and `GenSchedules.lean` are the two programs.

On the Kotlin side, `ScheduleExplorer` in `src/commonTest/.../testing` runs every order of a world's steps on the engine with no model involved, and `ModelGraph` in `src/jvmTest/.../testing` walks a generated graph. `ActionRunnerSchedulesTest` also has worlds on a dispatcher that the test steps itself, so a call can land while a resumed coroutine still waits to run.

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
