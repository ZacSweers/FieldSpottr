-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Finding
import DataCore.RunnerGraph
import DataCore.RunnerProof
import DataCore.Search

/-!
# Tying the replayed runner model to the proved one

`RunnerProof.lean` proves its rules for a small model of one key, `Core`. The Kotlin test replays
the larger model in `Runner.lean`. This file ties the two. `lineOf` reads a `Core` line off a
state of the larger model, for one key. `refinementFindings` checks, in every world the Kotlin
test replays, that each event of the larger model is a run of the small model's steps on every
key.

One event is several of those steps. A `submit` that replaces two waiting commands is a `submit`,
two `claim`s and two `drop`s. `pathTo` finds such a run.

That makes the proof say something about the model the runner is replayed against. The check
itself is a bounded search, so it covers the worlds in `worlds`. What a call joins and which
commands it replaces aren't part of the small model, so the proof says nothing about them.
-/

namespace DataCore.Runner

/--
The small model's view of the commands on `key`, newest first. A call that joined a command or
was turned away made no command, so it has no place in the line.
-/
def lineOf (b : Bounds) (s : State) (key : Nat) : List Core.Command :=
  let calls :=
    (List.range s.slots.length).filter fun c =>
      (specOf b c).key == some key && (s.slotOf c).phase.accepted
  calls.reverse.map fun c =>
    let slot := s.slotOf c
    match slot.phase with
    | .waiting => {}
    | .running | .cleaning => { claim := .started, released := slot.released }
    -- It ended. It was replaced or cancelled while it waited unless its block started.
    | _ => { claim := if s.starts.contains c then .started else .superseded, released := true }

/-- The small model's step that moves command `k` from `now` toward `goal`, if it needs one. -/
def stepToward (k : Nat) (now goal : Core.Command) : Option Core.Step :=
  if now.claim == .undecided then
    match goal.claim with
    | .undecided => none
    | .superseded => some (.claim k)
    | .started => some (.start k)
  else if !now.released && goal.released then
    if now.claim == .started then some (.finish k) else some (.drop k)
  else
    none

/--
A run of the small model from `now` to `goal`, or `none` if this search finds none. It adds the
commands `goal` has more of, then takes the first step some command needs that can happen now. A
run it returns is one the small model has, since each step went through `Core.step`.

The first argument is fuel, as in `settleCalls`.
-/
def pathTo : Nat → List Core.Command → List Core.Command → Option (List Core.Step)
  | 0, _, _ => none
  | fuel + 1, now, goal =>
    if now == goal then
      some []
    else if now.length < goal.length then
      (pathTo fuel ({} :: now) goal).map (.submit :: ·)
    else
      let wanted :=
        (indexed (now.zip goal) 0).filterMap fun (index, (c, g)) =>
          stepToward (now.length - 1 - index) c g
      let possible :=
        wanted.filterMap fun next => (Core.step true now next).map fun after => (next, after)
      match possible with
      | (next, after) :: _ => (pathTo fuel after goal).map (next :: ·)
      | [] => none

def Core.Step.kind : Core.Step → String
  | .submit => "submit"
  | .claim _ => "claim"
  | .start _ => "start"
  | .finish _ => "finish"
  | .drop _ => "drop"

def kinds : List String :=
  ["submit", "claim", "start", "finish", "drop"]

/-- What the check of one world found. -/
structure Refinement where
  /-- How many events it looked at, counted once per key. -/
  events : Nat := 0
  /-- How many of them the small model has no run for. -/
  missing : Nat := 0
  /-- The kinds of small steps the runs used. -/
  used : List String := []

/-- Looks for a run of the small model behind every event of a world, on every key. -/
def refine (d : Design) (b : Bounds) : Except String Refinement := do
  let graph ← graphOf d b
  let fuel := 4 * b.commands.length + 4
  let mut found : Refinement := {}
  for index in [0:graph.states.size] do
    for (_, targets) in graph.edges[index]! do
      for target in targets do
        for key in [0:keyCount b] do
          let before := lineOf b graph.states[index]! key
          let after := lineOf b graph.states[target]! key
          match pathTo fuel before after with
          | some steps =>
            found :=
              { found with
                events := found.events + 1
                used := (found.used ++ steps.map Core.Step.kind).eraseDups }
          | none => found := { found with events := found.events + 1, missing := found.missing + 1 }
  return found

/--
Checks one world: every event is a run of the small model. With `broken`, the design is one the
proof doesn't cover, and the check is that some event isn't. That shows the search can tell the
difference.
-/
def refinementFinding (name : String) (d : Design) (b : Bounds) (broken : Bool := false) : Finding :=
  match refine d b with
  | .error reason => { ok := false, line := s!"runner proof, {name}: {reason}" }
  | .ok found =>
    -- The proof starts from an empty line, so the larger model has to start there too
    let sameStart := (List.range (keyCount b)).all fun key => (lineOf b (start b) key).isEmpty
    { ok := if broken then found.missing > 0 else found.missing == 0 && sameStart
      line :=
        s!"runner proof, {name}: {found.events} events, {found.missing} that the proved model " ++
          "has no run for" ++ (if sameStart then "" else ", and the two models start apart") }

/-- Checks that the worlds together use every kind of step the small model has. -/
def kindsFinding : Finding :=
  let used :=
    (worlds.map fun world =>
      match refine {} world.bounds with
      | .ok found => found.used
      | .error _ => []).flatten
  let unused := kinds.filter fun kind => !used.contains kind
  { ok := unused.isEmpty
    line :=
      "runner proof, every kind of step: " ++
        (if unused.isEmpty then "each one is used" else s!"no event uses {unused}") }

def refinementFindings : List Finding :=
  (worlds.map fun world => refinementFinding world.name {} world.bounds) ++
    [ kindsFinding,
      refinementFinding "a key that counts as free once its newest command gave it up"
        { keyFallsBack := false } cancellableLine (broken := true),
      refinementFinding "a command that doesn't wait for a cancelled block's cleanup"
        { waitsForCleanup := false } cancelRun (broken := true) ]

end DataCore.Runner
