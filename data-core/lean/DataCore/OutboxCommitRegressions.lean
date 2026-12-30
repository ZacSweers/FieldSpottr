-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.OutboxCommit

/-!
# An optimistic store's failed commits, each with the schedule that shows the rule

Every theorem here names one schedule and says what the model does with it. `by decide` makes
Lean's kernel run the model on that schedule, so a claim that stops being true fails the build.

A theorem covers its one schedule. `commitFindings` in `OutboxCommitGraph.lean` searches every
schedule of a small world.
-/

namespace DataCore.OutboxCommit

/-- Two changes, one commit that may fail, one rejection and one stop. -/
def lostCommitBounds : Bounds :=
  { entries := 2, rejects := 1, lostCommits := 1, stops := 1 }

/-- The server takes change 0, and the base's write for its commit throws. -/
def commitFails : List Event :=
  [.mutate 0, .acceptUncommitted 0]

/--
The operation succeeds, the change still shows, the base lacks it, `pending` no longer lists it and
the server gets no second request.
-/
theorem failedCommit_keepsTheChangeVisible :
    leads lostCommitBounds commitFails
      (fun s =>
        baseOf s == some [] && shownOf s == [0] && (pendingOf s).isEmpty &&
          (s.slotOf 0).handles == [.succeeded, .succeeded] && (s.slotOf 0).requests == 1) =
        true := by
  decide

/-- A change sent next shows too, and its commit waits behind the failed one. -/
theorem laterCommit_waitsBehindTheFailedOne :
    leads lostCommitBounds (commitFails ++ [.mutate 1, .accept 1])
      (fun s =>
        baseOf s == some [] && shownOf s == [0, 1] && (s.slotOf 1).commit == .held &&
          (s.slotOf 1).handles == [.succeeded, .succeeded]) = true := by
  decide

/--
The next owner's store commits the change, with no second request, and marks the base stale since
it didn't make the change.
-/
theorem nextOwner_commitsAndMarksTheBaseStale :
    leads lostCommitBounds (commitFails ++ [.stop, .start, .attach])
      (fun s =>
        baseOf s == some [0] && shownOf s == [0] && s.stale && (s.slotOf 0).requests == 1) =
        true := by
  decide

/--
A change that an earlier owner made is still to send when the next owner's store attaches. The
store commits it as the server takes it, and the base is stale then too.
-/
theorem laterOwner_marksTheBaseStaleForALateSend :
    leads lostCommitBounds [.mutate 0, .stop, .start, .attach, .accept 0]
      (fun s => baseOf s == some [0] && s.stale && (s.slotOf 0).requests == 2) = true := by
  decide

/-- A change that the same owner made and committed leaves no stale mark. -/
theorem ownChange_leavesNoStaleMark :
    leads lostCommitBounds [.mutate 0, .accept 0]
      (fun s => baseOf s == some [0] && !s.stale) = true := by
  decide

/-- A rejected change stops showing and stays in `pending` as failed. -/
theorem rejectedChange_stopsShowing :
    leads lostCommitBounds [.mutate 0, .reject 0]
      (fun s =>
        (shownOf s).isEmpty && pendingOf s == [(0, .failed)] && baseOf s == some [] &&
          (s.slotOf 0).handles == [.failed, .succeeded]) = true := by
  decide

end DataCore.OutboxCommit
