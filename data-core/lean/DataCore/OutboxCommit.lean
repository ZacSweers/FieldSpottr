-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Lists

/-!
# A model of an optimistic store whose commits can fail

What a caller of an optimistic store can rely on between the server taking a change and the store
writing it into the base: what the store shows, what `pending` lists, when the operation succeeds,
and what happens when the base's write throws or the owner stops first. This file states those
rules as a state machine: a `State`, and the `Event`s a test can cause.

The rules come from `data-core/README.md` and the KDoc of the public API. None comes from the
engine's code, and the state holds only what a caller can see: the owner, each change's place in
the queue, the requests the server got, how often its commit was reported, its handles and the
time. What the base holds, what the store shows and what `pending` lists follow from those by the
rules, in `baseOf`, `shownOf` and `pendingOf`.

Each event is a call or something the outside does, and the Kotlin `OutboxCommitWorld` has a step
of the same name for each. After an event the rules leave one outcome, so `fire` returns the one
next state.

Where the docs are silent the model shows a `?` or nothing:

* A commit that failed runs again after a backoff whose length the docs don't give. Once time has
  moved, the base and that change's commit report have no known value until a new owner's store
  attaches.
* The docs don't say whether `retry` of a change whose commit failed runs the commit at once, so
  the same holds after the call.
* No rule says when the base is fresh, so the model only says when it must be stale.
* When a commit failed under one owner and is found done under a later one, the docs don't say
  which of the two ran it. The base must be stale only if neither made the change.

The model doesn't say that a failed commit ever runs again under the same owner. The docs give its
backoff no length, so no event stands for "the commit has run again by now", and a state with such
a commit still unknown counts as at rest. The Kotlin world checks an hour later, with a bound of
its own that the owner hasn't confirmed.

What the model leaves out: the failure handlers, which the Kotlin world checks by itself, a base
write that takes time, a change that fails for now, discards, fetches and saves on the base, and
more than one line.
-/

namespace DataCore.OutboxCommit

/-! ## A world's bounds -/

/-- How much a world may do in one schedule. -/
structure Bounds where
  /-- How many changes the caller makes, all on one line. -/
  entries : Nat
  /-- How far one `tick` moves time. -/
  tick : Nat := 10
  /-- How many sends the server may reject for good. -/
  rejects : Nat := 0
  /-- How many commits may fail to write the base. -/
  lostCommits : Nat := 0
  /-- How often the owner may stop. A new owner can always start. -/
  stops : Nat := 0
  /-- How many times the caller may `retry` a sent change whose commit just failed. -/
  retries : Nat := 0
  /--
  Whether a store may attach while a request is with the server and a change waits for its commit.
  The rule says the store commits that change as it attaches. The engine commits it when the
  request ends, and the owner hasn't decided which side changes. Until then the worlds that the
  Kotlin test replays leave the step out.
  -/
  attachesMidSend : Bool := false

/-! ## State -/

/-- Where a change is. A `queued` or `sending` change still has to be sent. -/
inductive Stage where
  /-- The caller hasn't made it yet. -/
  | notCalled
  /-- Stored and not sending: it waits for its turn or for an owner. -/
  | queued
  /-- Its request is with the server. -/
  | sending
  /-- The server rejected it for good. -/
  | failed
  | sent
  deriving DecidableEq, Repr, Hashable

def Stage.pending : Stage → Bool
  | .queued | .sending => true
  | _ => false

/-- Where a sent change's commit stands. -/
inductive Commit where
  /-- The change isn't sent. -/
  | notSent
  /-- It was sent with no store attached, so it waits for one. -/
  | owed
  /-- The base holds the change, and the listener heard of the commit once. -/
  | done
  /-- Its commit failed at this instant, or waits behind one that did. The base lacks the change. -/
  | held
  /-- Its commit failed, or waits behind one that did, and it may have run again since. -/
  | unknown
  deriving DecidableEq, Repr, Hashable

/-- What a handle shows. -/
inductive Handle where
  | pending
  | succeeded
  | failed
  | cancelled
  deriving DecidableEq, Repr, Hashable

/-- Whether an owner runs, and whether it has built its optimistic store. -/
inductive Owner where
  /-- No owner runs. Nothing sends. -/
  | off
  /-- An owner runs with the sender only. -/
  | on
  /-- An owner runs and its store is attached. -/
  | attached
  deriving DecidableEq, Repr, Hashable

/-- One change, as its caller sees it. -/
structure Slot where
  stage : Stage := .notCalled
  /-- The requests the server got for it, and how many of them the server took. -/
  requests : Nat := 0
  delivered : Nat := 0
  commit : Commit := .notSent
  /-- The handles its caller holds: the operation of `mutate`, its `stored` handle, then retries. -/
  handles : List Handle := []
  /-- Which owner made the change, counted as `State.owners` counts them. -/
  maker : Nat := 0
  /--
  The earliest owner that may have run its commit: the one whose store first had the commit to run.
  Zero while no store has had it.
  -/
  since : Nat := 0
  deriving DecidableEq, Repr, Hashable, Inhabited

structure State where
  owner : Owner := .attached
  /-- How many owners have started, the running one included. -/
  owners : Nat := 1
  /-- Seconds since the start. -/
  now : Nat := 0
  slots : List Slot
  /-- A store committed a change that an earlier owner made, so the base is marked stale. -/
  stale : Bool := false
  rejects : Nat := 0
  lostCommits : Nat := 0
  stops : Nat := 0
  retries : Nat := 0
  deriving DecidableEq, Repr, Hashable, Inhabited

def start (b : Bounds) : State :=
  { slots := List.replicate b.entries {} }

def State.slotOf (s : State) (entry : Nat) : Slot :=
  s.slots.getD entry {}

def State.setSlot (s : State) (entry : Nat) (f : Slot → Slot) : State :=
  { s with slots := update f entry s.slots }

def State.mapSlots (s : State) (f : Slot → Slot) : State :=
  { s with slots := s.slots.map f }

/-- How many changes the caller has made. -/
def State.called (s : State) : Nat :=
  (s.slots.filter (·.stage != .notCalled)).length

/-- The changes that pass `check`, in the order they were made. -/
def State.entriesWhere (s : State) (check : Slot → Bool) : List Nat :=
  (indexed s.slots 0).filterMap fun (entry, slot) => if check slot then some entry else none

/-! ## The rules -/

/--
The line starts its next request when an owner runs, with or without a store: the first queued
change goes when no other is with the server. A rejected change isn't queued, so it holds nothing
up.
-/
def startSends (s : State) : State :=
  if s.owner == .off || s.slots.any (·.stage == .sending) then
    s
  else
    match (List.range s.slots.length).find? (fun entry => (s.slotOf entry).stage == .queued) with
    | some entry =>
      s.setSlot entry fun slot => { slot with stage := .sending, requests := slot.requests + 1 }
    | none => s

/-- Every handle that hasn't settled ends as `outcome`. -/
def settle (outcome : Handle) (handles : List Handle) : List Handle :=
  handles.map fun handle => if handle == .pending then outcome else handle

/-- Whether a commit failed and may not have run again. A later commit waits behind it. -/
def State.commitWaits (s : State) : Bool :=
  s.slots.any fun slot => slot.commit == .held || slot.commit == .unknown

/--
The changes the base holds, in the order they were sent: the committed ones, and nothing else.
`none` once a failed commit may have run again.
-/
def baseOf (s : State) : Option (List Nat) :=
  if s.slots.any (·.commit == .unknown) then
    none
  else
    some (s.entriesWhere (·.commit == .done))

/--
What the store shows: the base with the changes it doesn't hold yet on top, in order. That is every
change that still has to be sent or that the server took. A rejected change no longer shows.
-/
def shownOf (s : State) : List Nat :=
  s.entriesWhere fun slot => slot.stage.pending || slot.stage == .sent

/-- What `pending` lists: the queued, sending and failed changes, oldest first, and no sent one. -/
def pendingOf (s : State) : List (Nat × Stage) :=
  (indexed s.slots 0).filterMap fun (entry, slot) =>
    if slot.stage.pending || slot.stage == .failed then some (entry, slot.stage) else none

def canMutate (s : State) (entry : Nat) : Bool :=
  s.owner == .attached && s.called == entry && entry < s.slots.length

/-- Whether attaching a store now is the step that `Bounds.attachesMidSend` describes. -/
def attachLeftOut (s : State) : Bool :=
  s.slots.any (·.stage == .sending) &&
    s.slots.any fun slot => slot.commit == .owed || slot.commit == .unknown

def canAttach (b : Bounds) (s : State) : Bool :=
  s.owner == .on && (b.attachesMidSend || !attachLeftOut s)

/-! ## Events -/

/-- What a test can cause. `OutboxCommitWorld.kt` has a step of the same name for each. -/
inductive Event where
  /-- The caller makes the change. Changes are made in the order of their numbers. -/
  | mutate (entry : Nat)
  /-- The server takes the change's request. -/
  | accept (entry : Nat)
  /-- The server takes the change's request, and the base's write for its commit throws. -/
  | acceptUncommitted (entry : Nat)
  /-- The server rejects the change for good (`PermanentFailure`). -/
  | reject (entry : Nat)
  /-- The caller retries a sent change whose commit just failed. -/
  | retry (entry : Nat)
  /-- Time passes after a commit failed. -/
  | tick
  /-- The owner stops. -/
  | stop
  /-- A new owner starts with the sender and no store. -/
  | start
  /-- The owner builds its optimistic store. -/
  | attach
  /-- The owner builds its store, and the base's first write for an owed commit throws. -/
  | attachUncommitted
  deriving DecidableEq, Repr, Hashable

def Event.name : Event → String
  | .mutate entry => s!"mutate{entry}"
  | .accept entry => s!"accept{entry}"
  | .acceptUncommitted entry => s!"acceptUncommitted{entry}"
  | .reject entry => s!"reject{entry}"
  | .retry entry => s!"retry{entry}"
  | .tick => "tick"
  | .stop => "stop"
  | .start => "start"
  | .attach => "attach"
  | .attachUncommitted => "attachUncommitted"

/-- Whether an event lets a waiting change go on without the caller. -/
def Event.moves : Event → Bool
  | .accept _ | .start => true
  | _ => false

/-- Every event of a world, in the order `OutboxCommitWorld.kt` declares its steps. -/
def events (b : Bounds) : List Event :=
  ((List.range b.entries).map fun entry =>
      [.mutate entry, .accept entry, .acceptUncommitted entry, .reject entry,
        .retry entry]).flatten ++
    [.tick, .stop, .start, .attach, .attachUncommitted]

/-- A slot whose commit the store attached now has to run, if no store had it before. -/
def Slot.startsCommit (owners : Nat) (slot : Slot) : Slot :=
  if slot.since == 0 then { slot with since := owners } else slot

/--
Whether a commit that is done leaves the base stale: every owner that may have run it came after
the one that made the change.
-/
def Slot.committedByAnother (slot : Slot) : Bool :=
  slot.commit == .done && decide (slot.maker < slot.since)

/-- The base is stale from now on if a commit of another owner's change is done. -/
def State.markStale (s : State) : State :=
  { s with stale := s.stale || s.slots.any Slot.committedByAnother }

/--
The change the server just took: sent, with `commit`, and its operation succeeds either way. With a
store attached, that store has the commit to run.
-/
def taken (entry : Nat) (commit : Commit) (s : State) : State :=
  (s.setSlot entry fun slot =>
    let sent :=
      { slot with
        stage := .sent
        delivered := slot.delivered + 1
        commit := commit
        handles := settle .succeeded slot.handles }
    if commit == .owed then sent else sent.startsCommit s.owners).markStale

/-- The state after `event`, or `none` when the event can't happen now. -/
def fire (b : Bounds) (s : State) : Event → Option State
  | .mutate entry =>
    if canMutate s entry then
      some
        (startSends
          (s.setSlot entry fun slot =>
            { slot with stage := .queued, handles := [.pending, .succeeded], maker := s.owners }))
    else
      none
  | .accept entry =>
    if (s.slotOf entry).stage == .sending then
      -- With a store the change is committed now, unless a commit before it failed. With none it
      -- waits for a store.
      let commit : Commit :=
        if s.owner != .attached then
          .owed
        else if s.slots.any (·.commit == .held) then
          .held
        else if s.slots.any (·.commit == .unknown) then
          .unknown
        else
          .done
      some (startSends (taken entry commit s))
    else
      none
  | .acceptUncommitted entry =>
    if (s.slotOf entry).stage == .sending && s.owner == .attached &&
        s.lostCommits < b.lostCommits && !s.commitWaits then
      let counted := { s with lostCommits := s.lostCommits + 1 }
      some (startSends (taken entry .held counted))
    else
      none
  | .reject entry =>
    if (s.slotOf entry).stage == .sending && s.rejects < b.rejects then
      let counted := { s with rejects := s.rejects + 1 }
      some
        (startSends
          (counted.setSlot entry fun slot =>
            { slot with stage := .failed, handles := settle .failed slot.handles }))
    else
      none
  | .retry entry =>
    let slot := s.slotOf entry
    if s.owner == .attached && slot.stage == .sent && slot.commit == .held &&
        s.retries < b.retries then
      -- The call succeeds and sends nothing. The docs don't say whether it runs the commit.
      let counted := { s with retries := s.retries + 1 }
      let passed :=
        counted.mapSlots fun slot =>
          if slot.commit == .held then { slot with commit := .unknown } else slot
      some (passed.setSlot entry fun slot => { slot with handles := slot.handles ++ [.succeeded] })
    else
      none
  | .tick =>
    if s.slots.any (·.commit == .held) then
      -- A commit that failed may have run again once time has moved
      let passed :=
        s.mapSlots fun slot => if slot.commit == .held then { slot with commit := .unknown } else slot
      some { passed with now := s.now + b.tick }
    else
      none
  | .stop =>
    if s.owner != .off && s.stops < b.stops then
      -- Unsettled handles are cancelled and stored changes stay. A commit that failed in this
      -- instant can't have run again.
      let stopped :=
        s.mapSlots fun slot =>
          { slot with
            stage := if slot.stage == .sending then .queued else slot.stage
            commit := if slot.commit == .held then .owed else slot.commit
            since := if slot.commit == .held then 0 else slot.since
            handles := settle .cancelled slot.handles }
      some { stopped with owner := .off, stops := s.stops + 1 }
    else
      none
  | .start =>
    if s.owner == .off then
      some (startSends { s with owner := .on, owners := s.owners + 1 })
    else
      none
  | .attach =>
    if canAttach b s then
      -- The store commits what waited for it. A change of an earlier owner leaves the base stale.
      let settled :=
        s.mapSlots fun slot =>
          if slot.commit == .owed || slot.commit == .unknown then
            { slot.startsCommit s.owners with commit := .done }
          else
            slot
      some { settled with owner := .attached }.markStale
    else
      none
  | .attachUncommitted =>
    if canAttach b s && s.lostCommits < b.lostCommits && s.slots.any (·.commit == .owed) then
      -- Every owed commit waits behind the one that failed
      let held :=
        s.mapSlots fun slot =>
          if slot.commit == .owed then { slot.startsCommit s.owners with commit := .held } else slot
      some { held with owner := .attached, lostCommits := s.lostCommits + 1 }
    else
      none

/-- The events a state offers, in the order of `events`. -/
def enabled (b : Bounds) (s : State) : List Event :=
  (events b).filter fun event => (fire b s event).isSome

/-! ## What a test sees -/

/-- A list of changes as its numbers in a row, or `-` for none. -/
def digits (changes : List Nat) : String :=
  if changes.isEmpty then "-" else String.join (changes.map toString)

def Stage.letter : Stage → String
  | .queued => "q"
  | .sending => "s"
  | .failed => "f"
  | _ => "?"

/-- How often the listener heard `entryCommitted` for a change. -/
def Commit.text : Commit → String
  | .done => "1"
  | .unknown => "?"
  | _ => "0"

def Handle.letter : Handle → String
  | .pending => "p"
  | .succeeded => "s"
  | .failed => "f"
  | .cancelled => "c"

def Owner.text : Owner → String
  | .off => "off"
  | .on => "on"
  | .attached => "att"

/--
The text `OutboxCommitWorld.observe` builds from the engine: the time and the owner, what the base
holds, whether it must be stale, what the store shows and what `pending` lists, then for each
change the requests the server got and took, its commit reports and its handles. `x` stands for a
store that isn't attached, and `?` for something the docs don't say.
-/
def observe (s : State) : String :=
  let base :=
    match baseOf s with
    | some changes => digits changes
    | none => "?"
  let stale := if s.stale then "y" else "-"
  let shows := if s.owner == .attached then digits (shownOf s) else "x"
  let pending :=
    if s.owner != .attached then
      "x"
    else
      match pendingOf s with
      | [] => "-"
      | listed => ",".intercalate (listed.map fun (entry, stage) => s!"{entry}{stage.letter}")
  let slots :=
    (indexed s.slots 0).map fun (entry, slot) =>
      s!" e{entry}=r{slot.requests}/{slot.delivered} c{slot.commit.text} h" ++
        String.join (slot.handles.map Handle.letter)
  s!"t={s.now} {s.owner.text} base={base} stale={stale} shows={shows} pending={pending}" ++
    String.join slots

/-! ## What must hold -/

/--
Whether a change is committed while one sent before it isn't. Commits run in the order of the
sends, and a later one waits behind a failed one.
-/
def committedOutOfOrder : List Slot → Bool
  | [] => false
  | slot :: rest =>
    (slot.stage == .sent && slot.commit != .done && rest.any (·.commit == .done)) ||
      committedOutOfOrder rest

/--
What must hold in every state:

* The server took a change once if it's sent, and never otherwise.
* A change has a commit to speak of exactly when it's sent.
* One request is with the server at most, and none while no owner runs.
* With a store attached, no change waits for one.
* No change is committed ahead of one that was sent before it.
* Every change in the base still shows.
-/
def State.sound (s : State) : Bool :=
  s.slots.all (fun slot =>
    slot.delivered == (if slot.stage == .sent then 1 else 0) &&
      ((slot.commit == .notSent) == (slot.stage != .sent))) &&
    (s.slots.filter (·.stage == .sending)).length ≤ 1 &&
    (s.owner != .off || !s.slots.any (·.stage == .sending)) &&
    !(s.owner == .attached && s.slots.any (·.commit == .owed)) &&
    !committedOutOfOrder s.slots &&
    (match baseOf s with
    | some changes => changes.all (shownOf s).contains
    | none => true)

/-- Whether a change still has to be sent and nothing but the caller would move it. -/
def stuck (b : Bounds) (s : State) : Bool :=
  s.slots.any (·.stage.pending) && !(enabled b s).any Event.moves

/--
What must hold once no event is left: a store is attached, every change is sent or was rejected,
every handle has settled, and no commit is known to be missing.
-/
def State.rightAtRest (s : State) : Bool :=
  s.owner == .attached &&
    s.slots.all fun slot =>
      (slot.stage == .sent || slot.stage == .failed) && !slot.handles.contains .pending &&
        slot.commit != .owed && slot.commit != .held

/-- The whole check of one state. -/
def restful (b : Bounds) (s : State) : Bool :=
  s.sound && !stuck b s && (!(enabled b s).isEmpty || s.rightAtRest)

/-! ## Schedules -/

/-- The state after the events of a schedule, in order, or `none` when one of them can't happen. -/
def after (b : Bounds) : List Event → State → Option State
  | [], s => some s
  | event :: rest, s =>
    match fire b s event with
    | some next => after b rest next
    | none => none

/-- Whether a schedule runs and ends in a state that passes `check`. -/
def leads (b : Bounds) (schedule : List Event) (check : State → Bool) : Bool :=
  match after b schedule (start b) with
  | some s => check s
  | none => false

end DataCore.OutboxCommit
