-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.QueryGroup

/-!
# Query group designs that were dropped, each with the schedule that breaks it

Every theorem here names one schedule and says what the model does with it. `by decide` makes
Lean's kernel run the model on that schedule, so a claim that stops being true fails the build.
Each broken design comes with a theorem about the engine's design in the same spot. Where the
engine's design allows the whole schedule, that theorem runs the same events. Where it refuses one
of them, the theorem stops before that event and names the events on offer instead.

A theorem covers its one schedule. `groupFindings` in `QueryGroupGraph.lean` searches every
schedule of a small world for the same faults.
-/

namespace DataCore.QueryGroup

/-- Whether nothing is pending and some stored count is wrong without a stale mark. -/
def missesCompletion (s : State) : Bool :=
  !s.pending && !s.rightAtRest

/-- Whether some stored count is above the server's, so it holds a completion twice. -/
def countsTwice (s : State) : Bool :=
  s.queries.any fun query => decide (query.row.count > s.server.count)

/-- Whether a state offers exactly these events. -/
def offers (d : Design) (b : Bounds) (events : List Event) (s : State) : Bool :=
  enabled d b s == events

/-! ## Generation check -/

/-- A request reads the server, a whole write runs, and then the request returns. -/
def answerAfterWrite : List Event :=
  [.refresh 0, .read 0, .write, .commit, .edit, .answer 0]

/-- Without the check, the answer from before the write replaces the row that the write edited. -/
theorem noGenerationCheck_losesCompletion :
    always { checksGeneration := false } {} (answerAfterWrite ++ [.store 0]) missesCompletion =
      true := by
  decide

/-- With the check the fetch drops that answer and asks again, so the next step is a new read. -/
theorem generationCheck_asksAgain :
    always {} {} answerAfterWrite (offers {} {} [.read 0]) = true := by
  decide

theorem generationCheck_keepsCompletion :
    always {} {} (answerAfterWrite ++ [.read 0, .answer 0, .store 0])
      (fun s => !s.pending && s.rightAtRest) = true := by
  decide

/-! ## Store call under the lock -/

/-- A request returns and passes the check, then a write starts while the store call is open. -/
def writeDuringStore : List Event :=
  [.refresh 0, .read 0, .answer 0, .write]

/-- With the store call outside the lock, the write runs through and the old answer lands on it. -/
theorem storeOutsideLock_losesCompletion :
    always { storesUnderLock := false } {} (writeDuringStore ++ [.commit, .edit, .store 0])
      missesCompletion = true := by
  decide

/-- Under the lock the write can't start, so the store call is the only step on offer. -/
theorem storeUnderLock_holdsTheWrite :
    always {} {} writeDuringStore (offers {} {} [.store 0]) = true := by
  decide

/--
Either rule alone still keeps a completion from counting twice. With both gone, a request that
read the server after a write's server call stores its answer, and the write's row edit adds the
same completion again.
-/
theorem neitherRule_countsTwice :
    always { checksGeneration := false, storesUnderLock := false } {}
      [.refresh 0, .write, .commit, .read 0, .answer 0, .store 0, .edit] countsTwice = true := by
  decide

/-- In the engine's design the answer waits for the lock, so the write's row edit goes first. -/
theorem bothRules_holdTheAnswer :
    always {} {} [.refresh 0, .write, .commit, .read 0, .answer 0] (offers {} {} [.edit]) =
      true := by
  decide

/-! ## A fetch behind the writes called before it -/

/-- Two writes are called, then a refresh, and the first write runs. -/
def refreshBehindTwoWrites : List Event :=
  [.write, .write, .refresh 0, .commit, .edit]

/--
A fetch that only waits for the lock gets it ahead of the second write, so its request is sent
before a write that was called first.
-/
theorem fetchAtItsTurn_passesAWrite :
    always { fetchWaitsForWrites := false } { writes := 2 } refreshBehindTwoWrites
      (·.earlyRequest) = true := by
  decide

/-- The engine's fetch waits for both writes, so the second write's server call is the next step. -/
theorem fetch_waitsForEarlierWrites :
    always {} { writes := 2 } refreshBehindTwoWrites (offers {} { writes := 2 } [.commit]) =
      true := by
  decide

/-! ## A save's place among the writes -/

/-- One save and two writes, with no refresh. -/
def saveBounds : Bounds :=
  { refreshes := 0, writes := 2, saves := 1 }

/-- Two writes are called, then a save, and the first write runs. -/
def saveBehindTwoWrites : List Event :=
  [.write, .write, .save 0, .commit, .edit]

/-- A save that only waits for the lock gets it ahead of the second write, which was called first. -/
theorem saveAtItsTurn_passesAWrite :
    always { saveOrder := .atItsTurn } saveBounds (saveBehindTwoWrites ++ [.saveCommit 0])
      (·.earlySave) = true := by
  decide

/-- The engine's save waits for both writes, so the second write's server call is the next step. -/
theorem save_waitsForEarlierWrites :
    always {} saveBounds saveBehindTwoWrites (offers {} saveBounds [.commit]) = true := by
  decide

/--
A save that takes a place on the writes' line at its call. Here a fetch is in flight when a write
and then the save are called, and the write overlaps the fetch. The fetch asks again and waits for
the save's place, and the save waits for the fetch on its query's line.
-/
def saveBehindFetch : List Event :=
  [.refresh 0, .read 0, .write, .save 0, .commit, .edit, .answer 0]

theorem saveReservingItsPlace_hangs :
    always { saveOrder := .reservesPlace } { saves := 1 } saveBehindFetch
      (stuck { saveOrder := .reservesPlace } { saves := 1 }) = true := by
  decide

/-- The engine's fetch only waits for writes, so it sends its second request. -/
theorem save_letsTheFetchGoOn :
    always {} { saves := 1 } saveBehindFetch (offers {} { saves := 1 } [.read 0]) = true := by
  decide

/-! ## Limit on a wait for requests -/

/-- Two queries, where the request of query 1 waits for query 0. -/
def needsBounds : Bounds :=
  { queries := 2, needs := true }

/--
Query 1 sends a request, a write is called and waits for it, and query 0 refreshes. That refresh
waits for the write, and the request of query 1 waits for that refresh.
-/
def waitInACircle : List Event :=
  [.refresh 1, .write, .refresh 0]

/-- Without a limit nothing can move, and no step is on offer. -/
theorem unlimitedWait_hangs :
    always { wait := .unlimited } needsBounds waitInACircle
      (stuck { wait := .unlimited } needsBounds) = true := by
  decide

/-- With a limit, the limit running out is on offer, and after it the write's server call. -/
theorem limitedWait_runsOut :
    always { wait := .limited } needsBounds waitInACircle
      (offers { wait := .limited } needsBounds [.timeout]) = true := by
  decide

theorem limitedWait_letsTheWriteStart :
    always { wait := .limited } needsBounds (waitInACircle ++ [.timeout])
      (offers { wait := .limited } needsBounds [.commit]) = true := by
  decide

/-! ## A second refresh while a write waits -/

/-- One query that may refresh again while its request is in flight. -/
def sharing : Bounds :=
  { refreshes := 2, shares := true }

/--
A fetch is in its store call when a write queues behind it. Then the query refreshes again, after
the write was called.
-/
def refreshBehindAQueuedWrite : List Event :=
  [.refresh 0, .read 0, .answer 0, .write, .refresh 0]

/--
A refresh that shares any request of the current generation shares this one, which was sent
before the write the refresh came after.
-/
theorem sharingAcrossAWrite_sharesAnEarlyRequest :
    always { sharingChecksWrites := false } sharing refreshBehindAQueuedWrite
      (fun s => s.sharedRequest && s.earlyRequest) = true := by
  decide

/--
The engine replaces the fetch. Its store call never lands, the write runs next, and the new fetch
waits for it.
-/
theorem refresh_replacesARequestBehindAWrite :
    always {} sharing refreshBehindAQueuedWrite
      (fun s => s.replacedRequest && !s.earlyRequest && offers {} sharing [.commit] s) = true := by
  decide

/-- With no write pending, the second refresh shares the request, and one answer settles both. -/
theorem refresh_sharesARequestWithoutAWrite :
    always {} sharing [.refresh 0, .read 0, .refresh 0, .answer 0, .store 0]
      (fun s =>
        s.sharedRequest && !s.replacedRequest &&
          s.queries.all (fun query => query.runs == 1 && query.refreshed == 2)) = true := by
  decide

end DataCore.QueryGroup
