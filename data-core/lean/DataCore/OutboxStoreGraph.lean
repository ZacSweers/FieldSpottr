-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Finding
import DataCore.OutboxStore
import DataCore.Search

/-!
# Every state of a bounded outbox whose owner restarts

`graphOf` follows every event from every state the model can reach, within some `Bounds`, with
`explore` from `Search.lean`.

* `storeFindings` checks the model's rules on every state, so the rules are known to agree with
  each other. It also checks that the engine's late settling breaks the rule it should.
  `lake exe check-models` prints them.
* `storeFile` prints the graphs for the Kotlin test `OutboxStoreModelTest`, which runs the same
  events on the real engine. After each event the engine must show what the model shows: the same
  `observe` text and the same events on offer.

These are compiled searches. Their result is the program's word about the worlds in `worlds`, and
it says nothing about larger ones.
-/

namespace DataCore.OutboxStore

/-- The events of a state, each with its one outcome, for `explore`. -/
def moves (d : Design) (b : Bounds) (s : State) : Except String (List (Move State)) :=
  .ok
    ((events b).filterMap fun event =>
      (fire d b s event).map fun next => (event.name, [next], next.sound))

/-- Every state a world can reach. -/
def graphOf (d : Design) (b : Bounds) : Except String (Graph State) :=
  explore (start b) State.sound (moves d b)

/-- A bounded world to check and print: its name and its bounds. -/
structure World where
  name : String
  bounds : Bounds

/-- The worlds the Kotlin test replays. Each is small enough to list every state. -/
def worlds : List World :=
  [ { name := "two entries with an insert and an apply that throw"
      bounds := { entries := 2, rejects := 1, lostInserts := 1, lostApplies := 1 } },
    { name := "two entries across two stops"
      bounds := { entries := 2, stops := 2 } },
    { name := "one entry whose stored backoff outlives a stop with a short tick"
      bounds := { entries := 1, tick := 4, fails := 2, stops := 2 } },
    { name := "two entries that fail for good with and without a handle"
      bounds := { entries := 2, maxAttempts := 2, fails := 2, rejects := 1, stops := 1 } },
    { name := "two entries with retries and a discard on a later owner"
      bounds := { entries := 2, rejects := 2, stops := 1, retries := 2, discards := 1 } },
    { name := "two entries with operations asked for by id on a later owner"
      bounds := { entries := 2, rejects := 1, lostInserts := 1, stops := 1, reattaches := 2 } },
    { name := "two entries with a commit that fails as a handle attaches"
      bounds := { entries := 2, lostCommits := 1, stops := 2 } } ]

/-- A world's bounds in the words `StoreConfig.toString` uses. The model has no lost wait. -/
def World.header (world : World) : String :=
  let b := world.bounds
  s!"entries={b.entries} maxAttempts={b.maxAttempts} delay={b.delay} tick={b.tick} " ++
    s!"fails={b.fails} rejects={b.rejects} lostInserts={b.lostInserts} " ++
    s!"lostApplies={b.lostApplies} lostWaits=0 lostCommits={b.lostCommits} stops={b.stops} " ++
    s!"retries={b.retries} discards={b.discards} reattaches={b.reattaches}"

/-- Whether some entry and its slot pass `check`. -/
def anyEntry (s : State) (check : Nat → Slot → Bool) : Bool :=
  (indexed s.slots 0).any fun (entry, slot) => check entry slot

/-- States the file must contain, by name, so the worlds are known to reach the cases that matter. -/
def covers : List (String × (Bounds → State → Bool)) :=
  [ ("an insert threw and its change was undone", fun _ s =>
      anyEntry s fun _ slot => slot.stage == .dropped && slot.reverted == 1),
    ("an apply threw and nothing was undone", fun _ s =>
      anyEntry s fun _ slot => slot.stage == .dropped && slot.unapplied && slot.reverted == 0),
    ("an entry waits in the store while no owner runs", fun _ s =>
      s.owner == .off && anyEntry s fun _ slot => slot.stage == .queued && !slot.cutOff),
    ("a stop cut a send off", fun _ s => anyEntry s fun _ slot => slot.cutOff),
    ("an entry that a stop cut off is with the server again", fun _ s =>
      anyEntry s fun _ slot => slot.stage == .sending && !slot.attemptsKnown),
    ("an entry sends with no handle attached", fun _ s =>
      s.owner == .on && anyEntry s fun _ slot => slot.stage == .sending),
    ("a stored backoff runs while no owner does", fun _ s =>
      s.owner == .off && anyEntry s fun entry _ => s.waits entry),
    ("a stored deadline passed while no owner ran", fun _ s =>
      s.owner == .off && anyEntry s fun entry slot =>
        slot.stage == .queued && slot.wait.isSome && !s.waits entry),
    ("an entry was sent with no handle attached and waits for one", fun _ s =>
      s.owner != .attached && anyEntry s fun _ slot => slot.commit == .owed),
    ("an entry failed for good with no handle attached and its revert waits", fun _ s =>
      anyEntry s fun _ slot => slot.revertOwed),
    ("a later owner's handle committed an entry of an earlier owner", fun _ s =>
      s.owner == .attached && anyEntry s fun _ slot =>
        slot.commit == .done && slot.handles.head? == some .cancelled),
    ("a commit failed as a handle attached", fun _ s =>
      s.owner == .attached && anyEntry s fun _ slot => slot.commit == .held),
    ("time passed after a commit failed", fun _ s =>
      anyEntry s fun _ slot => slot.commit == .unknown),
    ("a retried entry failed again and was reverted again", fun _ s =>
      anyEntry s fun _ slot => slot.stage == .failed && slot.reverted == 2),
    ("operation(id) follows an entry that isn't sent yet", fun _ s =>
      anyEntry s fun _ slot =>
        slot.stage.pending && slot.handles == [.cancelled, .succeeded, .pending] &&
          slot.applied == 1),
    ("operation(id) for an id that was never stored is cancelled", fun _ s =>
      anyEntry s fun _ slot => slot.stage == .dropped && slot.handles.getLast? == some .cancelled),
    ("operation(id) has no known outcome for a sent or discarded entry", fun _ s =>
      anyEntry s fun _ slot => slot.handles.contains .unknown),
    ("a later owner took a new entry", fun _ s =>
      s.owners > 1 && anyEntry s fun _ slot =>
        slot.stage.pending && slot.handles.head? == some .pending) ]

/--
Steps the file must contain, by name: the state before, the event, and the state after. A case that
is about what happened, like a stop in the instant a commit failed, is named here and not in
`covers`, since a state alone can have another history.
-/
def stepCovers : List (String × (Bounds → State → Event → State → Bool)) :=
  [ ("a new owner starts partway through a stored backoff", fun b s event _ =>
      event == .start && anyEntry s fun entry slot =>
        s.waits entry &&
          match slot.wait with
          | some time => decide (time < s.now + b.delay)
          | none => false),
    ("a handle attaches after an entry failed without one and runs its revert", fun _ s event next =>
      event == .attach && anyEntry s fun entry slot =>
        slot.revertOwed && (next.slotOf entry).reverted == slot.reverted + 1),
    ("a handle attaches with two reverts owed", fun _ s event _ =>
      event == .attach && (s.slots.filter (·.revertOwed)).length > 1),
    ("a handle attaches with a revert and a commit owed", fun _ s event _ =>
      event == .attach && s.slots.any (·.revertOwed) && s.slots.any (·.commit == .owed)),
    ("an entry was sent while a commit before it waited", fun _ s event next =>
      match event with
      | .accept entry =>
        s.owner == .attached &&
          (s.slots.any fun slot => slot.commit == .held || slot.commit == .unknown) &&
          ((next.slotOf entry).commit == .held || (next.slotOf entry).commit == .unknown)
      | _ => false),
    ("an owner stopped in the instant a commit failed", fun _ s event _ =>
      event == .stop && s.slots.any (·.commit == .held)),
    ("a failed entry was retried under a later owner", fun _ s event _ =>
      match event with
      | .retry _ => decide (s.owners > 1)
      | _ => false),
    ("a waiting entry was discarded under a later owner", fun _ s event _ =>
      match event with
      | .discard entry => decide (s.owners > 1) && (s.slotOf entry).stage == .queued
      | _ => false) ]

/-- How many steps of a world's graph pass `check`. -/
def stepCount (b : Bounds) (graph : Graph State) (check : State → Event → State → Bool) : Nat :=
  graph.states.foldl
    (fun total s =>
      total +
        ((events b).filter fun event =>
          match fire {} b s event with
          | some next => check s event next
          | none => false).length)
    0

/--
The file that `OutboxStoreModelTest` replays, in the form `Search.lean` describes. Each event has
one outcome here, so every state is one the engine must reach.
-/
def storeFile : Except String String := do
  let mut lines : Array String := #[]
  let mut counts : List Nat := covers.map fun _ => 0
  let mut stepCounts : List Nat := stepCovers.map fun _ => 0
  let mut total := 0
  for world in worlds do
    let graph ← graphOf {} world.bounds
    let (worldLines, count, _) := worldLines world.name world.header graph observe
    lines := lines ++ worldLines
    total := total + count
    counts :=
      (counts.zip covers).map fun (soFar, (_, check)) => soFar + graph.count (check world.bounds)
    stepCounts :=
      (stepCounts.zip stepCovers).map fun (soFar, (_, check)) =>
        soFar + stepCount world.bounds graph (check world.bounds)
  for (name, found) in (covers.map (·.1)).zip counts ++ (stepCovers.map (·.1)).zip stepCounts do
    if found == 0 then
      throw s!"no world reaches: {name}"
    lines := lines.push s!"cover || {name} || {found}"
  lines := lines.push s!"total || {total}"
  return "\n".intercalate lines.toList ++ "\n"

/-! ## Findings -/

/-- Checks the rules in one world: every state sound, none stuck, every rest right. -/
def worldFinding (world : World) : Finding :=
  match graphOf {} world.bounds with
  | .error reason => { ok := false, line := s!"outbox store, {world.name}: {reason}" }
  | .ok graph =>
    let (_, count) := classify graph observe
    let wrong := graph.count fun s => !restful {} world.bounds s
    let rests := graph.count fun s => (enabled {} world.bounds s).isEmpty
    { ok := graph.sound && wrong == 0 && rests > 0
      line :=
        s!"outbox store, {world.name}: {graph.states.size} states ({count} a test can tell " ++
          s!"apart), {rests} at rest, {if graph.sound then 0 else 1} unsound, " ++
          s!"{wrong} wrong at rest or stuck" }

/--
The worlds with the step that `Bounds.attachesMidSend` describes. The Kotlin test doesn't replay
them, and the rules must still agree with each other there.
-/
def openWorlds : List World :=
  [ { name := "two entries with a handle that attaches during a send"
      bounds :=
        { entries := 2, rejects := 1, lostCommits := 1, stops := 2, attachesMidSend := true } } ]

/-- A behavior the rules exclude, the world that shows it, and the one fault it must have. -/
structure Variant where
  name : String
  design : Design
  bounds : Bounds
  fault : String
  /-- Whether a state has the fault. -/
  found : State → Bool

def variants : List Variant :=
  [ { name := "a handle that attaches during a send and settles when the send ends"
      design := { settlesAtAttach := false }
      bounds := { entries := 2, rejects := 1, stops := 2, attachesMidSend := true }
      fault := "an entry that waits for a handle while one is attached"
      found := State.owesWhileAttached } ]

/-- Checks that an excluded behavior has its fault, and that the rules in the same world don't. -/
def variantFinding (variant : Variant) : Finding :=
  match graphOf variant.design variant.bounds, graphOf {} variant.bounds with
  | .ok broken, .ok kept =>
    let found := broken.states.any variant.found
    let clean := !kept.states.any variant.found
    { ok := found && clean
      line :=
        s!"outbox store, {variant.name}: {if found then "has" else "lacks"} {variant.fault}" ++
          (if clean then "" else ", and so do the rules") }
  | _, _ => { ok := false, line := s!"outbox store, {variant.name}: the search didn't end" }

def storeFindings : List Finding :=
  (worlds ++ openWorlds).map worldFinding ++ variants.map variantFinding

end DataCore.OutboxStore
