-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.RunnerGraph

/-!
# Runner designs that were dropped, each with the schedule that breaks it

Every theorem here names one schedule and says what the model does with it. `by decide` makes
Lean's kernel run the model on that schedule, so a claim that stops being true fails the build.
Each dropped design comes with a theorem about the engine's design on the same schedule.

The first three designs were bugs the runner had. The others are designs its KDoc rules out.

A theorem covers its one schedule. `runnerFindings` in `RunnerGraph.lean` searches every schedule
of the same world for the same fault, and `ActionRunnerSchedulesTest` runs each schedule here on
the real runner.
-/

namespace DataCore.Runner

/-! ## A key behind a cancelled command -/

/-- Command 1 waits behind command 0, and its caller cancels it. Then command 2 is submitted. -/
def callBehindACancelledCommand : List Event :=
  [.submit 0, .submit 1, .cancel 1, .submit 2]

/--
A key that counts as free once its newest command gave it up lets command 2 start at once, beside
command 0, which still runs.
-/
theorem freeKeyBehindACancel_runsTwoBlocks :
    leads { keyFallsBack := false } cancellableLine callBehindACancelledCommand
      (fun s => s.twoHoldOneKey cancellableLine) = true := by
  decide

/-- The engine gives the key back to command 0, so command 2 waits for it. -/
theorem key_fallsBackToTheCommandAhead :
    leads {} cancellableLine callBehindACancelledCommand
      (fun s => (s.slotOf 2).phase == .waiting && s.starts == [0] && s.sound cancellableLine) =
        true := by
  decide

/-! ## A turn that comes as the owner stops -/

/-- Command 1 runs and command 2 waits behind it when the owner stops. -/
def stopWithACommandWaiting : List Event :=
  [.submit 0, .submit 1, .finish 0, .submit 2, .stop]

/--
The stop ends command 1, which is command 2's turn. A turn that doesn't check its owner starts
command 2's block on an owner that has stopped.
-/
theorem uncheckedTurn_startsAfterTheStop :
    leads { checksOwnerAtTurn := false } stopping stopWithACommandWaiting
      (fun s => s.startedAfterStop && s.starts == [0, 1, 2]) = true := by
  decide

/-- The engine's command checks its owner when its turn comes, and ends cancelled. -/
theorem turn_checksItsOwner :
    leads {} stopping stopWithACommandWaiting
      (fun s => (s.slotOf 2).phase == .ended .cancelled && s.starts == [0, 1] && s.sound stopping) =
        true := by
  decide

/-! ## A reject key as its command settles -/

/-- Command 0 ends, and the caller that watched its handle makes call 1 with the same reject key. -/
def callAsTheHolderSettles : List Event :=
  [.submit 0, .finish 0]

/--
A reject key held until its command left the map turns call 1 away, though the caller saw the
command it would collide with settle.
-/
theorem rejectKeyHeldPastSettlement_turnsTheCallerAway :
    leads { rejectKeyFreeOnSettle := false } callInSettlement callAsTheHolderSettles
      (fun s => (s.slotOf 1).phase == .rejected && s.rejectedBySettled) = true := by
  decide

/-- The engine frees the key as the handle settles, so call 1 is let in and its block runs. -/
theorem rejectKey_isFreeOnceTheHandleSettled :
    leads {} callInSettlement callAsTheHolderSettles
      (fun s => (s.slotOf 1).phase == .running && s.sound callInSettlement) = true := by
  decide

/-! ## A caller's cancel right before a call -/

/--
Command 1 waits behind command 0, and command 2 waits behind it. The caller cancels command 2 and
submits command 3 with nothing run in between. Then command 0 ends.
-/
def cancelThenReplace : List Event :=
  [.submit 0, .submit 1, .submit 2, .submit 3, .finish 0]

/--
When a cancel leaves its command for a newer one to find, command 3's walk takes command 2 for a
waiting command of another mode and stops there. Command 1, which command 3 replaces, starts.
-/
theorem unclaimedCancel_runsTheReplacedCommand :
    leads { cancelClaims := false } cancelThenCall cancelThenReplace
      (fun s => s.startedDoomed && s.starts == [0, 1]) = true := by
  decide

/-- The engine's cancel marks command 2 at once, so the walk passes it and replaces command 1. -/
theorem cancel_marksItsCommandAtOnce :
    leads {} cancelThenCall cancelThenReplace
      (fun s => s.starts == [0, 3] && s.sound cancelThenCall) = true := by
  decide

/-! ## When a command replaces the ones ahead -/

/-- Command 2 is submitted while command 1 waits, and then command 0 ends. -/
def replaceThenTurn : List Event :=
  [.submit 0, .submit 1, .submit 2, .finish 0]

/--
A command that replaces the ones ahead when its own turn comes is too late: command 1's turn comes
first, and its block starts.
-/
theorem replaceAtTurn_runsTheReplacedCommand :
    leads { replacesOnSubmit := false } supersedeRun replaceThenTurn
      (fun s => s.startedDoomed && s.starts == [0, 1]) = true := by
  decide

/-- The engine replaces command 1 as command 2 is submitted, so command 2 runs next. -/
theorem submit_replacesTheWaitingCommand :
    leads {} supersedeRun replaceThenTurn
      (fun s => s.starts == [0, 2] && s.sound supersedeRun) = true := by
  decide

/-! ## A cancelled block's cleanup -/

/-- Command 1 cancels command 0, whose block has cleanup to do. -/
def cancelABlockWithCleanup : List Event :=
  [.submit 0, .submit 1]

/-- A command that doesn't wait for the cleanup starts while command 0's block still runs it. -/
theorem noCleanupWait_runsTwoBlocks :
    leads { waitsForCleanup := false } cancelRun cancelABlockWithCleanup
      (fun s => s.twoHoldOneKey cancelRun) = true := by
  decide

/-- The engine's command waits, and starts once the cleanup ends. -/
theorem cancel_waitsForTheCleanup :
    leads {} cancelRun cancelABlockWithCleanup
        (fun s => (s.slotOf 1).phase == .waiting && s.sound cancelRun) = true ∧
      leads {} cancelRun (cancelABlockWithCleanup ++ [.clean 0])
        (fun s => s.starts == [0, 1] && s.sound cancelRun) = true := by
  decide

/-! ## A join across a command in between -/

/-- Call 1 joins command 0. Command 2 has no join key. Call 3 has the join key again. -/
def joinAfterAnotherCommand : List Event :=
  [.submit 0, .submit 1, .submit 2, .submit 3]

/--
A join that looks past any command gives call 3 the handle of command 0, which started before
command 2 was submitted.
-/
theorem joinPastAnyCommand_joinsAcross :
    leads { joinStopsAtOthers := false } joinsAroundACommand joinAfterAnotherCommand
      (fun s => (s.slotOf 3).phase == .joined 0 && s.joinedAcross) = true := by
  decide

/-- The engine stops at command 2, so call 3 makes a command of its own behind it. -/
theorem join_stopsAtACommandInBetween :
    leads {} joinsAroundACommand joinAfterAnotherCommand
      (fun s =>
        (s.slotOf 1).phase == .joined 0 && (s.slotOf 3).phase == .waiting &&
          s.sound joinsAroundACommand) = true := by
  decide

/-! ## Behind a command that gave up its key -/

/-- Command 1 waits behind command 0, which gives up its key and goes on. -/
def giveUpTheKey : List Event :=
  [.submit 0, .submit 1, .release 0]

/-- When the commands behind wait for command 0 to settle, command 1 waits while no block holds its key. -/
theorem waitForSettlement_leavesTheKeyIdle :
    leads { releaseFreesKey := false } givesUpKey giveUpTheKey
      (fun s => (s.slotOf 1).phase == .waiting && s.waitsForNothing givesUpKey) = true := by
  decide

/-- The engine starts command 1 beside command 0, which still runs. -/
theorem release_startsTheNextCommand :
    leads {} givesUpKey giveUpTheKey
      (fun s =>
        (s.slotOf 0).phase == .running && (s.slotOf 1).phase == .running && s.sound givesUpKey) =
          true := by
  decide

end DataCore.Runner
