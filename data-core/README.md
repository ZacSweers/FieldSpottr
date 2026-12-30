# Data core

Data core is a Kotlin Multiplatform library for the reads and writes behind your screens. It caches what you read, runs one-shot actions, and queues writes that it can replay until the server has them.

It targets Android, JVM, iOS Arm64 and iOS Simulator Arm64, and its public package is `dev.zacsweers.fieldspottr.data.core`. It doesn't depend on an application, a UI, a dependency injection framework or a database schema.

## Choose an API

Every write, action and refresh returns an `Operation`. Call its `await()` to suspend until the work settles and get the outcome. The last column tells you what you can rely on at that point.

| What the caller needs                                 | Start with                                                                                           | What completion means                                                                      |
|-------------------------------------------------------|------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------|
| Read a value and refresh it when stale                | `data.query(store, freshness, fetch = …)`                                                            | A fetch has finished its conditional store write, or a freshness check found no work.      |
| Read the same resource for many IDs                   | `data.keyed(…)`                                                                                      | Requests for the same ID share a query. Different IDs can fetch concurrently.              |
| Store a complete server response                      | `query.save { … }`                                                                                   | One request and the conditional store write have finished.                                 |
| Show a change immediately and deliver it later        | `query.mutate(change)` over an optimistic store                                                      | Await `stored` for insertion and the returned operation for delivery.                      |
| Queue a command without a query                       | `data.outbox(key).enqueue(payload)`                                                                  | The outbox follows the same insertion and delivery rules.                                  |
| Run a one-shot action without a complete response     | `data.newActionRunner().run { … }`                                                                   | The action and its children have finished. Invalidate affected queries after success.      |
| Edit the stored data of several queries after a write | `data.write(group) { … }`, with one `data.newQueryGroup()` passed as `group` to all of those queries | The write and its edits have finished. A fetch of the group that overlapped it asks again. |
| Observe several independent resources together        | `combineQueries(a, b) { … }`                                                                         | Each source retains its own state. Refresh waits for all sources.                          |

### Own the work

Add `implementation(project(":data-core"))` to your `commonMain`. If your payloads are `@Serializable`, apply the Kotlin serialization plugin too.

Then create one `DataScope` for the coroutine scope that owns the work, and give it a failure handler that can run on any thread. Build each query and action runner once and keep it, so that all of its callers share the same work.

You can also hook into what happens along the way:

- To route fetch errors separately, build the scope with a `DataScope.Factory` and its `onFetchFailure`.
- To observe progress, pass a `QueryListener` to a query, an `ActionListener` to a runner, or an `OutboxListener.Factory` to the factory.

### Read and refresh

```kotlin
val data = DataScope(ownerScope, onFailure = ::reportFailure)
val profile = data.query(
  store = QueryStore.inMemory<Profile>(),
  freshness = Freshness.staleAfter(15.minutes),
  fetch = api::profile,
)

val current = profile.state.first()
val updates = profile.stateAutoFetch
val result = profile.refresh().await()
```

Use `state` when you only want to observe. It never starts a fetch. `stateAutoFetch` also checks whether the first record is stale and fetches when it is, even if you only call `first()`.

`stateAutoFetch` doesn't wait for the network before its first emission, so that emission can hold stale data or no data. Keep collecting until the state you need arrives.

Both flows pair the record with the fetch status and `isSaving`. That way, a failed refresh can leave useful data on screen. Watch out for two kinds of null here: a null `fetched` means nothing is stored, but a non-null `Fetched` can hold a null value. When you only need the record, use `data` or `dataAutoFetch`.

#### When a record is stale

A record is stale when it's missing, invalidated, never fetched or dated in the future. For everything else, your `Freshness` rule decides. `NeverStale` skips refreshes based on age, and `AlwaysStale` checks on every visit. You can write a dynamic rule too, but keep it cheap, because it runs during reads.

Time passing doesn't start any work by itself. When you want a check or a fetch, ask for one:

- `fetchIfStale()` checks now and fetches only when the record is stale.
- `refresh()` forces a request.
- `invalidate()` marks the data stale.
- `invalidateAndRefresh()` does both.

If something outside a query changes its data, invalidate every query the change affects.

#### When requests overlap

A query runs its checks, fetches, invalidations and saves one at a time. Requests that overlap can share a fetch, or follow the forced fetch that replaced it.

Each fetch records its start time when its turn comes. If the store holds newer valid data by the time the fetch finishes, the newer data wins.

### Keyed queries

`data.keyed(…)` gives each key a query of its own. `maxFetches` limits how many requests run at the same time, but it doesn't limit store writes.

`state(keys)` and `stateAutoFetch(keys)` emit one map with each key once, in the order you passed them. `refreshAll()` and `fetchAllIfStale()` act on the keys in use now. When a key goes idle, the set can drop its query, but the store keeps its data.

### Compose independent reads

```kotlin
val screen = combineQueries(profile, preferences) { person, options ->
  AccountScreenState(person, options)
}
val title = profile.mapState { it.value?.displayName }
val selected = profiles.view(userId)
val updates = screen.stateAutoFetch
screen.refresh().awaitOrThrow()
```

Here `preferences` is a second query and `profiles` is a keyed query from `data.keyed(…)`.

The result is a read-only `QueryView`. Its cold flows wait until every input has emitted, then emit distinct computed values. A computed value can keep both statuses, including separate errors and saving flags. If you have more inputs, nest your views.

A view doesn't give its sources a shared timestamp or a transaction. It also can't order requests for you. If the second request needs a manifest or an ID that the first one returns, sequence them explicitly in a repository.

Creating a keyed view holds nothing. Collecting it holds the key's query until the collection ends.

## Choose between save and mutate

Use `save` to make one request and store the server's answer. Use `mutate` to show a change immediately and deliver it later.

### Save

`save` runs once. Return the entire updated value from its block, and the query stores it under the same freshness rules as a fetch. If the request or the store write fails, the query marks the data stale, because the server might have applied the change anyway. If your server doesn't return the updated value, run an action and then invalidate the query.

You have two helpers inside the block. `current()` reads the stored value when the save's turn comes, and `skip()` ends the save without a write. A skipped save settles `Cancelled` and leaves the stored value as it is.

Return only the server's answer, since the query stores what you return as newly fetched. The stored value can be out of date, so if you build a write from it, send a version that the server checks.

### Mutate

`mutate` takes a serializable change, shows it immediately and adds it to the outbox. What you see is the base value with the pending changes applied.

Pass the optimistic store directly to `query` or `keyed` to get both `save` and `mutate`. The query and the store share their pending entries. If you have no fetch, use the store alone. For durable replay, use durable stores for both the queue and the base value.

```kotlin
@Serializable data class ChangeNotifications(val enabled: Boolean)

val changes = OutboxKey<ChangeNotifications>("notifications")
val sender = changes.sender { change, id ->
  api.setNotifications(change.enabled, idempotencyKey = id.value)
}
val factory = DataScope.Factory(
  onFailure = ::reportFailure,
  online = online,
  stores = DataStoreOutboxStores(ioScope, queueDirectory),
)
val data = factory.create(ownerScope, setOf(sender))
val store = data.optimisticStore(
  key = changes,
  base = settingsStore,
  apply = { current, change -> current?.copy(notifications = change.enabled) },
)
val settings = data.query(store, Freshness.staleAfter(15.minutes), fetch = api::settings)
settings.save { api.replaceSettings(updated) }.awaitOrThrow()
val change = settings.mutate(ChangeNotifications(true))
change.stored.awaitOrThrow()
```

Here `settingsStore` is the `QueryStore` that holds the confirmed settings, and `updated` is the edited value. The example shows the change only when a settings record exists.

`apply` must have no side effects, and returning null from it removes the visible value. If your sender only acknowledges a change, the store can apply that change again to a base that already includes it. Prefer idempotent assignments like the one here.

If the server returns a complete replacement, use `OutboxKey.replying` with serial ordering. Build its sender with `sender`, or with `deliveringSender` when only some responses include a value. A save and a send that overlap can leave the result stale, so that the next check reconciles it.

### Delivery milestones

A change goes through several stages after you call `mutate`, and you can rely on something different at each one.

| Milestone             | What you can rely on                                                                                                                                                         |
|-----------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Optimistic visibility | Newly computed values include the change before insertion. A previously computed value can still arrive. Rejection or failed insertion removes the change.                   |
| Insertion             | `operation.stored` reports that the insert returned. A fast sender can already have started or even finished. Only a durable store preserves the entry across process death. |
| Acknowledgement       | The outer `OutboxOperation` succeeds when delivery succeeds. A sent entry can still wait for its local commit.                                                               |
| Commitment            | The local base incorporates the response or acknowledged change. A failed local commit can retry or wait for a handle to attach after restart.                               |
| Observation           | Flow collectors independently see new state. To wait for a particular displayed value, collect until that value appears.                                                     |

`isSaving` covers one-shot saves and optimistic changes that still await confirmation. `pending` lists the stored changes that are queued, sending or failed.

When a change fails permanently, it no longer shows, but you can still call `retry(id)` or `discard(id)` on it. A retry returns a new operation. The store for one key rejects a retry or discard of an entry that it knows belongs to another key. The keyed set can manage any key.

For a plain outbox, `outbox.operation(id)` can reattach after a restart. If the ID is unknown, or the outbox has already pruned it, you get a cancelled operation.

### Ordering, retries and cancellation

Entries on one line send in order. You choose the line with an `OutboxOrdering`:

- `Serial`, the default, puts every entry on one line.
- `Keyed("id")` uses a line of its own.
- `Supersede("id")` uses that same line. A new entry drops the waiting one before it when both chose `Supersede`.
- `Concurrent` gives every entry its own line. You have to opt in to it.

`Supersede` can't stop a send that's already in progress. The outbox also doesn't store that choice, so an entry from before a restart still sends. Independent lines and `Concurrent` need changes that give the same result in either order.

To prevent a duplicate of an outstanding entry, pass a `rejectKey`. Failed entries count as outstanding too. The check covers one data scope.

In-memory actions can go further: `Ordering.Keyed` with `OnPrevious.Cancel` replaces a running action. Saves and cancellable actions can't join earlier work, so they take a `NonJoiningAdmission`.

#### Delivery

Register your senders when you create the scope, so that delivery can start before any repository attaches. Use one sender and one local handle per outbox name. Only one data scope at a time should drain a stored queue.

A crash or a failed status write can make the outbox deliver an entry more than once. Deduplicate on the server with `EntryId.value`.

A durable queue sends only while the app runs, so use `OutboxScheduler` to schedule background work. In that work, `factory.awaitDrained()` returns when the active queues are empty or backing off. Queued entries still count as ready while the device is offline, so give the worker a network constraint and a timeout.

#### Retries

`RetryPolicy` controls the delays between automatic fetches and between retries of transient delivery failures. Return a null delay to end automatic retries. A send that throws `PermanentFailure` skips retries, and an explicit fetch bypasses the automatic delay.

When the device reconnects, the library checks active queries and lets failed offline attempts try again. A send that fails while the device is offline uses no attempt and starts no backoff, so its entry sends again on reconnect, unless it threw `PermanentFailure`. When a backoff ends, the outbox sends again. When a query's retry window ends, nothing runs, and the next automatic check can fetch.

#### Cancellation

`Operation.await()` returns a terminal state. `awaitOrThrow()` throws the failure, and returns `OperationState.Cancelled` for cancelled work.

Cancelling a waiter stops only its wait. Cancel the owner to stop its work, including running requests. Work that cancels itself settles as cancelled, but an inner timeout is a failure while the caller is still active.

To wait for several operations, use `Operation.all`. It reports the first failure in input order. With no failure, it reports cancellation if any part was cancelled, and success otherwise.

## Storage and adapters

### Query stores

`QueryStore.inMemory()` and `inMemoryByKey(maxEntries = …)` last as long as the process. `QueryStore.inFile` stores one record in DataStore. Create one active DataStore per file, and give it a scope suitable for file I/O. If the file is corrupt, the store treats it as empty.

Add `cachedIn(data)` to read the backing store once and keep the value in memory. Its `snapshot` has loading, empty and loaded states, including stored nulls.

Edits to a cached store return once they're visible in memory. `flush()` waits for the current edit, or the later edit that replaced it. If the write failed, `flush()` rethrows the failure, and the saver can still write later edits. Flush before shutdown, and avoid writing around the cache.

### Outbox stores

The default outbox is in memory. `DataStoreOutboxStores` keeps a file per queue and rewrites it on each change, so it suits small backlogs.

Your stored entries outlive an app version. Preserve queue names, serialized payloads, key encodings, reply formats and entry IDs across upgrades. The default JSON payload codec ignores unknown fields, so supply defaults for new fields and keep old names readable.

If a whole outbox file is corrupt, the store replaces it with an empty log, which loses its pending work. If only one payload doesn't decode, the outbox keeps it, skips it and reports it as `UnreadableEntryException`, while other rows can proceed. A missing or unreadable replacement reply leaves a stale estimate for the next check to reconcile.

### Write your own

For a custom `QueryStore.of`, make each conditional write and clear atomic with its `keepsStored` check. Invalidate the current record in one update, so that a concurrent edit survives. In a database adapter, use transactions for these operations.

For a custom `OutboxStore`, keep the queue order stable, and check the expected status atomically when you update. The library has helpers for the rest:

- Share an `OutboxStoreRegistry` for typed registration.
- Use `decodeCatching` and `UndecodableRows` for per-row failures.
- Use `isSendable` to pick the next entry to send.
- Use `withUnknownReply()` for a reply that you can't retain.

Every writer must also feed `OutboxChangeLog` after it commits. Call `recordUpdate(entry, expected)` for an update that wrote, `record(ids)` for deleted rows and `recordAll()` for a clear. Then expose `changes()` from the log. Row snapshots alone aren't enough, because a conflated one can miss a fast insert and discard.

## Tests and examples

Add `implementation(project(":data-core-testing"))` to `commonTest`. You get `testDataScope`, a controllable clock, fakes and operation assertions, plus a set of contract tests for your own adapters.

Subclass `QueryStoreContract`, `OutboxStoreContract` or `OutboxStoresContract` for each adapter. For a durable store, also override `reopen`, so the contract checks what survives a restart. For a durable store set, override `newStoresHolding`, so the contract checks a stored row that no longer decodes.

```kotlin
class InMemoryQueryStoreContractTest : QueryStoreContract() {
  override fun TestScope.newStore(): QueryStore<String> = QueryStore.inMemory()
}
```

The module's own tests double as examples:

- [Query examples](src/commonTest/kotlin/dev/zacsweers/fieldspottr/data/core/examples/QueryExamplesTest.kt) exercise both write verbs, independent views and a custom store.
- [Outbox example](src/commonTest/kotlin/dev/zacsweers/fieldspottr/data/core/examples/OutboxExamplesTest.kt) queues two identical notes offline, discards one by entry ID and records the send attempt once the device is online.
- [Read marker batching](src/commonTest/kotlin/dev/zacsweers/fieldspottr/data/core/examples/ReadMarkerBatching.kt) keeps in-flight markers pending until acknowledgement. A later mark triggers another flush. It holds pending network work in memory.
- [Delete with undo](src/commonTest/kotlin/dev/zacsweers/fieldspottr/data/core/examples/DeleteWithUndo.kt) keeps the undo window local and rebuilds hidden notes from queued deletes after restart. The test reuses the same in-memory store to model a durable queue.

Run `./gradlew :data-core:jvmTest :data-core:testAndroidHostTest :data-core:compileKotlinIosSimulatorArm64 :data-core-testing:check` from the repository root. You can build and test the two modules without building the application.

Eight concurrency rules also have [Lean models](lean/README.md): the action runner's keys, the optimistic projection, a query's fetches and saves, the query group, the outbox's lines, the outbox's failed sends, the outbox's restarts and store failures, and an optimistic store's failed commits. `ActionRunnerModelTest`, `OptimisticProjectionModelTest`, `QueryFetchModelTest`, `QueryGroupModelTest`, `OutboxLinesModelTest`, `OutboxRetriesModelTest`, `OutboxStoreModelTest` and `OutboxCommitModelTest` replay each model's cases on the engine from files that are checked in, so the tests need no Lean install.
