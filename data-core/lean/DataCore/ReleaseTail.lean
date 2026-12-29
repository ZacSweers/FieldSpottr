-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Finding
import DataCore.Lists
import DataCore.Search

/-!
# The runner's map of newest commands, one read and one write at a time

`RealActionRunner.kt` keeps a map from each key to the newest command on it. When a command gives
up its key, it calls `releaseTail`: while the key's newest command has given the key up, the call
swaps it for the nearest command behind it that hasn't, or removes the key. Commands give up their
keys on any thread, so several of these calls and a `submit` can run at once. They share one
compare-and-set on the map.

`Runner.lean` can't show that, since its states are the points where every coroutine is parked.
This model takes each read and each compare-and-set of the loop as its own step, for one key, and
`releaseTailFindings` tries every order of them.

It asks one question the race tests left open. After a write that lands, `releaseTail` reads the
key again, in case the command it chose gave up the key in the meantime. A runner without that
second read passes every test. `Design.rereadsAfterWrite` is that runner. In the worlds searched
here no order of steps tells it from the engine's, because a call whose compare-and-set fails
reads again. `releaseTailFindings` has the details.

These are compiled searches of small worlds. Their result says nothing about larger ones.

The map holds every key, so a write for another key also makes a compare-and-set fail. The model
has one such write, as a step of its own that changes nothing else. Reject keys are left out, and
their writes do the same. The submitted command never gives up its key here. A command's link to the one ahead
of it is read in one step with whether it gave up the key, since a command's link no longer
changes once it has. In the engine a waiting command's link also moves past commands that gave up
the key. The model keeps the first link, since a walk passes those commands either way.
-/

namespace DataCore.ReleaseTail

/-- The choices of `releaseTail`. The defaults are the engine's. -/
structure Design where
  /--
  After a write that puts another command in the map, the call reads the key again. When false it
  returns after any write that lands.
  -/
  rereadsAfterWrite : Bool := true
  /-- After a compare-and-set that failed, the call reads the key again. -/
  retriesLostRace : Bool := true
  /--
  The call looks for the nearest command that still holds the key. When false it removes the key
  as soon as the newest command gave it up, which is the bug of PR 629.
  -/
  walksToHolder : Bool := true

/-- How much a world may do. -/
structure Bounds where
  /--
  How many commands wait behind command 0 at the start. Command 0 runs. Each can give up its key
  once.
  -/
  waiting : Nat := 1
  /-- Whether one more command is submitted while the others give up their keys. -/
  submits : Bool := true
  /-- How many writes for another key land in the map meanwhile. -/
  otherWrites : Nat := 1

/-- Where a call of `releaseTail` is. It keeps what it read, as the engine's local variables do. -/
inductive Call where
  /-- Its command hasn't given up the key, or the call hasn't begun. -/
  | notRun
  /-- About to read the map. -/
  | atLoad
  /-- It read the map, at `version` with `tail` as the key's newest, and checks that command next. -/
  | atCheck (tail : Option Nat) (version : Nat)
  /-- It walks back from the newest command. `cursor` is the command it looks at next. -/
  | atWalk (cursor : Option Nat) (version : Nat)
  /-- About to write `next` as the key's newest, or to remove the key for `none`. -/
  | atWrite (next : Option Nat) (version : Nat)
  | done
  deriving DecidableEq, Repr, Hashable

/-- Where the `submit` of the new command is. -/
inductive Submit where
  | notCalled
  | atLoad
  /-- It read the map and links the new command behind `tail` next. -/
  | atLink (tail : Option Nat) (version : Nat)
  | atWrite (version : Nat)
  | done
  deriving DecidableEq, Repr, Hashable

/-- One command on the key. -/
structure Command where
  /-- Whether the map has ever held it, so other calls can reach it. -/
  published : Bool := true
  started : Bool := false
  /-- Whether it has given up the key. -/
  released : Bool := false
  /-- The command ahead of it. A command that starts clears its link. -/
  link : Option Nat := none
  /-- Its own call of `releaseTail`. -/
  call : Call := .notRun
  deriving DecidableEq, Repr, Hashable, Inhabited

structure State where
  commands : List Command
  /-- The key's newest command in the map, or `none` when the map doesn't hold the key. -/
  tail : Option Nat
  /-- How many writes the map has taken. A compare-and-set lands when this hasn't moved. -/
  version : Nat := 0
  submit : Submit := .notCalled
  /-- How many writes for another key have landed. -/
  otherWrites : Nat := 0
  deriving DecidableEq, Repr, Hashable, Inhabited

/-- Command 0 runs, the others wait in a line behind it, and the last one isn't submitted yet. -/
def start (b : Bounds) : State :=
  let waiting := (List.range b.waiting).map fun index => ({ link := some index } : Command)
  { commands := [{ started := true }] ++ waiting ++ [{ published := false }]
    tail := some b.waiting }

def State.commandOf (s : State) (c : Nat) : Command :=
  s.commands.getD c {}

def State.setCommand (s : State) (c : Nat) (f : Command → Command) : State :=
  { s with commands := update f c s.commands }

/-- The number of the command that `submit` adds. -/
def State.newest (s : State) : Nat :=
  s.commands.length - 1

/-- What can happen. Each is one read or one write of the engine, or a command's own progress. -/
inductive Event where
  /-- A waiting command's turn comes, once every command ahead gave up the key. -/
  | start (c : Nat)
  /-- A running command gives up the key. -/
  | finish (c : Nat)
  /-- A waiting command is cancelled, and gives up the key without starting. -/
  | cancel (c : Nat)
  /-- The next step of the `releaseTail` call that command `c` made as it gave up the key. -/
  | call (c : Nat)
  /-- The next step of the new command's `submit`. -/
  | submit
  /-- A write for another key lands. It moves the map on and leaves this key as it was. -/
  | other
  deriving DecidableEq, Repr, Hashable

def Event.name : Event → String
  | .start c => s!"start{c}"
  | .finish c => s!"finish{c}"
  | .cancel c => s!"cancel{c}"
  | .call c => s!"call{c}"
  | .submit => "submit"
  | .other => "other"

def events (b : Bounds) : List Event :=
  ((List.range (b.waiting + 1)).map fun c => [.start c, .finish c, .cancel c, .call c]).flatten ++
    [.submit, .other]

/-- One step of a `releaseTail` call. -/
def callStep (d : Design) (s : State) (c : Nat) : Option State :=
  let command := s.commandOf c
  let goTo := fun (call : Call) (s : State) => s.setCommand c fun command => { command with call }
  match command.call with
  | .notRun => if command.released then some (goTo .atLoad s) else none
  | .atLoad => some (goTo (.atCheck s.tail s.version) s)
  | .atCheck tail version =>
    match tail with
    | none => some (goTo .done s)
    | some newest =>
      if !(s.commandOf newest).released then
        some (goTo .done s)
      else if d.walksToHolder then
        some (goTo (.atWalk (s.commandOf newest).link version) s)
      else
        some (goTo (.atWrite none version) s)
  | .atWalk cursor version =>
    match cursor with
    | none => some (goTo (.atWrite none version) s)
    | some ahead =>
      if (s.commandOf ahead).released then
        some (goTo (.atWalk (s.commandOf ahead).link version) s)
      else
        some (goTo (.atWrite (some ahead) version) s)
  | .atWrite next version =>
    if version == s.version then
      -- A removed key has no command left to check
      let after := if next.isNone || !d.rereadsAfterWrite then Call.done else Call.atLoad
      some (goTo after { s with tail := next, version := s.version + 1 })
    else
      some (goTo (if d.retriesLostRace then .atLoad else .done) s)
  | .done => none

/-- One step of the new command's `submit`: read the map, link behind its newest, then write. -/
def submitStep (b : Bounds) (s : State) : Option State :=
  match s.submit with
  | .notCalled => if b.submits then some { s with submit := .atLoad } else none
  | .atLoad => some { s with submit := .atLink s.tail s.version }
  | .atLink tail version =>
    some ({ s with submit := .atWrite version }.setCommand s.newest fun command =>
      { command with link := tail })
  | .atWrite version =>
    if version == s.version then
      some
        ({ s with tail := some s.newest, version := s.version + 1, submit := .done }.setCommand
          s.newest fun command => { command with published := true })
    else
      some { s with submit := .atLoad }
  | .done => none

/-- The state after `event`, or `none` when the event can't happen now. -/
def fire (d : Design) (b : Bounds) (s : State) : Event → Option State
  | .start c =>
    let command := s.commandOf c
    if c ≤ b.waiting && !command.started && !command.released &&
        (List.range c).all (fun ahead => (s.commandOf ahead).released) then
      some (s.setCommand c fun command => { command with started := true, link := none })
    else
      none
  | .finish c =>
    let command := s.commandOf c
    if c ≤ b.waiting && command.started && !command.released then
      some (s.setCommand c fun command => { command with released := true })
    else
      none
  | .cancel c =>
    let command := s.commandOf c
    if c ≤ b.waiting && !command.started && !command.released then
      some (s.setCommand c fun command => { command with released := true })
    else
      none
  | .call c => if c ≤ b.waiting then callStep d s c else none
  | .submit => submitStep b s
  | .other =>
    if s.otherWrites < b.otherWrites then
      some { s with version := s.version + 1, otherWrites := s.otherWrites + 1 }
    else
      none

/-! ## What must hold -/

/-- Whether the map lost the key while a command it once held hasn't given the key up. -/
def State.freeWhileHeld (s : State) : Bool :=
  s.tail.isNone && s.commands.any fun command => command.published && !command.released

/-- Whether no call is in the middle of its loop, so the map is what the calls left behind. -/
def State.quiet (s : State) : Bool :=
  (s.submit == .notCalled || s.submit == .done) &&
    s.commands.all fun command =>
      match command.call with
      | .notRun => !command.released
      | .done => true
      | _ => false

/-- The newest command that still holds the key, which the map must name once the calls are done. -/
def State.newestHolder (s : State) : Option Nat :=
  ((indexed s.commands 0).filter fun (_, command) =>
    command.published && !command.released).getLast?.map (·.1)

/-- Whether the calls are done and left the wrong command, or a stale one, in the map. -/
def State.wrongAtRest (s : State) : Bool :=
  s.quiet && s.tail != s.newestHolder

/-! ## Findings -/

def moves (d : Design) (b : Bounds) (s : State) : Except String (List (Move State)) :=
  .ok
    ((events b).filterMap fun event =>
      (fire d b s event).map fun next => (event.name, [next], !next.freeWhileHeld))

/-- What one search found: the states, and how many break each rule. -/
structure Found where
  states : Nat
  freeWhileHeld : Nat
  wrongAtRest : Nat
  /--
  How many states have every call done, so the second rule was checked there. It leaves out the
  states where no call has run yet, since every world starts in one.
  -/
  quiet : Nat

def search (d : Design) (b : Bounds) : Except String Found := do
  -- The largest world here has more states than the search's default limit
  let graph ← explore (start b) (fun s => !s.freeWhileHeld) (moves d b) (limit := 1000000)
  return
    { states := graph.states.size
      freeWhileHeld := graph.count State.freeWhileHeld
      wrongAtRest := graph.count State.wrongAtRest
      quiet := graph.count fun s => s.quiet && s.commands.any (·.call == .done) }

/--
Checks one design in one world. `breaks` says whether the design must break a rule there. A
design that must and doesn't, or must not and does, fails the check.
-/
def finding (name : String) (d : Design) (b : Bounds) (breaks : Bool) : Finding :=
  match search d b with
  | .error reason => { ok := false, line := s!"release tail, {name}: {reason}" }
  | .ok found =>
    let broken := found.freeWhileHeld > 0 || found.wrongAtRest > 0
    { ok := broken == breaks && found.quiet > 0
      line :=
        s!"release tail, {name}: {found.states} states, {found.freeWhileHeld} with the key free " ++
          s!"under a command, {found.wrongAtRest} of {found.quiet} with the wrong command left " ++
          "in the map" }

/-- Two commands that give up the key while a third is submitted. -/
def twoAndASubmit : Bounds := {}

/-- Three commands that give up the key while a fourth is submitted. -/
def threeAndASubmit : Bounds := { waiting := 2 }

/-- Two commands that give up the key and a submit, with no write for another key. -/
def oneKeyOnly : Bounds := { otherWrites := 0 }

/--
The engine's loop keeps both rules in both worlds. So does a loop without the second read after a
write that lands. When a call writes a command that has since given up the key, that command's
own call began after the first call read the map. If it reads the map after the write, it finds
its own command as the newest and replaces it. If it read before, one of the two compare-and-sets
fails, and that call reads again.

A loop that gives up after a failed compare-and-set leaves a command that gave up the key in the
map, since a write for another key can fail it with no other call on this key to do the work.
With no such write the second read hides that, and with neither the loop breaks again.

The last design breaks the first rule, which shows the search can find that break too.
-/
def releaseTailFindings : List Finding :=
  [ finding "two commands and a submit" {} twoAndASubmit false,
    finding "three commands and a submit" {} threeAndASubmit false,
    finding "two commands and a submit, no second read after a write"
      { rereadsAfterWrite := false } twoAndASubmit false,
    finding "three commands and a submit, no second read after a write"
      { rereadsAfterWrite := false } threeAndASubmit false,
    finding "two commands and a submit, no retry after a failed write"
      { retriesLostRace := false } twoAndASubmit true,
    finding "one key only, no retry after a failed write" { retriesLostRace := false } oneKeyOnly
      false,
    finding "one key only, no retry and no second read"
      { rereadsAfterWrite := false, retriesLostRace := false } oneKeyOnly true,
    finding "two commands and a submit, a key freed by its newest command"
      { walksToHolder := false } twoAndASubmit true ]

end DataCore.ReleaseTail
