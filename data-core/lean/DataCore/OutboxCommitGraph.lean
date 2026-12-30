-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Finding
import DataCore.OutboxCommit
import DataCore.Search

/-!
# Every state of a bounded optimistic store whose commits can fail

`graphOf` follows every event from every state the model can reach, within some `Bounds`, with
`explore` from `Search.lean`.

* `commitFindings` checks the model's rules on every state, so the rules are known to agree with
  each other. `lake exe check-models` prints them.
* `commitFile` prints the graphs for the Kotlin test `OutboxCommitModelTest`, which runs the same
  events on the real engine. After each event the engine must show what the model shows: the same
  `observe` text and the same events on offer.

These are compiled searches. Their result is the program's word about the worlds in `worlds`, and
it says nothing about larger ones.
-/

namespace DataCore.OutboxCommit

/-- The events of a state, each with its one outcome, for `explore`. -/
def moves (b : Bounds) (s : State) : Except String (List (Move State)) :=
  .ok
    ((events b).filterMap fun event =>
      (fire b s event).map fun next => (event.name, [next], next.sound))

/-- Every state a world can reach. -/
def graphOf (b : Bounds) : Except String (Graph State) :=
  explore (start b) State.sound (moves b)

/-- A bounded world to check and print: its name and its bounds. -/
structure World where
  name : String
  bounds : Bounds

/-- The worlds the Kotlin test replays. Each is small enough to list every state. -/
def worlds : List World :=
  [ { name := "two changes with a commit that fails after its send"
      bounds := { entries := 2, lostCommits := 1 } },
    { name := "three changes with a rejection beside a commit that fails"
      bounds := { entries := 3, rejects := 1, lostCommits := 1 } },
    { name := "two changes with a retry of one whose commit failed"
      bounds := { entries := 2, lostCommits := 1, retries := 1 } },
    { name := "two changes across two stops with a commit that fails"
      bounds := { entries := 2, lostCommits := 1, stops := 2 } } ]

/-- A world's bounds in the words `CommitConfig.toString` uses. -/
def World.header (world : World) : String :=
  let b := world.bounds
  s!"entries={b.entries} tick={b.tick} rejects={b.rejects} lostCommits={b.lostCommits} " ++
    s!"stops={b.stops} retries={b.retries}"

/-- States the file must contain, by name, so the worlds are known to reach the cases that matter. -/
def covers : List (String × (State → Bool)) :=
  [ ("a commit failed and its change still shows", fun s =>
      s.owner == .attached && s.slots.any (·.commit == .held)),
    ("a change was sent in the instant a commit before it failed", fun s =>
      (s.slots.filter (·.commit == .held)).length > 1),
    ("time passed after a commit failed", fun s =>
      s.now > 0 && s.slots.any (·.commit == .unknown)),
    ("a change was sent while a commit before it had failed", fun s =>
      (s.slots.filter (·.commit == .unknown)).length > 1),
    ("a rejected change stopped showing", fun s =>
      s.owner == .attached && s.slots.any (·.stage == .failed)),
    ("a change whose commit failed was retried", fun s =>
      s.slots.any fun slot => slot.handles.length == 3),
    ("a stop cut a send off", fun s =>
      s.owner == .off && s.slots.any fun slot => slot.stage == .queued && slot.requests > 0),
    ("the server took a change with no store attached", fun s =>
      s.owner != .attached && s.slots.any (·.commit == .owed)),
    ("a store committed a change that an earlier owner made", fun s => s.stale),
    ("the server took an earlier owner's change with a later owner's store attached", fun s =>
      s.owner == .attached && s.slots.any fun slot =>
        slot.commit == .done && slot.requests > 1 && decide (slot.maker < slot.since)),
    ("a new owner's store shows a change that still has to be sent", fun s =>
      s.owner == .attached && s.slots.any fun slot =>
        slot.stage.pending && slot.handles.head? == some .cancelled),
    ("a new owner's commit failed to write the base", fun s =>
      s.owner == .attached && s.slots.any fun slot =>
        slot.commit == .held && decide (slot.maker < slot.since)),
    ("an owner stopped in the instant a commit failed", fun s =>
      s.owner == .off && s.lostCommits > 0 && s.slots.any (·.commit == .owed)),
    ("an owner stopped with a failed commit that may have run again", fun s =>
      s.owner == .off && s.slots.any (·.commit == .unknown)) ]

/--
The file that `OutboxCommitModelTest` replays, in the form `Search.lean` describes. Each event has
one outcome here, so every state is one the engine must reach.
-/
def commitFile : Except String String := do
  let mut lines : Array String := #[]
  let mut counts : List Nat := covers.map fun _ => 0
  let mut total := 0
  for world in worlds do
    let graph ← graphOf world.bounds
    let (worldLines, count, _) := worldLines world.name world.header graph observe
    lines := lines ++ worldLines
    total := total + count
    counts := (counts.zip covers).map fun (soFar, (_, check)) => soFar + graph.count check
  for (name, found) in (covers.map (·.1)).zip counts do
    if found == 0 then
      throw s!"no world reaches: {name}"
    lines := lines.push s!"cover || {name} || {found}"
  lines := lines.push s!"total || {total}"
  return "\n".intercalate lines.toList ++ "\n"

/-! ## Findings -/

/-- Checks the rules in one world: every state sound, none stuck, every rest right. -/
def worldFinding (world : World) : Finding :=
  match graphOf world.bounds with
  | .error reason => { ok := false, line := s!"outbox commit, {world.name}: {reason}" }
  | .ok graph =>
    let (_, count) := classify graph observe
    let wrong := graph.count fun s => !restful world.bounds s
    let rests := graph.count fun s => (enabled world.bounds s).isEmpty
    { ok := graph.sound && wrong == 0 && rests > 0
      line :=
        s!"outbox commit, {world.name}: {graph.states.size} states ({count} a test can tell " ++
          s!"apart), {rests} at rest, {if graph.sound then 0 else 1} unsound, " ++
          s!"{wrong} wrong at rest or stuck" }

/--
The worlds with the step that `Bounds.attachesMidSend` describes. The Kotlin test doesn't replay
them, and the rules must still agree with each other there.
-/
def openWorlds : List World :=
  [ { name := "two changes with a store that attaches during a send"
      bounds := { entries := 2, lostCommits := 1, stops := 2, attachesMidSend := true } } ]

def commitFindings : List Finding :=
  (worlds ++ openWorlds).map worldFinding

end DataCore.OutboxCommit
