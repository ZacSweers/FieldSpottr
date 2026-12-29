-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Finding
import DataCore.QueryGroup
import DataCore.QueryGroupProof
import DataCore.Search

/-!
# Tying the replayed query group model to the proved one

`QueryGroupProof.lean` proves its rule for a small model, `Core.Group`. The Kotlin test replays
the larger model in `QueryGroup.lean`. This file ties the two: `project` reads a `Core.Group` off
a state of the larger model, and `refinementFindings` checks, in a few worlds with one query, that
the larger model starts where the small one does and that every step of it either leaves that
reading alone or is one step of the small model.

That makes the proof say something about the model the engine is replayed against. The check
itself is a bounded search, so it covers the worlds listed here. It leaves out saves, writes that
fail, and more than one query, which the small model doesn't have.
-/

namespace DataCore.QueryGroup

/-- The phase of write `index`. -/
def State.writePhaseOf (s : State) (index : Nat) : Option WritePhase :=
  match s.writes[index]? with
  | some write => some write.phase
  | none => none

/-- Who holds the lock, as the small model names it. `none` for a holder it doesn't have. -/
def lockOf (s : State) : Option Core.Lock :=
  match s.holder with
  | none => some .free
  | some (.write index) =>
    match s.writePhaseOf index with
    | some .atCommit => some .beforeCommit
    | some .atEdit => some .afterCommit
    | _ => none
  | some (.query index) =>
    match s.phaseOf index with
    | some (.fetchAtStore _ _ answer _) => some (.storing answer.count)
    | _ => none

/-- The request of query 0 that is in flight and hasn't reached its store call. -/
def requestOf (s : State) : Option Core.Request :=
  match s.phaseOf 0 with
  | some (.fetchAtRead sentIn _) => some { sentIn, answer := none }
  | some (.fetchAtAnswer sentIn _ answer) => some { sentIn, answer := some answer.count }
  | some (.fetchWantsStore sentIn _ answer) => some { sentIn, answer := some answer.count }
  | _ => none

/-- The small model's view of a state, or `none` for a state it can't describe. -/
def project (s : State) : Option Core.Group :=
  match lockOf s, s.queries[0]? with
  | some lock, some query =>
    some
      { server := s.server.count
        stored := query.row.count
        generation := s.generation
        lock := lock
        request := requestOf s }
  | _, _ => none

def coreSteps : List (String × Core.Step) :=
  [ ("send", .send), ("read", .read), ("check", .check), ("store", .store), ("begin", .begin),
    ("commit", .commit), ("edit", .edit) ]

/--
The small model's step that takes `s` to `next`: `same` when both read the same, the step's name,
or `none` when no step does.
-/
def stepBetween (s next : State) : String :=
  match project s, project next with
  | some before, some after =>
    if before == after then
      "same"
    else
      match coreSteps.find? fun (_, step) => Core.step true before step == some after with
      | some (name, _) => name
      | none => "none"
  | _, _ => "none"

/--
Each single step of the larger model from `s`: an inner step while one is possible, else an
event. The larger model takes an event only once its inner steps have ended.
-/
def singleSteps (d : Design) (b : Bounds) (s : State) : Except String (List (Move State)) :=
  let following :=
    match internal d s with
    | [] => (events b).filterMap (fire d b s)
    | inner => inner
  .ok
    (following.map fun next =>
      let name := stepBetween s next
      (name, [next], name != "none"))

/--
Checks one world: every step is the small model's, and each of its seven steps occurs. With
`broken`, the design is one the proof doesn't cover, and the check is that some step isn't the
small model's. That shows the search can tell the difference.
-/
def refinementFinding (name : String) (d : Design) (b : Bounds) (broken : Bool := false) : Finding :=
  match explore (start b) (fun s => (project s).isSome) (singleSteps d b) with
  | .error reason => { ok := false, line := s!"query group proof, {name}: {reason}" }
  | .ok graph =>
    let taken := (graph.edges.toList.map fun edges => edges.map (·.1)).flatten
    let missing := (coreSteps.map (·.1)).filter fun step => !taken.contains step
    let other := (taken.filter (· == "none")).length
    -- The proof starts from the small model's start, so the larger model has to start there too
    let sameStart := project (start b) == some {}
    { ok := if broken then other > 0 else graph.sound && missing.isEmpty && sameStart
      line :=
        s!"query group proof, {name}: {graph.states.size} states, {taken.length} steps, " ++
          s!"{other} that the proved model lacks" ++
          (if missing.isEmpty then "" else s!", and no step is its {missing}") ++
          (if sameStart then "" else ", and the two models start apart") }

def refinementFindings : List Finding :=
  [ refinementFinding "two refreshes and two writes" {} { refreshes := 2, writes := 2 },
    refinementFinding "three refreshes and a write" {} { refreshes := 3 },
    refinementFinding "a refresh and three writes" {} { writes := 3 },
    refinementFinding "two refreshes and two writes that wait for requests" { wait := .limited }
      { refreshes := 2, writes := 2 },
    refinementFinding "no generation check" { checksGeneration := false } {} (broken := true),
    refinementFinding "a store call outside the lock" { storesUnderLock := false } {}
      (broken := true) ]

end DataCore.QueryGroup
