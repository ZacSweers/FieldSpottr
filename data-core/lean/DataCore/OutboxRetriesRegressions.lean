-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.OutboxRetries

/-!
# Outbox behaviors the owner ruled out, each with the schedule that shows it

Every theorem here names one schedule and says what the model does with it. `by decide` makes
Lean's kernel run the model on that schedule, so a claim that stops being true fails the build.
Each ruled-out behavior comes with a theorem about the rule on the same schedule.

A theorem covers its one schedule. `retriesFindings` in `OutboxRetriesGraph.lean` searches every
schedule of a small world for the same faults.
-/

namespace DataCore.OutboxRetries

/-! ## A send that fails while the network is down -/

/-- One entry that may fail once online and once offline, under a policy that allows two sends. -/
def offlineBounds : Bounds :=
  { entries := [plain], maxAttempts := 2, fails := 1, drops := 1, offlineFails := 1 }

/-- The entry's send is in flight when the network drops, and then it fails. -/
def failsOffline : List Event :=
  [.enqueue 0, .drop, .fail 0]

/-- The entry counts nothing and has no backoff, so the reconnect sends it at once. -/
theorem offlineFailure_sendsOnReconnect :
    leads {} offlineBounds (failsOffline ++ [.reconnect])
      (fun s =>
        (s.slotOf 0).stage == .sending && (s.slotOf 0).attempts == 0 &&
          (s.slotOf 0).requests == 2 && s.now == 0) = true := by
  decide

/--
Counted like a failure made online, the entry sits out a backoff that the reconnect doesn't end.
Only time moves it.
-/
theorem countedOfflineFailure_waitsThroughTheReconnect :
    leads { offlineFailureIsFree := false } offlineBounds (failsOffline ++ [.reconnect])
      (fun s =>
        (s.slotOf 0).stage == .queued && (s.slotOf 0).attempts == 1 &&
          (s.slotOf 0).wait == some 10 &&
          enabled { offlineFailureIsFree := false } offlineBounds s == [.tick]) = true := by
  decide

/--
The entry fails once online and sits out its backoff. Its second send is in flight when the
network drops, and then it fails too.
-/
def failsOnlineThenOffline : List Event :=
  [.enqueue 0, .fail 0, .tick, .drop, .fail 0]

/-- The server answered one send, so one of the policy's two sends is left. -/
theorem offlineFailure_keepsTheEntryInLine :
    leads {} offlineBounds failsOnlineThenOffline
      (fun s => (s.slotOf 0).stage == .queued && (s.slotOf 0).attempts == 1 && s.sound offlineBounds) =
        true := by
  decide

/-- Counted, the offline failure is the entry's last send: it fails for good and is reverted. -/
theorem countedOfflineFailure_failsTheEntryForGood :
    leads { offlineFailureIsFree := false } offlineBounds failsOnlineThenOffline
      (fun s =>
        (s.slotOf 0).stage == .failed && (s.slotOf 0).reverted == 1 &&
          (s.slotOf 0).countsOfflineFailure) = true := by
  decide

/-! ## A wait from a failure made while the network is up -/

/-- One entry that may fail once, with one network drop. -/
def backoffBounds : Bounds :=
  { entries := [plain], fails := 1, drops := 1 }

/-- A backoff keeps its deadline across a drop and a reconnect. -/
theorem backoff_outlastsAReconnect :
    leads {} backoffBounds [.enqueue 0, .fail 0, .drop, .reconnect]
      (fun s => s.waits 0 && (s.slotOf 0).wait == some 10 && (s.slotOf 0).requests == 1) = true := by
  decide

/-- A deadline that passes while the network is down sends nothing until the network is back. -/
theorem passedDeadline_sendsOnReconnect :
    leads {} backoffBounds [.enqueue 0, .fail 0, .drop, .tick]
        (fun s => (s.slotOf 0).stage == .queued && !s.waits 0 && (s.slotOf 0).requests == 1) =
        true ∧
      leads {} backoffBounds [.enqueue 0, .fail 0, .drop, .tick, .reconnect]
        (fun s => (s.slotOf 0).stage == .sending && (s.slotOf 0).requests == 2) = true := by
  decide

/-! ## A retry of a failed entry -/

/-- One entry that the server may reject twice and the caller may retry once. -/
def retryBounds : Bounds :=
  { entries := [plain], rejects := 2, retriesOfFailed := 1 }

/-- The server rejects the entry, the caller retries it, and the server takes it. -/
def retriedAndSent : List Event :=
  [.enqueue 0, .reject 0, .retry 0, .accept 0]

/-- The retry applies the change again, so the caller shows what the server has. -/
theorem retry_appliesTheChangeAgain :
    leads {} retryBounds retriedAndSent
      (fun s =>
        (s.slotOf 0).stage == .sent && (s.slotOf 0).applied == 2 && (s.slotOf 0).reverted == 1 &&
          s.sound retryBounds) = true := by
  decide

/-- Requeued without its change, the entry is sent while the caller still shows it reverted. -/
theorem retryWithoutApply_leavesASentChangeReverted :
    leads { retryAppliesAgain := false } retryBounds retriedAndSent
      (fun s =>
        (s.slotOf 0).stage == .sent && (s.slotOf 0).applied == 1 && (s.slotOf 0).reverted == 1 &&
          (s.slotOf 0).unbalanced) = true := by
  decide

/-- A retried entry that the server rejects again is reverted again, once for each apply. -/
theorem secondRejection_revertsAgain :
    leads {} retryBounds [.enqueue 0, .reject 0, .retry 0, .reject 0]
      (fun s =>
        (s.slotOf 0).stage == .failed && (s.slotOf 0).applied == 2 && (s.slotOf 0).reverted == 2 &&
          (s.slotOf 0).attempts == 1 && (s.slotOf 0).handles == [.failed, .succeeded, .failed]) =
        true := by
  decide

/-! ## The open step of the supersede rule -/

/-- Three superseding entries, one failed send and one discard, with the open step allowed. -/
def openBounds : Bounds :=
  { entries := [superseding, superseding, superseding]
    fails := 1, discards := 1, takesTheOpenStep := true }

/--
Entry 0 is with the server when entry 1 arrives. The caller discards entry 1, and entry 0's send
fails, so entry 0 sits out a backoff.
-/
def waitsAfterBeingPassedOver : List Event :=
  [.enqueue 0, .enqueue 1, .discard 1, .fail 0]

/--
The rule: entry 2 discards entry 0, the waiting superseding entry before it, and goes to the
server at once. The engine keeps entry 0, and `Bounds.takesTheOpenStep` says how the replayed
worlds leave this step out.
-/
theorem supersedingEntry_discardsTheOneInABackoff :
    leads {} openBounds (waitsAfterBeingPassedOver ++ [.enqueue 2])
      (fun s =>
        (s.slotOf 0).stage == .discarded && (s.slotOf 0).superseded &&
          (s.slotOf 2).stage == .sending) = true := by
  decide

/-- Without the open step, entry 2 isn't enqueued until entry 0's backoff has ended. -/
theorem openStep_isLeftOut :
    leads {} { openBounds with takesTheOpenStep := false } waitsAfterBeingPassedOver
      (fun s =>
        !(enabled {} { openBounds with takesTheOpenStep := false } s).contains (.enqueue 2)) =
        true := by
  decide

/-! ## A `PermanentFailure` while the network is down -/

/-- One entry that the server may reject, with one network drop. -/
def offlineRejectBounds : Bounds :=
  { entries := [plain], rejects := 1, drops := 1 }

/-- The rejection ends delivery with the network down too: the entry fails, counted and reverted. -/
theorem offlineRejection_failsTheEntry :
    leads {} offlineRejectBounds [.enqueue 0, .drop, .reject 0]
      (fun s =>
        (s.slotOf 0).stage == .failed && (s.slotOf 0).attempts == 1 &&
          (s.slotOf 0).reverted == 1 && (s.slotOf 0).handles == [.failed, .succeeded] &&
          s.sound offlineRejectBounds) = true := by
  decide

/-- Nothing sends it again when the network comes back. -/
theorem offlineRejection_staysFailedAfterTheReconnect :
    leads {} offlineRejectBounds [.enqueue 0, .drop, .reject 0, .reconnect]
      (fun s => (s.slotOf 0).stage == .failed && (s.slotOf 0).requests == 1) = true := by
  decide

/-! ## A retried entry and the entries behind it -/

/-- Three entries on one line, one rejection, one retry and one network drop. -/
def retryOrderBounds : Bounds :=
  { entries := [plain, plain, plain], rejects := 1, drops := 1, retriesOfFailed := 1 }

/-- Retried while the network is down, the older entry goes first when it comes back. -/
theorem retriedOffline_sendsFirstOnReconnect :
    leads {} retryOrderBounds [.enqueue 0, .reject 0, .drop, .enqueue 1, .retry 0, .reconnect]
      (fun s => (s.slotOf 0).stage == .sending && (s.slotOf 1).stage == .queued) = true := by
  decide

/-- Retried behind a newer send, the older entry goes next, ahead of the entry that waited. -/
theorem retriedBehindASend_goesAheadOfTheNextOne :
    leads {} retryOrderBounds
      [.enqueue 0, .reject 0, .enqueue 1, .enqueue 2, .retry 0, .accept 1]
      (fun s =>
        (s.slotOf 0).stage == .sending && (s.slotOf 2).stage == .queued &&
          (s.slotOf 2).requests == 0) = true := by
  decide

/-! ## A superseding entry behind one that was retried after it failed -/

/-- Two superseding entries, one rejection, one retry and one network drop. -/
def supersedeRetriedBounds : Bounds :=
  { entries := [superseding, superseding], rejects := 1, drops := 1, retriesOfFailed := 1 }

/-- Entry 0 fails, the network drops, and the caller retries it, so it waits for the network. -/
def retriedAndWaiting : List Event :=
  [.enqueue 0, .reject 0, .drop, .retry 0]

/-- The worlds a test replays leave out the next call, which the engine and the rule answer apart. -/
theorem supersedeRetried_isHeldBack :
    leads {} supersedeRetriedBounds retriedAndWaiting
      (fun s => fire {} supersedeRetriedBounds s (.enqueue 1) == none) = true := by
  decide

/-- By the rule the new entry discards the retried one, whose handles end cancelled. -/
theorem supersedeRetried_discardsTheRetriedEntry :
    leads {} { supersedeRetriedBounds with takesTheOpenStep := true }
      (retriedAndWaiting ++ [.enqueue 1])
      (fun s =>
        (s.slotOf 0).stage == .discarded && (s.slotOf 0).superseded &&
          (s.slotOf 0).handles == [.failed, .succeeded, .cancelled] &&
          (s.slotOf 1).stage == .queued) = true := by
  decide

/-! ## A handle with no named outcome -/

/-- One entry that may fail once, with one retry that ends its wait. -/
def endedWaitBounds : Bounds :=
  { entries := [plain], fails := 1, retriesOfWaits := 1 }

/-- While the entry still sends, the operation from before the retry has no state. -/
theorem endedWait_leavesTheEarlierHandleOpen :
    leads {} endedWaitBounds [.enqueue 0, .fail 0, .retry 0]
      (fun s =>
        (s.slotOf 0).handles == [.unknown, .succeeded, .pending] &&
          !(enabled {} endedWaitBounds s).isEmpty) = true := by
  decide

/-- The server takes the entry and nothing is left to do, so `observe` shows it as settled. -/
theorem endedWait_restsWithTheEarlierHandle :
    leads {} endedWaitBounds [.enqueue 0, .fail 0, .retry 0, .accept 0]
      (fun s =>
        (s.slotOf 0).handles == [.unknown, .succeeded, .succeeded] &&
          (enabled {} endedWaitBounds s).isEmpty && s.rightAtRest) = true := by
  decide

end DataCore.OutboxRetries
