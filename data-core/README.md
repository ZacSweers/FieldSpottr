# Data core

Data core is a Kotlin Multiplatform library for cached reads, one-shot actions and replayable writes. It targets Android, JVM, iOS Arm64 and iOS Simulator Arm64. Its public package is `dev.zacsweers.fieldspottr.data.core`. The library has no application, UI, dependency injection or database schema dependency.

## Choose an API

| What the caller needs | Start with | What completion means |
| --- | --- | --- |
| Read a value and refresh it when stale | `data.query(store, freshness, fetch = …)` | A fetch has finished its conditional store write, or a freshness check found no work. |
| Read the same resource for many IDs | `data.keyed(…)` | Requests for the same ID share a query. Different IDs can fetch concurrently. |
| Apply a complete server response | `query.save { … }` | One request and the conditional store write have finished. |
| Show a change immediately and deliver it later | `query.mutate(change)` over an optimistic store | `stored` follows insertion. The outer operation follows delivery. |
| Queue a command without a query | `data.outbox(key).enqueue(payload)` | The outbox follows the same insertion and delivery rules. |
| Run a one-shot action without a complete response | `data.newActionRunner().run { … }` | The action and its children have finished. Invalidate affected queries after success. |
| Edit the stored data of several queries after a write | `data.write(group) { … }`, with one `data.newQueryGroup()` passed as `group` to all of those queries | The write and its edits have finished. A fetch of the group that overlapped it asks again. |
| Observe several independent resources together | `combineQueries(a, b) { … }` | Each source retains its own state. Refresh waits for all sources. |

### Own the work

Use `implementation(project(":data-core"))` in the consumer's `commonMain`. Apply the Kotlin serialization plugin for `@Serializable` payloads. Create one `DataScope` for the coroutine scope that owns the work. Keep each query and action runner so callers share their work. Give the scope a failure handler that can run on any thread. Use `onFetchFailure` to route fetch errors separately and a `QueryListener`, `ActionListener` or `OutboxListener.Factory` to observe progress.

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

`state` is passive. `stateAutoFetch` checks the first record, even for `first()`. Its first emission can still contain stale data or no data. Collect until the state you need arrives. Both flows pair the record with the fetch status and `isSaving`. A failed refresh can leave useful data on screen. `fetched == null` means absent. A non-null `Fetched` can hold a null value. Use `data` or `dataAutoFetch` when only the record matters.

Missing, invalidated, never-fetched and future-dated records are stale. `Freshness.NeverStale` skips age-based refreshes. `AlwaysStale` checks on every visit. A dynamic rule runs during reads and should be cheap. Time passing alone starts no work. Use `fetchIfStale()` to check explicitly, `refresh()` to force a request, `invalidate()` to mark data stale or `invalidateAndRefresh()` to do both. Invalidate every affected query after an external change.

A query serializes checks, fetches, invalidations and saves. Overlapping requests can join or follow a forced replacement. A fetch records its start time once admitted, after any wait for its turn. Newer valid data can win the store write. For keyed queries, `maxFetches` limits concurrent requests but not store writes. `state(keys)` and `stateAutoFetch(keys)` emit one map in distinct input order. `refreshAll()` and `fetchAllIfStale()` address keys currently in use. An idle key can release its query while the store retains its data.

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

Here `preferences` is a second query and `profiles` is a keyed query from `data.keyed(…)`. A `QueryView` is read-only. Its cold flows emit distinct computed values after each input has emitted. A computed value can keep both statuses, including separate errors and saving flags. There is no shared timestamp or cross-source transaction. Nest views for additional inputs. Creating a keyed view acquires nothing. Cancelling collection releases its observation. If a second request depends on a manifest or an ID returned by the first, sequence those requests explicitly in a repository.

## Choose between save and mutate

`save` runs once. Return the entire updated value. The query stores it under the same freshness rules as a fetch. A failure marks data stale because the server might have applied the write. For a response-less request, use an action followed by invalidation.

Inside `save`, `current()` reads the stored value when the save's turn comes, and `skip()` ends the save without a write. A skipped save settles `Cancelled` and leaves the stored value as it is. Return only the server's answer, since the query stores what you return as newly fetched. The stored value can be out of date, so a write built from it needs a version that the server checks.

`mutate` takes a serializable change. It updates the projection immediately and submits the change to the outbox. The projection is the base value with pending changes applied. Pass the optimistic store directly to `query` or `keyed` to expose both `save` and `mutate`. The query and store share pending entries. Use the store alone if you have no fetch. For durable replay, use durable stores for the queue and the base value.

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

Here `settingsStore` is the `QueryStore` that holds the confirmed settings and `updated` is the edited value. Keep `apply` pure. A null result removes the projected value. The example needs an existing settings record to project the change. With an acknowledgement-only sender the same mutation can be applied again to an already updated base. Prefer idempotent assignments. For a complete server replacement, use `OutboxKey.replying` with `sender` (or `deliveringSender` for mixed responses) and serial ordering. An overlapping save and send can leave the result stale so the next check reconciles it.

### Delivery milestones

| Milestone | What you can rely on |
| --- | --- |
| Optimistic visibility | Newly computed values include the change before insertion. A previously computed value can still arrive. Rejection or failed insertion removes the change. |
| Insertion | `operation.stored` reports that the insert returned. A fast sender can already have started or even finished. Only a durable store preserves the entry across process death. |
| Acknowledgement | The outer `OutboxOperation` succeeds when delivery succeeds. A sent entry can still owe a local commit. |
| Commitment | The local base incorporates the response or acknowledged change. A failed local commit can retry or wait for a handle to attach after restart. |
| Observation | Flow collectors independently see new state. To wait for a particular displayed value, collect until that value appears. |

`isSaving` covers one-shot saves and projected changes awaiting confirmation. `pending` lists stored queued, sending and failed changes. A permanently failed change leaves the projection but stays available to `retry(id)` or `discard(id)`. One key's store rejects an entry it knows is another key's. The keyed set can manage any key. A retry creates a new handle. For a plain outbox, `outbox.operation(id)` can reattach after restart. An unknown or pruned ID returns a cancelled operation.

### Ordering, retries and cancellation

Use `OutboxOrdering.Serial` by default. `Keyed("id")` creates a separate line, whose entries send in order. `Supersede("id")` can drop a previous waiting superseding entry in the current process. A send in progress can still finish. Independent lines and opt-in `Concurrent` require changes that commute. A `rejectKey` prevents a duplicate outstanding entry, including failed entries. The check is coordinated within a data scope. For in-memory actions, `Ordering.Keyed` also supports replacing a running action with `OnPrevious.Cancel`. Saves and cancellable actions take `NonJoiningAdmission`.

Register senders when creating the scope so delivery can start before repositories attach. Use one sender and one local handle per outbox name. Only one data scope at a time should drain a stored queue. Delivery can repeat after a crash or a failed status write. Deduplicate on the server with `EntryId.value`. A durable queue needs the application to run again. Use `OutboxScheduler` to arrange background work. `factory.awaitDrained()` returns when active queues are empty or backing off. Offline ready work can keep it waiting, so give the worker connectivity constraints and a timeout.

`RetryPolicy` controls automatic fetch delays and transient delivery retries. A send throwing `PermanentFailure` skips retries. A null policy delay ends automatic retries. Explicit fetches bypass automatic delays. Reconnection checks active queries and allows failed offline attempts to try again. A backoff deadline schedules outbox delivery. A query retry window only gates future checks.

`Operation.await()` returns a terminal state. `awaitOrThrow()` throws a failure and returns a cancelled state for cancelled work. Cancelling a waiter stops that wait. Cancelling the owner stops its work, including running requests. Explicit self-cancellation settles as cancelled. An inner timeout while the caller is still active is a failure. `Operation.all` waits for all parts and reports the first failure in input order, then cancellation if any part was cancelled, otherwise success.

## Storage and adapters

- `QueryStore.inMemory()` and `inMemoryByKey(maxEntries = …)` are process-local. `QueryStore.inFile` stores one record in DataStore. Create one active DataStore per file and give it a scope suitable for file I/O.
- `cachedIn(data)` reads the backing store once. Use `snapshot` for loading, empty and loaded states, including stored nulls. Edits return once visible in memory. `flush()` waits for the current edit or its coalesced replacement, rethrows a persistence failure and leaves the saver available for later edits. Flush before shutdown and avoid writing around the cache.
- The default outbox is in memory. `DataStoreOutboxStores` rewrites a file per queue and suits small backlogs. Preserve queue names, serialized payloads, key encodings, reply formats and entry IDs across upgrades. The default JSON payload codec ignores unknown fields. Supply defaults for new fields and keep old names readable.
- The supplied file stores treat a corrupt query file as empty and replace a corrupt outbox file with an empty log. The latter loses pending work. A single undecodable payload is retained, skipped and reported as `UnreadableEntryException`. Other rows can proceed. A missing or unreadable replacement reply leaves a stale estimate for reconciliation.

For a custom `QueryStore.of`, make each conditional write and clear atomic with its `keepsStored` check. Invalidate the current record in one update so a concurrent edit survives. A database adapter should implement these operations in transactions.

For a custom `OutboxStore`, keep queue order stable and check the expected status atomically when updating. Share an `OutboxStoreRegistry` for typed registration. Use `decodeCatching` and `UndecodableRows` for per-row failures, `isSendable` to pick the next entry to send and `withUnknownReply()` for a reply that cannot be retained. Feed `OutboxChangeLog` after commit from every writer. Call `recordUpdate(entry, expected)` for an update that wrote, `record(ids)` for deleted rows and `recordAll()` for a clear. Expose `changes()` from the log. Conflated row snapshots alone can miss a fast insert and discard.

## Tests and examples

Add `implementation(project(":data-core-testing"))` to `commonTest`. The testing module includes `testDataScope`, a controllable clock, fakes, operation assertions, `QueryStoreContract`, `OutboxStoreContract` and `OutboxStoresContract`. Subclass the contracts for each adapter. For a durable store, also override `reopen` so the contract checks what survives a restart. For a durable store set, override `newStoresHolding` so the contract checks a stored row that no longer decodes.

```kotlin
class InMemoryQueryStoreContractTest : QueryStoreContract() {
  override fun TestScope.newStore(): QueryStore<String> = QueryStore.inMemory()
}
```

- [Query examples](src/commonTest/kotlin/dev/zacsweers/fieldspottr/data/core/examples/QueryExamplesTest.kt) exercise both write verbs, independent views and a custom store.
- [Outbox example](src/commonTest/kotlin/dev/zacsweers/fieldspottr/data/core/examples/OutboxExamplesTest.kt) queues two identical notes offline, discards one by entry ID and records the send attempt when connectivity returns.
- [Read marker batching](src/commonTest/kotlin/dev/zacsweers/fieldspottr/data/core/examples/ReadMarkerBatching.kt) keeps in-flight markers pending until acknowledgement. A later mark triggers another flush. Pending network work is in memory.
- [Delete with undo](src/commonTest/kotlin/dev/zacsweers/fieldspottr/data/core/examples/DeleteWithUndo.kt) keeps the undo window local and rebuilds hidden notes from queued deletes after restart. The test reuses the same in-memory store to model a durable queue.

Run `./gradlew :data-core:jvmTest :data-core:testAndroidHostTest :data-core:compileKotlinIosSimulatorArm64 :data-core-testing:check` from the repository root. The two modules can build and run their tests without building the application.
