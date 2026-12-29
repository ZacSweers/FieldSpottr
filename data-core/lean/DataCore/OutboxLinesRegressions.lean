-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.OutboxLines

/-!
# Outbox designs that were dropped, each with the schedule that breaks it

Every theorem here names one schedule and says what the model does with it. `by decide` makes
Lean's kernel run the model on that schedule, so a claim that stops being true fails the build.
Each broken design comes with a theorem about the engine's design in the same spot. Where the
engine's design allows the whole schedule, that theorem runs the same events. Where it refuses one
of them, the theorem stops before that event and says what the engine's design did instead.

A theorem covers its one schedule. `linesFindings` in `OutboxLinesGraph.lean` searches every
schedule of a small world for the same faults.
-/

namespace DataCore.OutboxLines

/-! ## The superseding entry a drain may forget -/

/-- A keyed entry, then two that supersede, with one network drop. -/
def supersedingBounds : Bounds :=
  { entries := [keyed, superseding, superseding], drops := 1 }

/--
Entry 0 is sent, and the drain reads an empty line and holds that read. Entry 1 is stored
meanwhile. The network drops, so entry 1 keeps waiting, and the drain goes on. Then entry 2 is
stored.
-/
def newerEntryDuringAnEmptyRead : List Event :=
  [.enqueue 0, .insert 0, .send 0, .enqueue 1, .insert 1, .drop, .head 0, .enqueue 2, .insert 2]

/--
A drain that forgets whatever entry its line has forgets entry 1, which was stored after its
read. Entry 2 then finds nothing to supersede, and both wait.
-/
theorem forgetfulDrain_leavesTwoEntriesWaiting :
    leads { keepsNewerEntry := false } supersedingBounds newerEntryDuringAnEmptyRead
      (fun s => (s.slotOf 1).status == some .queued && s.supersededStillWaits supersedingBounds) =
        true := by
  decide

/-- The engine's drain keeps an entry it didn't see before its read, so entry 2 discards entry 1. -/
theorem drain_keepsTheNewerEntry :
    leads {} supersedingBounds newerEntryDuringAnEmptyRead
      (fun s => (s.slotOf 1).status == some .discarded && s.sound supersedingBounds) = true := by
  decide

/-! ## The holder of a reject key -/

/-- Two entries with one reject key, on two lines. -/
def rejectBounds : Bounds :=
  { entries := [rejecting 0, rejecting 1] }

/--
When only a stored row holds the key, a second call gets in while the first one's insert is on
its way, and both rows are stored.
-/
theorem storedRowOnly_letsTwoHoldersIn :
    leads { runnerHoldsRejectKey := false } rejectBounds
      [.enqueue 0, .enqueue 1, .insert 0, .insert 1] (fun s => s.twoHolders rejectBounds) = true := by
  decide

/-- The engine turns the second call away at once, and only the first insert is left to happen. -/
theorem rejectKey_turnsTheSecondCallAway :
    leads {} rejectBounds [.enqueue 0, .enqueue 1]
      (fun s => (s.slotOf 1).call == .rejected && enabled {} rejectBounds s == [.insert 0]) =
        true := by
  decide

/-- Entry 0 and entry 2 share a reject key, and all four entries share a line. -/
def rejectedInLineBounds : Bounds :=
  { entries := [rejecting 0, keyed, rejecting 0, keyed] }

/--
Entry 2 waits for its line behind entry 1. When its turn comes, entry 0's row holds its key, so it
is rejected. A rejected call ends at once, so entry 3 behind it starts and reaches its insert.
-/
theorem rejectedCall_letsTheNextOneStart :
    leads {} rejectedInLineBounds
      [.enqueue 0, .insert 0, .enqueue 1, .enqueue 2, .enqueue 3, .insert 1]
      (fun s => (s.slotOf 2).call == .rejected && (s.slotOf 3).call == .atInsert) = true := by
  decide

/-! ## The status check of a claim -/

/-- Two keyed entries, and one discard by the caller. -/
def discardBounds : Bounds :=
  { entries := [keyed, keyed], discards := 1 }

/--
Entry 0 is sent, and the drain reads entry 1 as the next head and holds that read. The caller
discards entry 1, and the drain goes on.
-/
def discardedUnderARead : List Event :=
  [.enqueue 0, .insert 0, .enqueue 1, .insert 1, .send 0, .discard 1, .head 0]

/-- A drain that doesn't check the row again sends entry 1, which was reverted already. -/
theorem uncheckedClaim_sendsADiscardedEntry :
    leads { claimChecksStatus := false } discardBounds (discardedUnderARead ++ [.send 1])
      (fun s => (s.slotOf 1).delivered + (s.slotOf 1).reverted == 2) = true := by
  decide

/-- The engine's drain reads again, finds the line empty, and nothing is left to do. -/
theorem claim_skipsADiscardedEntry :
    leads {} discardBounds discardedUnderARead
      (fun s => (enabled {} discardBounds s).isEmpty && s.rightAtRest) = true := by
  decide

end DataCore.OutboxLines
