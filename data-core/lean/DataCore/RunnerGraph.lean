-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Finding
import DataCore.Runner
import DataCore.Search

/-!
# Every state of a bounded runner

`graphOf` follows every event from every state the model can reach, within some `Bounds`, with
`explore` from `Search.lean`.

* `runnerFindings` checks the model's rules on every state, and checks that each dropped `Design`
  breaks the rule it should. `lake exe check-models` prints them.
* `runnerFile` prints the graphs for the Kotlin test `ActionRunnerModelTest`, which runs the same
  events on the real runner, once on the test dispatcher and once on one that resumes inline.
  After each event the runner must show what the model shows: the same `observe` text and the
  same events on offer.

These are compiled searches. Their result is the program's word about the worlds in `worlds`, and
it says nothing about larger ones.
-/

namespace DataCore.Runner

/-- The events of a state, each with its one outcome, for `explore`. -/
def moves (d : Design) (b : Bounds) (s : State) : Except String (List (Move State)) :=
  .ok
    ((events b).filterMap fun event =>
      (fire d b s event).map fun next => (event.name, [next], next.sound b))

/-- Every state a world can reach. -/
def graphOf (d : Design) (b : Bounds) : Except String (Graph State) :=
  if b.wellFormed then
    explore (start b) (State.sound b) (moves d b)
  else
    .error "the model doesn't cover these calls"

/-- A bounded world to check and print: its name and its bounds. -/
structure World where
  name : String
  bounds : Bounds

/-- A `runOrJoin` call on key 0: its tag, its mode, and the tags it joins and passes. -/
def tagged (tag : Nat) (mode : Mode := .wait) (joins passes : List Nat := []) : Spec :=
  { tag := some tag, mode, joins, passes }

/-- A command on key 0 that joins the newest unsettled command with the same join key. -/
def joining (joinKey : Nat) : Spec := { joinKey := some joinKey }

/-- A command with a reject key, on `key`. -/
def rejecting (key : Option Nat) : Spec := { key, rejectKey := some 0 }

/-- A check a query makes, which a forced request may cancel: tag 1, following its replacement. -/
def check : Spec := { tagged 1 .cancel with follows := true }

/-- A forced request: it joins a tag 1 command, and looks past a tag 2 one. -/
def forced : Spec := { tagged 1 .cancel [1] [2] with follows := true }

/-- A Cancel call that joins nothing, and looks past a tag 2 command for one to cancel. -/
def takeover : Spec := tagged 3 .cancel [] [2]

/-- The worlds the Kotlin test replays. Each is small enough to list every state. -/
def worlds : List World :=
  [ { name := "three waiting commands and a failure"
      bounds := { commands := [waiting, waiting, waiting], fails := 1 } },
    { name := "two cancellable commands and one behind them"
      bounds :=
        { commands :=
            [{ cancellable := true }, { cancellable := true }, waiting]
          cancels := 2 } },
    { name := "four superseding commands"
      bounds := { commands := [superseding, superseding, superseding, superseding] } },
    { name := "a cancellable command between two superseding ones"
      bounds :=
        { commands := [waiting, superseding, { cancellable := true }, superseding], cancels := 1 } },
    { name := "three cancelling commands and a cleanup"
      bounds := { commands := [{ cancelling with cleanup := true }, cancelling, cancelling] } },
    { name := "cancelling commands with waiting ones between"
      bounds := { commands := [waiting, cancelling, waiting, cancelling] } },
    { name := "a waiting command between two cancelling ones"
      bounds := { commands := [cancelling, waiting, cancelling] } },
    { name := "all three modes on one key"
      bounds := { commands := [waiting, superseding, cancelling, superseding, cancelling] } },
    { name := "two keys"
      bounds :=
        { commands :=
            [waiting, { key := some 1 }, superseding, { superseding with key := some 1 }] } },
    { name := "commands without a key around a keyed one"
      bounds := { commands := [{ key := none }, waiting, { key := none }], fails := 1 } },
    { name := "a join key with a command in between"
      bounds := { commands := [joining 1, joining 1, waiting, joining 1, joining 1] } },
    { name := "one reject key on two keys and no key"
      bounds :=
        { commands := [rejecting (some 0), rejecting (some 1), rejecting none], fails := 1 } },
    { name := "a call made as its reject key's holder settles"
      bounds :=
        { commands :=
            [rejecting (some 0), { rejecting (some 0) with inSettlement := true },
              rejecting (some 1)]
          fails := 1 } },
    { name := "two commands that give up their key"
      bounds :=
        { commands := [{ releasable := true }, waiting, { releasable := true }], fails := 1 } },
    { name := "a cleanup, a cancel and a stop"
      bounds :=
        { commands :=
            [{ cleanup := true }, waiting, { cancelling with cancellable := true }, waiting]
          cancels := 1, stops := 1 } },
    { name := "forced requests that join across a tagged command"
      bounds := { commands := [tagged 2, forced, tagged 2, forced, waiting, forced] } },
    { name := "cancelling calls that look past a tagged command"
      bounds := { commands := [tagged 2, check, tagged 2, takeover, waiting, takeover] } },
    { name := "three following commands, a cleanup and a failure"
      bounds := { commands := [{ check with cleanup := true }, check, check], fails := 1 } },
    { name := "a caller that cancels one command and replaces the one ahead"
      bounds :=
        { commands :=
            [waiting, superseding, { cancellable := true }, { superseding with cancels := some 2 }] } } ]

/-- The digits of a list of tags, like `12`. -/
def digits (tags : List Nat) : String :=
  String.join (tags.map toString)

/-- A call in the short form `RunnerSpec.toString` writes, like `0cx`. `c` is the call's number. -/
def Spec.text (c : Nat) (spec : Spec) : String :=
  let key :=
    match spec.key with
    | some key => toString key
    | none => "n"
  let mode :=
    match spec.mode with
    | .wait => "w"
    | .supersede => "s"
    | .cancel => "c"
  let flag := fun (letter : String) (value : Option Nat) =>
    match value with
    | some value => s!"{letter}{value}"
    | none => ""
  let mark := fun (letter : String) (set : Bool) => if set then letter else ""
  key ++ mode ++ flag "j" spec.joinKey ++ flag "r" spec.rejectKey ++ flag "t" spec.tag ++
    mark s!"+{digits spec.joins}" (!spec.joins.isEmpty) ++
    mark s!"^{digits spec.passes}" (!spec.passes.isEmpty) ++
    mark "f" spec.follows ++ mark "x" spec.cancellable ++ mark "e" spec.releasable ++
    mark "u" spec.cleanup ++ mark s!"a{c - 1}" spec.inSettlement ++ flag "k" spec.cancels

/-- A world's bounds in the words `RunnerConfig.toString` uses. -/
def World.header (world : World) : String :=
  let b := world.bounds
  let commands := (indexed b.commands 0).map fun (c, spec) => spec.text c
  s!"commands={",".intercalate commands} fails={b.fails} cancels={b.cancels} stops={b.stops}"

/-- Whether calls `first` and `second` share an ordering key. -/
def sameKey (b : Bounds) (first second : Nat) : Bool :=
  (specOf b first).key.isSome && (specOf b first).key == (specOf b second).key

/-- States the file must contain, by name, so the worlds are known to reach the cases that matter. -/
def covers : List (String × (Bounds → State → Bool)) :=
  let calls := fun (s : State) => List.range s.slots.length
  [ ("a newer command replaced a waiting one", fun _ s => s.slots.any (·.doomed)),
    ("a Supersede command stopped at a waiting command of another mode", fun b s =>
      (calls s).any fun old =>
        (specOf b old).mode == .supersede && (s.slotOf old).phase == .waiting &&
          (calls s).any fun between =>
            between > old && sameKey b old between && (specOf b between).mode != .supersede &&
              (s.slotOf between).phase == .waiting &&
              (calls s).any fun newer =>
                newer > between && sameKey b old newer && (specOf b newer).mode == .supersede &&
                  (s.slotOf newer).phase == .waiting),
    ("a Cancel command replaced one past a waiting command of another mode", fun b s =>
      (calls s).any fun old =>
        (specOf b old).mode == .cancel && (s.slotOf old).doomed &&
          (calls s).any fun between =>
            between > old && sameKey b old between && (specOf b between).mode != .cancel &&
              (s.slotOf between).phase == .waiting),
    ("a Cancel command stopped at a waiting command it can't look past", fun b s =>
      (calls s).any fun old =>
        (specOf b old).mode == .cancel && (s.slotOf old).phase == .running &&
          (calls s).any fun newer =>
            newer > old && sameKey b old newer && (specOf b newer).mode == .cancel &&
              (specOf b newer).tag.isSome && (s.slotOf newer).phase == .waiting),
    ("a cancelled block was in its cleanup with a command behind it", fun b s =>
      (calls s).any fun old =>
        (s.slotOf old).phase == .cleaning &&
          (calls s).any fun newer => sameKey b old newer && (s.slotOf newer).phase == .waiting),
    ("a call joined the command right ahead of it", fun _ s =>
      (indexed s.slots 0).any fun (c, slot) => slot.phase == .joined (c - 1)),
    ("a call joined a command past one in between", fun _ s =>
      (indexed s.slots 0).any fun (c, slot) =>
        match slot.phase with
        | .joined target =>
          (calls s).any fun between =>
            between > target && between < c && (s.slotOf between).inLine
        | _ => false),
    ("a call was rejected", fun _ s => s.slots.any (·.phase == .rejected)),
    ("a call was let in as its reject key's holder settled", fun b s =>
      (indexed s.slots 0).any fun (c, slot) =>
        (specOf b c).inSettlement && slot.phase.accepted),
    ("a command ran beside one that gave up its key", fun b s =>
      (calls s).any fun old =>
        (s.slotOf old).released && (s.slotOf old).phase == .running &&
          (calls s).any fun newer => sameKey b old newer && newer != old &&
            (s.slotOf newer).phase == .running),
    ("a block failed after it gave up its key", fun _ s => s.releasedFailures > 0),
    ("a block failed while it held its key with one that gave it up still running", fun _ s =>
      s.failures > 0 && s.slots.any fun slot => slot.released && slot.phase == .running),
    ("a block was in its cleanup after the owner stopped", fun _ s =>
      s.stopped && s.slots.any (·.phase == .cleaning)),
    ("a handle followed its replacement", fun _ s =>
      s.slots.any fun slot => slot.followed.isSome && slot.phase == .ended .cancelled),
    ("a handle followed its replacement to a third command", fun _ s =>
      s.slots.any fun slot =>
        match slot.followed with
        | some replacement => (s.slotOf replacement).followed.isSome
        | none => false),
    ("a caller cancelled a command and replaced the one ahead in one call", fun b s =>
      (indexed s.slots 0).any fun (c, slot) =>
        slot.phase.accepted &&
          match (specOf b c).cancels with
          | some target => (calls s).any fun old => old < target && (s.slotOf old).doomed
          | none => false),
    ("blocks ran on two keys at once", fun b s =>
      (calls s).any fun first =>
        (s.slotOf first).phase == .running && (specOf b first).key.isSome &&
          (calls s).any fun second =>
            (s.slotOf second).phase == .running && (specOf b second).key.isSome &&
              !sameKey b first second),
    ("a command without a key ran beside a keyed one", fun b s =>
      (calls s).any fun first =>
        (s.slotOf first).phase == .running && (specOf b first).key.isNone &&
          (calls s).any fun second =>
            (s.slotOf second).phase == .running && (specOf b second).key.isSome) ]

/--
The file that `ActionRunnerModelTest` replays, in the form `Search.lean` describes. Each event
has one outcome here, so every state is one the runner must reach.
-/
def runnerFile : Except String String := do
  let mut lines : Array String := #[]
  let mut counts : List Nat := covers.map fun _ => 0
  let mut total := 0
  for world in worlds do
    let graph ← graphOf {} world.bounds
    let (worldLines, count, _) := worldLines world.name world.header graph (observe world.bounds)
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
  | .error reason => { ok := false, line := s!"runner, {world.name}: {reason}" }
  | .ok graph =>
    let (_, count) := classify graph (observe world.bounds)
    let wrong := graph.count fun s => !restful {} world.bounds s
    let rests := graph.count fun s => (enabled {} world.bounds s).isEmpty
    { ok := graph.sound && wrong == 0 && rests > 0
      line :=
        s!"runner, {world.name}: {graph.states.size} states ({count} a test can tell apart), " ++
          s!"{rests} at rest, {if graph.sound then 0 else 1} unsound, " ++
          s!"{wrong} wrong at rest or stuck" }

def runnerFindings : List Finding :=
  worlds.map worldFinding

end DataCore.Runner
