-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Finding
import DataCore.OutboxLines
import DataCore.Search

/-!
# Every state of a bounded outbox

`graphOf` follows every event from every state the model can reach, within some `Bounds`, with
`explore` from `Search.lean`.

* `linesFindings` checks the model's rules on every state, and checks that each broken `Design`
  breaks the rule it should. `lake exe check-models` prints them.
* `linesFile` prints the graphs for the Kotlin test `OutboxLinesModelTest`, which runs the same
  events on the real engine. After each event the engine must show what the model shows: the same
  `observe` text and the same events on offer.

These are compiled searches. Their result is the program's word about the worlds in `worlds`, and
it says nothing about larger ones.
-/

namespace DataCore.OutboxLines

/-- The events of a state, each with its one outcome, for `explore`. -/
def moves (d : Design) (b : Bounds) (s : State) : Except String (List (Move State)) :=
  .ok
    ((events b).filterMap fun event =>
      (fire d b s event).map fun next => (event.name, [next], next.sound b))

/-- Every state a world can reach. -/
def graphOf (d : Design) (b : Bounds) : Except String (Graph State) :=
  explore (start b) (State.sound b) (moves d b)

/-- A bounded world to check and print: its name and its bounds. -/
structure World where
  name : String
  bounds : Bounds

/-- The worlds the Kotlin test replays. Each is small enough to list every state. -/
def worlds : List World :=
  [ { name := "three superseding entries and a discard"
      bounds := { entries := [superseding, superseding, superseding], discards := 1 } },
    { name := "a keyed entry and two superseding ones with a network drop"
      bounds := { entries := [keyed, superseding, superseding], drops := 1 } },
    { name := "two superseding entries enqueued offline with a discard"
      bounds := { entries := [superseding, superseding], discards := 1, online := false } },
    { name := "a keyed entry between two superseding ones, offline"
      bounds := { entries := [superseding, keyed, superseding], online := false } },
    { name := "three entries with one reject key on two lines"
      bounds := { entries := [rejecting 0, rejecting 1, rejecting 1] } },
    { name := "a call rejected for a stored row with another call behind it"
      bounds := { entries := [rejecting 0, keyed, rejecting 0, keyed] } },
    { name := "two superseding entries with a network drop and a restart"
      bounds := { entries := [superseding, superseding], drops := 1, restarts := 1 } },
    { name := "two entries on one line and one on another"
      bounds := { entries := [keyed, keyed, { line := 1 }] } },
    { name := "three superseding entries with a network drop, a discard and a restart"
      bounds :=
        { entries := [superseding, superseding, superseding]
          discards := 1, drops := 1, restarts := 1 } } ]

def Spec.text (spec : Spec) : String :=
  let kind := if spec.supersedes then "s" else "k"
  let key :=
    match spec.rejectKey with
    | some key => s!"r{key}"
    | none => ""
  s!"{spec.line}{kind}{key}"

/-- A world's bounds in the words `OutboxConfig.toString` uses. -/
def World.header (world : World) : String :=
  let b := world.bounds
  s!"entries={",".intercalate (b.entries.map Spec.text)} discards={b.discards} drops={b.drops} " ++
    s!"restarts={b.restarts} online={b.online}"

/-- States the file must contain, by name, so the worlds are known to reach the cases that matter. -/
def covers : List (String × (Bounds → State → Bool)) :=
  [ ("a newer entry superseded a waiting one", fun _ s =>
      s.slots.any fun slot => slot.status == some .discarded && !slot.callerDiscarded),
    ("a send in flight outlived a newer entry", fun _ s =>
      (indexed s.slots 0).any fun (entry, slot) =>
        slot.status == some .sending &&
          (indexed s.slots 0).any fun (other, newer) =>
            other > entry && newer.status == some .discarded),
    ("the caller discarded an entry", fun _ s => s.slots.any (·.callerDiscarded)),
    ("a drain holds an empty read beside a waiting row", fun b s =>
      (indexed s.lines 0).any fun (line, l) =>
        match l.drain with
        | .atHead _ none => (headOf b s line).isSome
        | _ => false),
    ("a drain holds a read of a row that was discarded since", fun _ s =>
      s.lines.any fun l =>
        match l.drain with
        | .atHead _ (some (entry, _)) => (s.slotOf entry).status == some .discarded
        | _ => false),
    ("a line keeps its superseding entry while offline with nothing waiting", fun _ s =>
      !s.online && !s.waiting && s.lines.any (·.map.isSome)),
    ("a call was rejected while the holder's insert waited", fun _ s =>
      s.slots.any (·.call == .rejected) && s.slots.any (·.call == .atInsert)),
    ("a call was rejected for a stored row", fun _ s =>
      s.slots.any (·.call == .rejected) && !s.slots.any (·.call.inFlight) && s.waiting),
    ("a call was accepted after the holder was sent", fun b s =>
      (indexed s.slots 0).any fun (entry, slot) =>
        slot.status == some .sent &&
          (indexed s.slots 0).any fun (other, later) =>
            other > entry && later.status.isSome &&
              (specOf b other).rejectKey.isSome &&
              (specOf b other).rejectKey == (specOf b entry).rejectKey),
    ("a send was cut off and started again", fun _ s => s.slots.any (·.attempts > 1)),
    ("an entry from the last owner waits beside a newer one", fun _ s =>
      s.owner > 0 &&
        (indexed s.slots 0).any fun (entry, slot) =>
          slot.status == some .queued && slot.owner < s.owner &&
            (indexed s.slots 0).any fun (other, newer) =>
              other > entry && newer.status == some .queued && newer.owner == s.owner),
    ("two lines have a send in flight", fun _ s =>
      (s.lines.filter fun l =>
        match l.drain with
        | .sending _ => true
        | _ => false).length > 1) ]

/--
The file that `OutboxLinesModelTest` replays, in the form `Search.lean` describes. Each event has
one outcome here, so every state is one the engine must reach.
-/
def linesFile : Except String String := do
  let mut lines : Array String := #[]
  let mut counts : List Nat := covers.map fun _ => 0
  let mut total := 0
  for world in worlds do
    let graph ← graphOf {} world.bounds
    let (worldLines, count, _) := worldLines world.name world.header graph observe
    lines := lines ++ worldLines
    total := total + count
    counts :=
      (counts.zip covers).map fun (soFar, (_, check)) => soFar + graph.count (check world.bounds)
  for (name, found) in (covers.map (·.1)).zip counts do
    if found == 0 then
      throw s!"no world reaches: {name}"
    lines := lines.push s!"cover || {name} || {found}"
  lines := lines.push s!"total || {total}"
  return "\n".intercalate lines.toList ++ "\n"

/-! ## Findings -/

/-- Checks the engine's design in one world: every state sound, none stuck, every rest right. -/
def worldFinding (world : World) : Finding :=
  match graphOf {} world.bounds with
  | .error reason => { ok := false, line := s!"outbox lines, {world.name}: {reason}" }
  | .ok graph =>
    let (_, count) := classify graph observe
    let wrong := graph.count fun s => !restful {} world.bounds s
    let rests := graph.count fun s => (enabled {} world.bounds s).isEmpty
    { ok := graph.sound && wrong == 0 && rests > 0
      line :=
        s!"outbox lines, {world.name}: {graph.states.size} states ({count} a test can tell " ++
          s!"apart), {rests} at rest, {if graph.sound then 0 else 1} unsound, " ++
          s!"{wrong} wrong at rest or stuck" }

/-- A broken design, the world that shows it, and the one fault it must have. -/
structure Variant where
  name : String
  design : Design
  bounds : Bounds
  fault : String
  /-- Whether a state has the fault. -/
  found : Bounds → State → Bool

def variants : List Variant :=
  [ { name := "a drain that forgets its line's entry whatever it is"
      design := { keepsNewerEntry := false }
      bounds := { entries := [keyed, superseding, superseding], drops := 1 }
      fault := "a superseded entry that still waits"
      found := fun b s => s.supersededStillWaits b },
    { name := "a reject key that only a stored row holds"
      design := { runnerHoldsRejectKey := false }
      bounds := { entries := [rejecting 0, rejecting 1] }
      fault := "two rows that hold one reject key"
      found := fun b s => s.twoHolders b },
    { name := "a drain that sends the row it read whatever happened to it since"
      design := { claimChecksStatus := false }
      bounds := { entries := [keyed, keyed], discards := 1 }
      fault := "an entry that is delivered and reverted"
      found := fun _ s => s.endsTwice } ]

/-- Checks that a broken design has its fault, and that the engine's design in the same world doesn't. -/
def variantFinding (variant : Variant) : Finding :=
  match graphOf variant.design variant.bounds, graphOf {} variant.bounds with
  | .ok broken, .ok kept =>
    let found := broken.states.any (variant.found variant.bounds)
    let clean := !kept.states.any (variant.found variant.bounds)
    { ok := found && clean
      line :=
        s!"outbox lines, {variant.name}: {if found then "has" else "lacks"} {variant.fault}" ++
          (if clean then "" else ", and so does the engine's design") }
  | _, _ => { ok := false, line := s!"outbox lines, {variant.name}: the search didn't end" }

def linesFindings : List Finding :=
  worlds.map worldFinding ++ variants.map variantFinding

end DataCore.OutboxLines
