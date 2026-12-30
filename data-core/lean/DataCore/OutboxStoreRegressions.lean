-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.OutboxStore

/-!
# Outbox restarts and store failures, each with the schedule that shows the rule

Every theorem here names one schedule and says what the model does with it. `by decide` makes
Lean's kernel run the model on that schedule, so a claim that stops being true fails the build.

A theorem covers its one schedule. `storeFindings` in `OutboxStoreGraph.lean` searches every
schedule of a small world for the same faults.
-/

namespace DataCore.OutboxStore

/-! ## A handle that attaches while a request is with the server -/

/-- Two entries, two stops, and a handle that may attach during a send. -/
def midSendBounds : Bounds :=
  { entries := 2, stops := 2, attachesMidSend := true }

/--
A new owner sends entry 0 with no handle attached. Entry 1 is with the server when the handle
attaches.
-/
def attachesMidSend : List Event :=
  [.enqueue 0, .enqueue 1, .stop, .start, .accept 0, .attach]

/-- The handle commits entry 0 as it attaches (`OutboxEntry.isOwed`). -/
theorem attach_commitsWhatWaited :
    leads {} midSendBounds attachesMidSend
      (fun s =>
        (s.slotOf 0).commit == .done && (s.slotOf 1).stage == .sending && s.sound) = true := by
  decide

/-- Settled late, entry 0 still waits for a handle while one is attached. -/
theorem lateSettle_leavesTheEntryWaiting :
    leads { settlesAtAttach := false } midSendBounds attachesMidSend
      (fun s => (s.slotOf 0).commit == .owed && s.owesWhileAttached) = true := by
  decide

/-- Settled late, the commit runs once the request for entry 1 ends. -/
theorem lateSettle_commitsWhenTheSendEnds :
    leads { settlesAtAttach := false } midSendBounds (attachesMidSend ++ [.accept 1])
      (fun s => (s.slotOf 0).commit == .done && (s.slotOf 1).commit == .done) = true := by
  decide

/--
Settled late, an owner that stops before the request ends never commits entry 0, though its handle
was attached.
-/
theorem lateSettle_losesToAStop :
    leads { settlesAtAttach := false } midSendBounds (attachesMidSend ++ [.stop])
      (fun s => (s.slotOf 0).commit == .owed && s.owner == .off) = true := by
  decide

/-- Under the rule the same stop finds entry 0 committed. -/
theorem attach_commitsBeforeAStop :
    leads {} midSendBounds (attachesMidSend ++ [.stop])
      (fun s => (s.slotOf 0).commit == .done && s.owner == .off) = true := by
  decide

/-- Two entries, two stops, a commit that fails, and a handle that may attach during a send. -/
def failedCommitMidSendBounds : Bounds :=
  { entries := 2, lostCommits := 1, stops := 2, attachesMidSend := true }

/--
Entry 0's commit failed under one owner. The next owner's handle attaches while entry 1 is with the
server. Settled late, the handle finishes entry 0's commit once that request ends, as it does for
an entry that was never committed.
-/
theorem lateSettle_finishesAFailedCommit :
    leads { settlesAtAttach := false } failedCommitMidSendBounds
      [.enqueue 0, .stop, .start, .accept 0, .attachUncommitted, .tick, .enqueue 1, .stop, .start,
        .attach, .accept 1]
      (fun s => (s.slotOf 0).commit == .done && (s.slotOf 1).commit == .done) = true := by
  decide

/-! ## A send that a stop cuts off -/

/-- One entry and one stop. -/
def cutOffBounds : Bounds :=
  { entries := 1, stops := 1 }

/-- The stop cancels the handle, keeps the entry and reverts nothing. -/
theorem stop_keepsTheEntry :
    leads {} cutOffBounds [.enqueue 0, .stop]
      (fun s =>
        (s.slotOf 0).stage == .queued && (s.slotOf 0).cutOff &&
          (s.slotOf 0).handles == [.cancelled, .succeeded] && (s.slotOf 0).reverted == 0) =
        true := by
  decide

/-- The new owner sends the entry again, and the server takes it once. -/
theorem newOwner_sendsTheEntryAgain :
    leads {} cutOffBounds [.enqueue 0, .stop, .start, .accept 0]
      (fun s =>
        (s.slotOf 0).requests == 2 && (s.slotOf 0).delivered == 1 &&
          (s.slotOf 0).commit == .owed) = true := by
  decide

/-! ## A backoff that outlives its owner -/

/-- One entry that may fail once, one stop, and a tick of four seconds. -/
def storedWaitBounds : Bounds :=
  { entries := 1, tick := 4, fails := 1, stops := 1 }

/-- The entry fails and waits until second 10. The owner stops at second 4, and a new one starts. -/
def restartsMidWait : List Event :=
  [.enqueue 0, .fail 0, .tick, .stop, .start]

/-- The new owner sends nothing before the stored deadline. -/
theorem newOwner_waitsOutTheStoredBackoff :
    leads {} storedWaitBounds (restartsMidWait ++ [.tick])
      (fun s =>
        s.now == 8 && (s.slotOf 0).stage == .queued && (s.slotOf 0).wait == some 10 &&
          (s.slotOf 0).requests == 1) = true := by
  decide

/-- It sends the entry at the deadline. -/
theorem newOwner_sendsAtTheStoredDeadline :
    leads {} storedWaitBounds (restartsMidWait ++ [.tick, .tick])
      (fun s =>
        s.now == 10 && (s.slotOf 0).stage == .sending && (s.slotOf 0).requests == 2) = true := by
  decide

/-! ## A commit that fails as the handle attaches -/

/-- One entry, two stops, and one commit the store may fail to write. -/
def lostCommitBounds : Bounds :=
  { entries := 1, lostCommits := 1, stops := 2 }

/-- A new owner sends the entry with no handle, and the commit fails when the handle attaches. -/
def commitFails : List Event :=
  [.enqueue 0, .stop, .start, .accept 0, .attachUncommitted]

/-- The entry stays sent and uncommitted, and the server gets no second request. -/
theorem failedCommit_sendsNothingAgain :
    leads {} lostCommitBounds commitFails
      (fun s =>
        (s.slotOf 0).commit == .held && (s.slotOf 0).requests == 2 &&
          (s.slotOf 0).delivered == 1 && enabled {} lostCommitBounds s == [.tick, .stop]) =
        true := by
  decide

/-- The next owner's handle finishes the commit. -/
theorem nextHandle_finishesTheCommit :
    leads {} lostCommitBounds (commitFails ++ [.stop, .start, .attach])
      (fun s => (s.slotOf 0).commit == .done && (s.slotOf 0).requests == 2) = true := by
  decide

end DataCore.OutboxStore
