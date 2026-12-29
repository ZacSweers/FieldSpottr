-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Lists

/-!
# A model of the action runner

`RealActionRunner.kt` runs commands. Commands on one key run one at a time, in the order they
were submitted. A command's mode says what it does to the ones ahead of it on its key: `Wait`
queues behind them, `Supersede` replaces the ones that still wait, and `Cancel` also cancels the
one that runs. A join key lets a call share a command that hasn't settled, and a reject key lets
one call in at a time. This file describes those rules as a state machine: a `State`, and the
`Event`s a test can cause.

Each event is a call, or a gate that a test opens, and the Kotlin `RunnerWorld` has a step of the
same name for each. A block parks at a gate until `finish` or `fail`. A block that gives up its
key early parks once before that, until `release`. A cancelled block with cleanup parks in it
until `clean`.

The engine keeps a map from each key to its newest command, and a link from each command to the
one ahead of it. The model keeps neither. It has one `Slot` per call and reads a key's line off
the slots: the commands on the key that haven't given it up, in call order. Between two events
the engine runs on by itself until every coroutine is parked, so the model's states are the
engine's rest points and each event has one outcome.

What the model leaves out:

* What only threads or a half-run dispatcher can produce, like a call made while a resumed
  coroutine still waits to run. The Kotlin schedule test has worlds on a dispatcher it steps
  itself for that, and the race tests cover threads.
* The check that fails a command which awaits its own handle or one behind it. The Kotlin
  schedule test has a world for it.
* `Ordering.Serial`, which is one more key. Listener events. Query groups.
* A block that swallows its cancellation, cancels its own scope, or starts coroutines of its own.
* A command that gives up its key and isn't in `Wait` mode. No engine command is built that way.
* A call that could join a command, made inside a settlement or right after its caller's own
  cancel. What it finds depends on the dispatcher. So does a call right after its caller's cancel
  when it has the cancelled command's reject key, or when another command was called on that
  command's key in between. `Bounds.wellFormed` lists what's left out.
-/

namespace DataCore.Runner

/-! ## A world's calls and the design -/

/-- `OnPrevious`: what a new command does to the ones ahead of it on its key. -/
inductive Mode where
  | wait
  | supersede
  | cancel
  deriving DecidableEq, Repr, Hashable

/-- One call a schedule may make. `RunnerSpec` in `RunnerWorld.kt` has the same fields. -/
structure Spec where
  /-- The ordering key, or `none` for `Ordering.Concurrent`. -/
  key : Option Nat := some 0
  mode : Mode := .wait
  /-- The key of an `Admission.Join`. -/
  joinKey : Option Nat := none
  /-- The key of an `Admission.Reject`. -/
  rejectKey : Option Nat := none
  /-- The tag of a call through `runOrJoin`, the entry a query uses. `none` is a public call. -/
  tag : Option Nat := none
  /-- The tags a `runOrJoin` call joins. -/
  joins : List Nat := []
  /-- The tags a `runOrJoin` call looks past for a command to join or to cancel. -/
  passes : List Nat := []
  /-- Whether the handle follows the command that replaces or cancels this one. -/
  follows : Bool := false
  /-- Whether the caller can cancel the command through its handle (`runCancellable`). -/
  cancellable : Bool := false
  /-- Whether the block gives up its key before it ends, like a save with a follow-up. -/
  releasable : Bool := false
  /-- Whether a cancelled block has cleanup to do, which the `clean` event ends. -/
  cleanup : Bool := false
  /--
  Whether the caller watched the handle of the call before this one and makes this call the
  moment that handle settles, before the settled command has left the runner's map.
  -/
  inSettlement : Bool := false
  /-- A command the caller cancels right before the call, with nothing run in between. -/
  cancels : Option Nat := none
  deriving DecidableEq, Repr, Hashable, Inhabited

/--
The choices of the design. The defaults are the engine's, and each `false` is a design that was
dropped. The model follows a dropped design up to its first fault, which is all a theorem or a
search about it needs.
-/
structure Design where
  /--
  When the newest command on a key gives the key up, the key goes back to the nearest command
  ahead that still holds it. When false the key counts as free, so the next command starts beside
  one that still runs.
  -/
  keyFallsBack : Bool := true
  /--
  A command whose turn comes checks that its owner hasn't stopped. When false, on a dispatcher
  that resumes inline, it starts as the stopping owner ends the command ahead of it.
  -/
  checksOwnerAtTurn : Bool := true
  /--
  A reject key is free once its command's handle has settled. When false it's free only once the
  command has left the map, so a caller that submits inside the settlement is turned away by the
  command it just waited for.
  -/
  rejectKeyFreeOnSettle : Bool := true
  /--
  A caller's cancel marks a waiting command at once, so a newer command's walk passes it. When
  false the walk takes it for a waiting command until its coroutine has seen the cancel.
  -/
  cancelClaims : Bool := true
  /--
  A new command replaces the ones ahead of it as it joins its key. When false it would do so when
  its own turn comes, and by then they have run.
  -/
  replacesOnSubmit : Bool := true
  /-- A command waits for a cancelled block ahead of it to finish its cleanup. -/
  waitsForCleanup : Bool := true
  /-- A join stops at a command it neither joins nor passes. -/
  joinStopsAtOthers : Bool := true
  /--
  The commands behind one that gave up its key go on. When false they wait for it to settle.
  -/
  releaseFreesKey : Bool := true

/-- How much a world may do in one schedule. -/
structure Bounds where
  /-- The calls, made in this order. -/
  commands : List Spec
  /-- How many blocks may throw. -/
  fails : Nat := 0
  /-- How many times a caller may cancel a command through its handle. -/
  cancels : Nat := 0
  /-- How many times the owner may stop: 0 or 1. -/
  stops : Nat := 0

/--
Whether a world's calls are ones the model covers. `RunnerSpec` and `RunnerConfig` refuse the
same calls. A tagged call takes no admission, cancel or release, and only a tagged call joins by
tag, passes commands or follows. A call with a join key has an ordering key. Only a Wait command
gives up its key, and one with a join key or a cancel never does. A call made inside a settlement,
or right after a cancel of the caller's own, never joins, since what it could join depends on the
dispatcher. The call before one made in a settlement has a handle of its own.

A cancelled command ends inside the cancel on an inline dispatcher, and only after the call on a
queued one. So a call right after its caller's cancel never has the cancelled command's reject key,
which may be free or still held. And no command called in between is on the cancelled command's key,
since its turn may come before the call or after it.

`Spec.text` writes every number of a call as one digit with nothing between two of them, so each is
below 10. `c ≤ 10` keeps the number of the call before one made in a settlement there too.
-/
def Bounds.wellFormed (b : Bounds) : Bool :=
  b.stops ≤ 1 &&
    (indexed b.commands 0).all fun (c, spec) =>
      let joinsNothing := spec.joinKey.isNone && spec.joins.isEmpty
      -- `filterMap id` keeps the values of the options that have one
      let numbers :=
        [spec.key, spec.joinKey, spec.rejectKey, spec.tag, spec.cancels].filterMap id ++
          spec.joins ++ spec.passes
      numbers.all (· < 10) &&
      (if spec.tag.isSome then
        spec.joinKey.isNone && spec.rejectKey.isNone && !spec.cancellable && !spec.releasable
      else
        spec.joins.isEmpty && spec.passes.isEmpty && !spec.follows) &&
        (spec.joinKey.isNone ||
          (spec.key.isSome && spec.rejectKey.isNone && !spec.cancellable && !spec.releasable)) &&
        (!spec.releasable || (spec.mode == .wait && !spec.cancellable)) &&
        (!spec.inSettlement ||
          (c > 0 && c ≤ 10 && joinsNothing &&
            match b.commands[c - 1]? with
            | some before => before.tag.isNone && before.joinKey.isNone
            | none => false)) &&
        match spec.cancels with
        | some t =>
          t < c && joinsNothing &&
            match b.commands[t]? with
            | some target =>
              target.cancellable &&
                (spec.rejectKey.isNone || spec.rejectKey != target.rejectKey) &&
                -- `take` and `drop` leave the calls after `t` and before `c`
                (target.key.isNone ||
                  ((b.commands.take c).drop (t + 1)).all fun between => between.key != target.key)
            | none => false
        | none => true

/-- A command on key 0 that queues behind the ones ahead of it. -/
def waiting : Spec := {}

/-- A command on key 0 that replaces the waiting Supersede commands ahead of it. -/
def superseding : Spec := { mode := .supersede }

/-- A command on key 0 that replaces or cancels the Cancel commands ahead of it. -/
def cancelling : Spec := { mode := .cancel }

def specOf (b : Bounds) (c : Nat) : Spec :=
  b.commands.getD c {}

/-- How many keys the calls use. Keys count from 0. -/
def keyCount (b : Bounds) : Nat :=
  (b.commands.map fun spec =>
    match spec.key with
    | some key => key + 1
    | none => 0).foldl max 0

/-- How many reject keys the calls use. -/
def rejectKeyCount (b : Bounds) : Nat :=
  (b.commands.map fun spec =>
    match spec.rejectKey with
    | some key => key + 1
    | none => 0).foldl max 0

/-- Whether a call with `spec` shares the command that `other` made. -/
def Spec.joinsWith (spec other : Spec) : Bool :=
  match spec.joinKey with
  | some key => other.joinKey == some key
  | none =>
    match other.tag with
    | some tag => spec.joins.contains tag
    | none => false

/-- Whether a `runOrJoin` call with `spec` looks past the command that `other` made. -/
def Spec.passesOver (spec other : Spec) : Bool :=
  match other.tag with
  | some tag => spec.passes.contains tag
  | none => false

/--
Whether a Cancel command looks past a waiting command of another mode. Every public call does. A
`runOrJoin` call looks past the commands it passes only, so it never cancels the work that a
command it can't pass waits for.
-/
def Spec.cancelsPast (spec other : Spec) : Bool :=
  spec.tag.isNone || spec.passesOver other

/-! ## State -/

/-- How a command ended. -/
inductive Outcome where
  | succeeded
  | failed
  | cancelled
  deriving DecidableEq, Repr, Hashable

/-- How far a call has come. -/
inductive Phase where
  | notCalled
  /-- The call made no command. It got the handle of the command of call `target`. -/
  | joined (target : Nat)
  /-- The call's reject key turned it away. -/
  | rejected
  /-- The command waits for its turn. -/
  | waiting
  /-- The block runs. -/
  | running
  /-- The block was cancelled and is in its cleanup. -/
  | cleaning
  | ended (outcome : Outcome)
  deriving DecidableEq, Repr, Hashable

/-- Whether the call made a command that hasn't settled. -/
def Phase.pending : Phase → Bool
  | .waiting | .running | .cleaning => true
  | _ => false

/-- Whether the call made a command of its own. -/
def Phase.accepted : Phase → Bool
  | .waiting | .running | .cleaning | .ended _ => true
  | _ => false

/-- Whether the call's own handle has settled. A call that joined shows another command's. -/
def Phase.settled : Phase → Bool
  | .ended _ | .rejected => true
  | _ => false

/-- One call. -/
structure Slot where
  phase : Phase := .notCalled
  /-- Whether the block gave up its key before it ended. -/
  released : Bool := false
  /-- The command that replaced or cancelled this one, for a handle that follows it. -/
  followed : Option Nat := none
  /--
  Whether `OnPrevious` says a newer command replaced this one while it waited, whatever the
  design did about it. Its block must never start.
  -/
  doomed : Bool := false
  /-- Whether the call was made after the owner stopped. -/
  calledAfterStop : Bool := false
  deriving DecidableEq, Repr, Hashable, Inhabited

/-- Whether the command stands in its key's line: it hasn't settled and hasn't given the key up. -/
def Slot.inLine (slot : Slot) : Bool :=
  slot.phase.pending && !slot.released

structure State where
  slots : List Slot
  /-- Whether the owner stopped. -/
  stopped : Bool := false
  /-- The commands whose blocks started, in that order. -/
  starts : List Nat := []
  /-- Failures reported for commands that held their key. -/
  failures : Nat := 0
  /-- Failures reported for commands that had given up their key. -/
  releasedFailures : Nat := 0
  /-- Whether a block failed while it held its key and one that had given up its own still ran. -/
  failedBesideReleased : Bool := false
  cancelsTaken : Nat := 0
  /-- Whether the block of a replaced command started. -/
  startedDoomed : Bool := false
  /-- Whether a block started after the owner stopped. -/
  startedAfterStop : Bool := false
  /-- Whether a call was turned away by a command whose handle had settled. -/
  rejectedBySettled : Bool := false
  /-- Whether a call joined a command across one it neither joins nor passes. -/
  joinedAcross : Bool := false
  deriving DecidableEq, Repr, Hashable, Inhabited

def start (b : Bounds) : State :=
  { slots := b.commands.map fun _ => {} }

def State.slotOf (s : State) (c : Nat) : Slot :=
  s.slots.getD c {}

def State.setSlot (s : State) (c : Nat) (f : Slot → Slot) : State :=
  { s with slots := update f c s.slots }

def State.setPhase (s : State) (c : Nat) (phase : Phase) : State :=
  s.setSlot c fun slot => { slot with phase := phase }

/--
The next call to make. Calls are made in order, so the calls made so far come first, and
`takeWhile` keeps the items from the front for as long as they pass the test.
-/
def nextCall (s : State) : Nat :=
  (s.slots.takeWhile fun slot => slot.phase != .notCalled).length

/-! ## Turns -/

/-- The block of `c` starts. -/
def startCommand (c : Nat) (s : State) : State :=
  { s.setPhase c .running with
    starts := s.starts ++ [c]
    startedDoomed := s.startedDoomed || (s.slotOf c).doomed
    startedAfterStop := s.startedAfterStop || s.stopped }

/--
The commands that a waiting command on `key` waits for, and the waiting ones, in call order. The
engine's design counts a running command until it gives up its key, and a cancelled one until its
cleanup ends.
-/
def turnLine (d : Design) (b : Bounds) (s : State) (key : Nat) : List Nat :=
  (List.range s.slots.length).filter fun c =>
    let slot := s.slotOf c
    (specOf b c).key == some key &&
      match slot.phase with
      | .waiting => true
      | .running => !slot.released || !d.releaseFreesKey
      | .cleaning => (!slot.released || !d.releaseFreesKey) && d.waitsForCleanup
      | _ => false

/-- Starts the oldest command in the line of `key` when it still waits. -/
def advanceKey (d : Design) (b : Bounds) (s : State) (key : Nat) : State :=
  match turnLine d b s key with
  | c :: _ => if (s.slotOf c).phase == .waiting then startCommand c s else s
  | [] => s

/--
Gives every key's oldest command its turn. `foldl` walks the keys and hands each the state the
one before it left.
-/
def advance (d : Design) (b : Bounds) (s : State) : State :=
  (List.range (keyCount b)).foldl (advanceKey d b) s

/-- Cancels a block that runs: it ends at once, or goes into its cleanup. -/
def cancelRunning (b : Bounds) (c : Nat) (s : State) : State :=
  if (specOf b c).cleanup then s.setPhase c .cleaning else s.setPhase c (.ended .cancelled)

/-! ## A call -/

/-- The commands ahead of call `c` that stand in the line of `key`, newest first. -/
def lineAhead (b : Bounds) (s : State) (key : Option Nat) (c : Nat) : List Nat :=
  match key with
  | none => []
  | some _ =>
    ((List.range c).filter fun t => (specOf b t).key == key && (s.slotOf t).inLine).reverse

/--
The command a call joins: the newest in `line` that it joins, looking back over the ones it
passes. With `stops` false it looks back over every command, which is a design that was dropped.
-/
def joinWalk (b : Bounds) (spec : Spec) (stops : Bool) : List Nat → Option Nat
  | [] => none
  | t :: rest =>
    if spec.joinsWith (specOf b t) then
      some t
    else if !stops || spec.passesOver (specOf b t) then
      joinWalk b spec stops rest
    else
      none

/--
What `OnPrevious` says a new Supersede or Cancel command does to `line`, the commands ahead of
it: the waiting ones it replaces, and the running one it cancels. It replaces the waiting commands
of its own mode. A Supersede command stops at the first waiting command of another mode. A Cancel
command looks past the ones `cancelsPast` allows. Both stop at a command that started, and only a
Cancel command cancels it, when it's a Cancel command too.

The result is a pair, written `A × B`. `(x, y)` builds one, and `.1` and `.2` read its two parts.
-/
def claims (b : Bounds) (s : State) (spec : Spec) : List Nat → List Nat × Option Nat
  | [] => ([], none)
  | t :: rest =>
    let other := specOf b t
    if (s.slotOf t).phase == .waiting then
      if other.mode == spec.mode then
        let more := claims b s spec rest
        (t :: more.1, more.2)
      else if spec.mode == .supersede || !spec.cancelsPast other then
        ([], none)
      else
        claims b s spec rest
    else
      ([], if spec.mode == .cancel && other.mode == .cancel then some t else none)

/-- `claims` for a command of any mode. A Wait command touches nothing. -/
def claimsOf (b : Bounds) (s : State) (spec : Spec) (line : List Nat) : List Nat × Option Nat :=
  if spec.mode == .wait then ([], none) else claims b s spec line

/-- Makes the handle of `t` follow command `c`, when `t` was built to follow its replacement. -/
def follow (b : Bounds) (c : Nat) (s : State) (t : Nat) : State :=
  if (specOf b t).follows then s.setSlot t fun slot => { slot with followed := some c } else s

/--
Call `c` is made. It joins a command, is turned away by its reject key, or makes a command that
takes its place in its key's line. `settling` says the call is made inside the settlement of the
call before it.
-/
def call (d : Design) (b : Bounds) (c : Nat) (settling : Bool) (s : State) : State :=
  let spec := specOf b c
  let onKey := fun t => spec.key.isSome && (specOf b t).key == spec.key
  let s := s.setSlot c fun slot => { slot with calledAfterStop := s.stopped }
  -- The caller's own cancel comes first. `seen` is what the new command's walk finds: with the
  -- engine's design the cancelled command is out of the line at once. `filter` on an `Option`
  -- keeps the value only when it passes the test.
  let cancelled := spec.cancels.filter fun t => (s.slotOf t).phase == .waiting
  let before :=
    match spec.cancels with
    | some t => if (s.slotOf t).phase == .running then cancelRunning b t s else s
    | none => s
  let now :=
    match cancelled with
    | some t => before.setPhase t (.ended .cancelled)
    | none => before
  let seen := if d.cancelClaims then now else before
  let line := lineAhead b now spec.key c
  match joinWalk b spec d.joinStopsAtOthers line with
  | some target =>
    { now.setPhase c (.joined target) with
      joinedAcross := now.joinedAcross || joinWalk b spec true line != some target }
  | none =>
    let held :=
      (List.range c).any fun t =>
        (specOf b t).rejectKey == spec.rejectKey && (now.slotOf t).phase.pending
    let heldBySettled :=
      settling && !d.rejectKeyFreeOnSettle && (specOf b (c - 1)).rejectKey == spec.rejectKey &&
        (now.slotOf (c - 1)).phase.accepted
    if spec.rejectKey.isSome && (held || heldBySettled) then
      { now.setPhase c .rejected with rejectedBySettled := now.rejectedBySettled || !held }
    else
      -- With the dropped design of `keyFallsBack`, a key whose newest command gave it up is
      -- free, whatever still runs ahead. `getLast?` is the last item, or `none` for an empty list.
      let newest := ((List.range c).filter fun t => onKey t && (now.slotOf t).phase.accepted).getLast?
      let jumps :=
        !d.keyFallsBack &&
          match newest with
          | some t => !(now.slotOf t).inLine
          | none => false
      let rule := claimsOf b now spec line
      let acted :=
        if !d.replacesOnSubmit || jumps then
          ([], none)
        else if d.cancelClaims then
          rule
        else
          claimsOf b seen spec (lineAhead b seen spec.key c)
      -- `let name : Type := ...` states the type, which Lean otherwise works out from the value
      let marked : State :=
        rule.1.foldl (fun s t => s.setSlot t fun slot => { slot with doomed := true }) now
      let replaced : State :=
        acted.1.foldl
          (fun s t =>
            let s := s.setPhase t (.ended .cancelled)
            if spec.mode == .cancel then follow b c s t else s)
          marked
      let claimed : State :=
        match acted.2 with
        | some t =>
          let s := follow b c replaced t
          if (s.slotOf t).phase == Phase.running then cancelRunning b t s else s
        | none => replaced
      if claimed.stopped then
        claimed.setPhase c (.ended .cancelled)
      else if spec.key.isNone || jumps then
        startCommand c claimed
      else
        claimed.setPhase c .waiting

/--
Makes each call that a caller makes inside a settlement, now that the call before it has
settled. The first argument is fuel: it drops by one per call, so Lean can see the function ends.
-/
def settleCalls (d : Design) (b : Bounds) : Nat → State → State
  | 0, s => s
  | fuel + 1, s =>
    let c := nextCall s
    if c > 0 && c < s.slots.length && (specOf b c).inSettlement &&
        (s.slotOf (c - 1)).phase.settled then
      -- Its block starts before anything the settled command kept waiting
      let called := call d b c true s
      settleCalls d b fuel
        (match (specOf b c).key with
        | some key => advanceKey d b called key
        | none => called)
    else
      s

/-- What the engine does by itself after an event, until every coroutine is parked again. -/
def settle (d : Design) (b : Bounds) (s : State) : State :=
  advance d b (settleCalls d b s.slots.length s)

/--
The owner stops. It cancels its commands in call order: a waiting one ends, and a running one
ends or goes into its cleanup. With the dropped design of `checksOwnerAtTurn`, the command behind
a block that ends here takes its turn before the owner reaches it.
-/
def stopAll (d : Design) (b : Bounds) (s : State) : State :=
  (List.range s.slots.length).foldl
    (fun s c =>
      match (s.slotOf c).phase with
      | .waiting => s.setPhase c (.ended .cancelled)
      | .running =>
        let s := cancelRunning b c s
        if d.checksOwnerAtTurn then s else advance d b s
      | _ => s)
    { s with stopped := true }

/-! ## Events -/

/-- What a test can cause. `RunnerWorld.kt` has a step of the same name for each. -/
inductive Event where
  /-- The caller makes call `c`. Calls are made in the order of their numbers. -/
  | submit (c : Nat)
  /-- The block of `c` gives up its key and goes on. -/
  | release (c : Nat)
  /-- The block of `c` returns. -/
  | finish (c : Nat)
  /-- The block of `c` throws. -/
  | fail (c : Nat)
  /-- The caller cancels `c` through its handle. -/
  | cancel (c : Nat)
  /-- The cleanup of the cancelled block of `c` ends. -/
  | clean (c : Nat)
  /-- The owner stops. -/
  | stop
  deriving DecidableEq, Repr, Hashable

def Event.name : Event → String
  | .submit c => s!"submit{c}"
  | .release c => s!"release{c}"
  | .finish c => s!"finish{c}"
  | .fail c => s!"fail{c}"
  | .cancel c => s!"cancel{c}"
  | .clean c => s!"clean{c}"
  | .stop => "stop"

/--
Whether an event is a block going on. The others are a caller's: they make a call, cancel a
command, or take the owner away.
-/
def Event.moves : Event → Bool
  | .release _ | .finish _ | .fail _ | .clean _ => true
  | _ => false

/--
Every event of a world with these bounds, in the order `RunnerWorld.kt` declares its steps. A
command only gets the events its spec can use.
-/
def events (b : Bounds) : List Event :=
  ((indexed b.commands 0).map fun (c, spec) =>
      [.submit c] ++ (if spec.releasable then [.release c] else []) ++ [.finish c] ++
        (if b.fails > 0 then [.fail c] else []) ++
        (if spec.cancellable && b.cancels > 0 then [.cancel c] else []) ++
        (if spec.cleanup then [.clean c] else [])).flatten ++
    (if b.stops > 0 then [.stop] else [])

/-- The state after `event`, or `none` when the event can't happen now. -/
def fire (d : Design) (b : Bounds) (s : State) : Event → Option State
  | .submit c =>
    if c == nextCall s && c < s.slots.length && !(specOf b c).inSettlement then
      some (settle d b (call d b c false s))
    else
      none
  | .release c =>
    let slot := s.slotOf c
    if (specOf b c).releasable && slot.phase == .running && !slot.released then
      some (settle d b (s.setSlot c fun slot => { slot with released := true }))
    else
      none
  | .finish c =>
    let slot := s.slotOf c
    -- A block that gives up its key does so before the gate that `finish` opens
    if slot.phase == .running && (!(specOf b c).releasable || slot.released) then
      some (settle d b (s.setPhase c (.ended .succeeded)))
    else
      none
  | .fail c =>
    let slot := s.slotOf c
    if slot.phase == .running && s.failures + s.releasedFailures < b.fails then
      let counted :=
        if slot.released then
          { s with releasedFailures := s.releasedFailures + 1 }
        else
          { s with
            failures := s.failures + 1
            failedBesideReleased :=
              s.failedBesideReleased ||
                s.slots.any fun other => other.released && other.phase == .running }
      some (settle d b (counted.setPhase c (.ended .failed)))
    else
      none
  | .cancel c =>
    let phase := (s.slotOf c).phase
    if (specOf b c).cancellable && s.cancelsTaken < b.cancels &&
        (phase == Phase.waiting || phase == Phase.running) then
      let taken := { s with cancelsTaken := s.cancelsTaken + 1 }
      some
        (settle d b
          (if phase == Phase.waiting then taken.setPhase c (.ended .cancelled)
          else cancelRunning b c taken))
    else
      none
  | .clean c =>
    if (s.slotOf c).phase == .cleaning then
      some (settle d b (s.setPhase c (.ended .cancelled)))
    else
      none
  | .stop =>
    if !s.stopped && b.stops > 0 then some (settle d b (stopAll d b s)) else none

/-- The events a state offers, in the order of `events`. -/
def enabled (d : Design) (b : Bounds) (s : State) : List Event :=
  (events b).filter fun event => (fire d b s event).isSome

/-! ## What a test sees -/

/--
The letter of the handle that call `c` got: `-` before the call, `q` queued, `r` running, `s`
succeeded, `f` failed, `c` cancelled, `x` rejected. A call that joined shows the command it
joined, and a following handle whose command was replaced shows the replacement. Both point at
other slots, so the first argument is fuel.
-/
def handleLetter (s : State) : Nat → Nat → String
  | 0, _ => "?"
  | fuel + 1, c =>
    match (s.slotOf c).phase with
    | .notCalled => "-"
    | .joined target => handleLetter s fuel target
    | .rejected => "x"
    | .waiting => "q"
    | .running | .cleaning => "r"
    | .ended .succeeded => "s"
    | .ended .failed => "f"
    | .ended .cancelled =>
      match (s.slotOf c).followed with
      | some replacement => handleLetter s fuel replacement
      | none => "c"

/-- How many keys the engine's map holds: each key with a line, and each reject key in use. -/
def State.keysHeld (b : Bounds) (s : State) : Nat :=
  let calls := List.range s.slots.length
  ((List.range (keyCount b)).filter fun key =>
      calls.any fun c => (specOf b c).key == some key && (s.slotOf c).inLine).length +
    ((List.range (rejectKeyCount b)).filter fun key =>
      calls.any fun c => (specOf b c).rejectKey == some key && (s.slotOf c).phase.pending).length

/--
The text `RunnerWorld.observe` builds from the engine: one letter per call, each call that joined
with the call it joined, the order the blocks started in, the keys the runner holds, and the
failures it reported for commands that held their key and for ones that had given it up.
-/
def observe (b : Bounds) (s : State) : String :=
  let calls := List.range s.slots.length
  let letters := String.join (calls.map (handleLetter s (s.slots.length + 1)))
  let joins :=
    calls.filterMap fun c =>
      match (s.slotOf c).phase with
      | .joined target => some s!"{c}:{target}"
      | _ => none
  s!"{letters}|{".".intercalate joins}|{".".intercalate (s.starts.map toString)}" ++
    s!"|k{s.keysHeld b}|f{s.failures}+{s.releasedFailures}"

/-! ## What must hold -/

/-- The commands whose blocks run or clean up while they hold `key`. -/
def State.holders (b : Bounds) (s : State) (key : Nat) : List Nat :=
  (List.range s.slots.length).filter fun c =>
    let slot := s.slotOf c
    (specOf b c).key == some key && (slot.phase == .running || slot.phase == .cleaning) &&
      !slot.released

/-- Whether two blocks hold one key at once. -/
def State.twoHoldOneKey (b : Bounds) (s : State) : Bool :=
  (List.range (keyCount b)).any fun key => (s.holders b key).length > 1

/-- Whether a command waits while no block holds its key, so it waits for nothing. -/
def State.waitsForNothing (b : Bounds) (s : State) : Bool :=
  (List.range s.slots.length).any fun c =>
    (s.slotOf c).phase == .waiting &&
      match (specOf b c).key with
      | some key => (s.holders b key).isEmpty
      | none => true

/-- Whether two commands that haven't settled were let in under one reject key. -/
def State.twoHoldRejectKey (b : Bounds) (s : State) : Bool :=
  (List.range (rejectKeyCount b)).any fun key =>
    ((List.range s.slots.length).filter fun c =>
      (specOf b c).rejectKey == some key && (s.slotOf c).phase.pending).length > 1

/--
What must hold in every state:

* One block holds a key at a time, and a key's blocks start in call order.
* The block of a replaced command never starts, and the command has ended cancelled.
* No block starts after the owner stopped.
* No command waits while nothing holds its key.
* One reject key lets one command in at a time, and is free once that command's handle settled.
* No call joins a command across one it neither joins nor passes.
-/
def State.sound (b : Bounds) (s : State) : Bool :=
  !s.twoHoldOneKey b &&
    (List.range (keyCount b)).all (fun key =>
      ascending (s.starts.filter fun c => (specOf b c).key == some key)) &&
    !s.startedDoomed && s.slots.all (fun slot => !slot.doomed || slot.phase == .ended .cancelled) &&
    !s.startedAfterStop && !s.waitsForNothing b && !s.twoHoldRejectKey b && !s.rejectedBySettled &&
    !s.joinedAcross

/-- Whether a command hasn't settled and no event would move it. -/
def stuck (d : Design) (b : Bounds) (s : State) : Bool :=
  s.slots.any (·.phase.pending) && !(enabled d b s).any Event.moves

/-- What must hold once no event is left: every call made and settled, and no key held. -/
def State.rightAtRest (b : Bounds) (s : State) : Bool :=
  s.slots.all (fun slot =>
    match slot.phase with
    | .joined _ | .rejected | .ended _ => true
    | _ => false) &&
    s.keysHeld b == 0

/-- The whole check of one state. -/
def restful (d : Design) (b : Bounds) (s : State) : Bool :=
  s.sound b && !stuck d b s && (!(enabled d b s).isEmpty || s.rightAtRest b)

/-! ## Schedules -/

/-- The state after the events of a schedule, in order, or `none` when one of them can't happen. -/
def after (d : Design) (b : Bounds) : List Event → State → Option State
  | [], s => some s
  | event :: rest, s =>
    match fire d b s event with
    | some next => after d b rest next
    | none => none

/-- Whether a schedule runs and ends in a state that passes `check`. -/
def leads (d : Design) (b : Bounds) (schedule : List Event) (check : State → Bool) : Bool :=
  match after d b schedule (start b) with
  | some s => check s
  | none => false

end DataCore.Runner
