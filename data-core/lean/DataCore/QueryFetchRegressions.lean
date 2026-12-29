-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.QueryFetchGraph

/-!
# Query designs that were dropped, each with the schedule that breaks it

Every theorem here names one schedule and says what the model does with it. `by decide` makes
Lean's kernel run the model on that schedule, so a claim that stops being true fails the build.
Each dropped design comes with a theorem about the engine's design on the same schedule. One
schedule, `forcedAfterAnInvalidation`, can't run to its end there. The engine's design doesn't
offer its last event, so that theorem stops before it and checks that it isn't on offer.

The first two designs and the one about follow-ups were bugs the query had. The others are designs
its KDoc rules out.

A theorem covers its one schedule. `fetchFindings` in `QueryFetchGraph.lean` searches every
schedule of the same world for the same fault, and `QueryFetchSchedulesTest` runs each schedule
here on the real query.

One recorded fault has no schedule here: a follow-up that passed the one ahead when a save's store
call cancelled itself. The model's writes don't cancel themselves, and the query now treats such a
save as skipped. `QueryAfterSaveTest` stages that case.
-/

namespace DataCore.QueryFetch

/-! ## A takeover across a queued invalidation -/

/--
A check reads fresh data from the store, `invalidate()` queues its mark behind the check, and a
forced request takes the check over.
-/
def takeoverAcrossAnInvalidation : List Event :=
  [.request, .invalidate, .force]

/--
A takeover that leaves the mark to the queued invalidation shows the old value as fresh while the
forced fetch runs, though that fetch started after the `invalidate()` call.
-/
theorem lateMark_showsOldValueAsFresh :
    leads { marksAtTakeover := false } takeoverWhileReading takeoverAcrossAnInvalidation
      (fun s => s.freshUnderALaterFetch) = true := by
  decide

/-- The engine marks the value at the takeover, and the check runs a forced fetch. -/
theorem takeover_marksTheStoredValue :
    leads {} takeoverWhileReading takeoverAcrossAnInvalidation
      (fun s => s.isStale && s.status == .fetching true && s.takeoverMarked && s.sound) = true := by
  decide

/-! ## A forced fetch that's replaced -/

/-- A forced fetch runs, `invalidate()` is called, and a second forced request replaces the first. -/
def forcedReplacedAcrossAnInvalidation : List Event :=
  [.force, .invalidate, .force]

/-- A replaced forced fetch that settles cancelled leaves its caller to ask again. -/
theorem replacedForcedFetch_settlesCancelled :
    leads { replacedFollows := false } forcedAroundAnInvalidation forcedReplacedAcrossAnInvalidation
      (fun s => handleOutcome s 0 == some .cancelled) = true := by
  decide

/-- The engine's handle follows the second forced fetch, so it's still pending. -/
theorem replacedForcedFetch_followsItsReplacement :
    leads {} forcedAroundAnInvalidation forcedReplacedAcrossAnInvalidation
      (fun s => handleOutcome s 0 == none && (s.slotOf 0).follows == some 2 && s.sound) = true := by
  decide

/-- When the second fetch answers, the first caller's handle succeeds with it. -/
theorem replacedForcedFetch_settlesAsItsReplacement :
    leads {} forcedAroundAnInvalidation (forcedReplacedAcrossAnInvalidation ++ [.read, .answer])
      (fun s => handleOutcome s 0 == some .succeeded && !s.isStale && s.sound) = true := by
  decide

/-! ## The stale flag of a fetch that an invalidation overlapped -/

/--
A request has read the server when a save queues behind it and `invalidate()` is called. Then the
request answers. The save keeps the invalidation's mark waiting.
-/
def invalidatedWhileFetching : List Event :=
  [.request, .read, .save, .invalidate, .answer]

/--
A fetch that decides at its start whether its value is stale stores this one unmarked, and it
stays that way while the save runs.
-/
theorem flagAtStart_storesOldValueAsFresh :
    leads { flagAtWrite := false } requestSaveInvalidation invalidatedWhileFetching
      (fun s => !s.isStale && s.wroteFreshAcrossInvalidate) = true := by
  decide

/-- The engine decides just before the write, so the value arrives marked. -/
theorem fetch_storesAnOverlappedValueMarked :
    leads {} requestSaveInvalidation invalidatedWhileFetching
      (fun s => s.isStale && s.store.isSome && s.sound) = true := by
  decide

/-! ## A forced request after an invalidation -/

/--
A forced fetch has read the server when `invalidate()` is called. A second forced request follows,
and the first fetch answers.
-/
def forcedAfterAnInvalidation : List Event :=
  [.force, .read, .invalidate, .force, .answer]

/--
A forced request that shares any forced fetch succeeds here on a value that was read before the
`invalidate()` call it came after.
-/
theorem sharedOldForcedFetch_settlesOnOldValue :
    leads { forcedSharesOnlyAfterInvalidation := false } forcedAroundAnInvalidation
      forcedAfterAnInvalidation (fun s => s.settledOnOldValue) = true := by
  decide

/--
The engine starts a new forced fetch for the second request, so the first fetch is replaced and
can't answer.
-/
theorem forcedRequest_doesNotShareAcrossAnInvalidation :
    leads {} forcedAroundAnInvalidation [.force, .read, .invalidate, .force]
      (fun s =>
        (s.slotOf 2).phase != .shared 0 && (s.slotOf 0).follows == some 2 && s.fetches == 2 &&
          (fire {} forcedAroundAnInvalidation s .answer).isNone && s.sound) = true := by
  decide

/-! ## A forced request across a queued save -/

/-- A forced fetch runs, a save queues behind it, and a second forced request is made. -/
def forcedAcrossASave : List Event :=
  [.force, .save, .force]

/-- A forced request that looks past the save cancels the fetch the save waits for. -/
theorem cancelPastASave_cancelsItsFetch :
    leads { cancelStopsAtSave := false } forcedAroundASave forcedAcrossASave
      (fun s => s.cancelledAcrossSave) = true := by
  decide

/-- The engine stops at the save. The first fetch runs on, and the new forced fetch waits. -/
theorem forcedRequest_stopsAtAQueuedSave :
    leads {} forcedAroundASave forcedAcrossASave
      (fun s =>
        s.fetches == 1 && (s.slotOf 0).follows == none && (s.slotOf 2).phase == .waiting &&
          s.sound) = true := by
  decide

/-! ## A follow-up whose owner stops -/

/-- The first save's follow-up runs and the second save's follow-up waits when the owner stops. -/
def stopWhileAFollowUpWaits : List Event :=
  [.saveFollowed, .write, .saveFollowed, .write, .stop]

/-- A follow-up that doesn't check its owner starts as the one ahead unwinds. -/
theorem uncheckedFollowUp_startsAfterTheStop :
    leads { followUpChecksOwner := false } followUpsAndAStop stopWhileAFollowUpWaits
      (fun s => s.followUps == 2 && s.followUpAfterStop) = true := by
  decide

/-- The engine cancels both saves, and the second follow-up never starts. -/
theorem followUp_checksItsOwner :
    leads {} followUpsAndAStop stopWhileAFollowUpWaits
      (fun s =>
        handleOutcome s 0 == some .cancelled && handleOutcome s 1 == some .cancelled &&
          s.followUps == 1 && !s.followUpAfterStop) = true := by
  decide

/-! ## A mark behind newer data -/

/--
A check fetches stale data, `invalidate()` queues its mark behind it, and a forced request takes
the check over. The forced fetch reads and answers, and then the invalidation has its turn.
-/
def markBehindANewerFetch : List Event :=
  [.request, .invalidate, .force, .read, .answer]

/-- An invalidation that marks whatever is stored marks the value that was read after its call. -/
theorem blindMark_marksNewerData :
    leads { markSkipsNewerData := false } staleWithAnInvalidation markBehindANewerFetch
      (fun s => s.markedWithoutCause) = true := by
  decide

/-- The engine's invalidation skips its mark, and the value stays fresh. -/
theorem invalidation_skipsItsMarkBehindNewerData :
    leads {} staleWithAnInvalidation markBehindANewerFetch
      (fun s => !s.isStale && s.markSkipped && s.sound) = true := by
  decide

/-! ## An unforced request after an invalidation -/

/--
A request has read the server when `invalidate()` is called. A second request follows, and the
first answers.
-/
def requestAfterAnInvalidation : List Event :=
  [.request, .read, .invalidate, .request, .answer]

/--
A request that shares a fetch behind the invalidation succeeds on a value that was read before
the `invalidate()` call it came after.
-/
theorem sharedOldCheck_settlesOnOldValue :
    leads { requestSharesNewestOnly := false } requestsAroundAnInvalidation
      requestAfterAnInvalidation (fun s => s.settledOnOldValue) = true := by
  decide

/-- The engine gives the second request a check of its own, which fetches again. -/
theorem request_doesNotShareAcrossAnInvalidation :
    leads {} requestsAroundAnInvalidation requestAfterAnInvalidation
      (fun s =>
        handleOutcome s 0 == some .succeeded && handleOutcome s 2 == none && s.fetches == 2 &&
          s.sound) = true := by
  decide

end DataCore.QueryFetch
