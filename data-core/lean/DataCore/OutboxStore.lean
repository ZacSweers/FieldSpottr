-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Lists

/-!
# A model of an outbox whose owner restarts and whose store can fail

What a caller of an outbox can rely on when the owner stops and a new one starts, when the handle
attaches late, and when the store fails an insert or the write that marks an entry committed. This
file states those rules as a state machine: a `State`, and the `Event`s a test can cause.

The rules come from `data-core/README.md` and the KDoc of the public outbox API. None comes from
the engine's code, and the state holds only what a caller can see: the owner, each entry's row in
the caller's store, how often its change was applied and reverted, the requests the server got, how
often its commit was reported, its handles and the time. The model has no drain, no timer and no
map of the engine's.

Each event is a call or something the outside does, and the Kotlin `OutboxStoreWorld` has a step of
the same name for each. After an event the rules leave one outcome, so `fire` returns the one next
state.

Where the docs are silent the model shows a `?` or has no event:

* After a stop cut a send off, the entry's row and its failed sends have no known value until it
  sends again, and it can't fail for now or be discarded meanwhile.
* A commit that failed runs again after a backoff whose length the docs don't give. Once time has
  moved, the entry's row and its commit report have no known value until a handle attaches again.
* `operation(id)` for a sent or discarded entry has no known outcome. Its handle still settles,
  which the Kotlin world checks once no step is left.
* A retry delay the store failed to write has no event. The docs give its entry a time it can't
  send before and none it must send by.

The model doesn't say that a failed commit ever runs again under the same owner. The docs give its
backoff no length, so no event stands for "the commit has run again by now", and a state with such
a commit still unknown counts as at rest. The Kotlin world checks an hour later, with a bound of
its own that the owner hasn't confirmed.

Two outcomes ask for more than a public sentence says, and each waits for the owner's word:

* With a handle attached and nothing failing, an entry is committed in the step in which the
  server takes it. The README says only that a sent entry "can still wait for its local commit".
* A commit that failed hasn't run again in the same instant. The `Outbox` KDoc says it "retries
  locally with backoff" and gives the backoff no least length.

What the model leaves out: the failure handlers, the listener's send reports and the scheduler,
which the Kotlin world checks by itself, a store that fails the write of a sent or failed status,
the network, reject keys, superseding entries and more than one line.
-/

namespace DataCore.OutboxStore

/-! ## A world's bounds and the design -/

/--
One rule as a switch. The default is the rule. `false` is what the engine does today, kept so the
build shows what that behavior breaks. The owner hasn't decided which side changes.
-/
structure Design where
  /--
  A handle settles the entries that wait for it as it attaches (`OutboxEntry.isOwed`). When false,
  a handle that attaches while a request is with the server settles them when that request ends.
  -/
  settlesAtAttach : Bool := true

/-- How much a world may do in one schedule, and the retry policy it runs under. -/
structure Bounds where
  /-- How many entries the caller enqueues, all on one line. -/
  entries : Nat
  /-- The policy's limit on the sends of one entry, the first included. -/
  maxAttempts : Nat := 3
  /-- The wait the policy asks for after a failed send, in seconds. -/
  delay : Nat := 10
  /-- How far one `tick` moves time at most. A shorter tick stops in the middle of a wait. -/
  tick : Nat := 10
  /-- How many sends may fail for now. -/
  fails : Nat := 0
  /-- How many sends the server may reject for good. -/
  rejects : Nat := 0
  /-- How many enqueues may have their insert throw. -/
  lostInserts : Nat := 0
  /-- How many enqueues may have their apply throw. -/
  lostApplies : Nat := 0
  /-- How many attaches may have the store fail to mark an owed entry committed. -/
  lostCommits : Nat := 0
  /-- How often the owner may stop. A new owner can always start. -/
  stops : Nat := 0
  /-- How many failed entries the caller may requeue with `retry`. -/
  retries : Nat := 0
  /-- How many entries the caller may discard while they wait or after they failed. -/
  discards : Nat := 0
  /-- How many times the caller may ask a later owner's handle for an entry's operation by id. -/
  reattaches : Nat := 0
  /--
  Whether a handle may attach while a request is with the server and an entry waits for its commit
  or its revert. The rule says the handle settles that entry as it attaches. The engine settles it
  when the request ends, and the owner hasn't decided which side changes. Until then the worlds
  that the Kotlin test replays leave the step out.
  -/
  attachesMidSend : Bool := false

/-! ## State -/

/-- Where an entry is. A `queued` or `sending` entry still has to be sent. -/
inductive Stage where
  /-- The caller hasn't enqueued it yet. -/
  | notCalled
  /-- Its insert or its apply threw, so nothing of it is stored. -/
  | dropped
  /-- Stored and not sending: it waits for its turn, for an owner or for its backoff to end. -/
  | queued
  /-- Its request is with the server. -/
  | sending
  /-- Failed for good. Only `retry` or `discard` moves it. -/
  | failed
  | sent
  | discarded
  deriving DecidableEq, Repr, Hashable

def Stage.pending : Stage → Bool
  | .queued | .sending => true
  | _ => false

/-- Where a sent entry's commit stands. -/
inductive Commit where
  /-- The entry isn't sent. -/
  | notSent
  /-- It was sent with no handle attached, so it waits for one. -/
  | owed
  /-- A handle committed it: the store no longer lists it and the listener heard of it once. -/
  | done
  /-- Its commit failed at this instant, or waits behind one that did. It isn't committed. -/
  | held
  /-- Its commit failed, or waits behind one that did, and time has moved since. -/
  | unknown
  deriving DecidableEq, Repr, Hashable

/-- What a handle shows. `unknown` is a handle the docs say nothing about. -/
inductive Handle where
  | pending
  | succeeded
  | failed
  | cancelled
  | unknown
  deriving DecidableEq, Repr, Hashable

/-- Whether an owner runs, and whether its repository has attached the outbox's handle. -/
inductive Owner where
  /-- No owner runs. Nothing sends. -/
  | off
  /-- An owner runs with the sender only, like a background drain. -/
  | on
  /-- An owner runs and its handle is attached. -/
  | attached
  deriving DecidableEq, Repr, Hashable

/-- One entry, as its caller sees it. -/
structure Slot where
  stage : Stage := .notCalled
  /-- Failed sends since the enqueue or the last requeue (`OutboxEntry.attempts`). -/
  attempts : Nat := 0
  /-- False once a stop cut one of its sends off, until a `retry` resets the count. -/
  attemptsKnown : Bool := true
  /-- When its backoff ends (`OutboxEntry.retryAt`), or `none` while it has none. -/
  wait : Option Nat := none
  /-- How often its change was applied and reverted. -/
  applied : Nat := 0
  reverted : Nat := 0
  /-- The requests the server got for it, and how many of them the server took. -/
  requests : Nat := 0
  delivered : Nat := 0
  commit : Commit := .notSent
  /--
  The handles its caller holds, in the order the calls returned them: the operation of `enqueue`,
  its `stored` handle, then one for each `retry`, `discard` and `operation(id)`.
  -/
  handles : List Handle := []
  /-- A stop cut its send off, and it hasn't been sent again. -/
  cutOff : Bool := false
  /-- It failed for good with no handle attached, so its revert waits for one. -/
  revertOwed : Bool := false
  /-- Its apply threw, so the one apply call left no change in place. -/
  unapplied : Bool := false
  deriving DecidableEq, Repr, Hashable, Inhabited

structure State where
  owner : Owner := .attached
  /-- How many owners have started, the running one included. -/
  owners : Nat := 1
  /-- Seconds since the start. -/
  now : Nat := 0
  slots : List Slot
  fails : Nat := 0
  rejects : Nat := 0
  lostInserts : Nat := 0
  lostApplies : Nat := 0
  lostCommits : Nat := 0
  stops : Nat := 0
  retries : Nat := 0
  discards : Nat := 0
  reattaches : Nat := 0
  deriving DecidableEq, Repr, Hashable, Inhabited

def start (b : Bounds) : State :=
  { slots := List.replicate b.entries {} }

def State.slotOf (s : State) (entry : Nat) : Slot :=
  s.slots.getD entry {}

def State.setSlot (s : State) (entry : Nat) (f : Slot → Slot) : State :=
  { s with slots := update f entry s.slots }

def State.mapSlots (s : State) (f : Slot → Slot) : State :=
  { s with slots := s.slots.map f }

/-- Whether `entry` sits out a backoff that hasn't ended. -/
def State.waits (s : State) (entry : Nat) : Bool :=
  let slot := s.slotOf entry
  slot.stage == .queued &&
    match slot.wait with
    | some time => decide (s.now < time)
    | none => false

/-- The earliest backoff that hasn't ended, or `none` when no entry waits one out. -/
def nextDeadline (s : State) : Option Nat :=
  ((List.range s.slots.length).filterMap fun entry =>
      if s.waits entry then (s.slotOf entry).wait else none).min?

/-- How many entries the caller has enqueued, the dropped ones included. -/
def State.called (s : State) : Nat :=
  (s.slots.filter (·.stage != .notCalled)).length

/-! ## The rules -/

/--
The line starts its next request when an owner runs. It sends one entry at a time, in the order the
entries were enqueued, so its next entry is the first one that is queued. That entry goes when no
other is with the server and its backoff has ended, with or without a handle. A stored backoff
counts for a new owner as it did for the old one. A failed entry isn't queued, so it holds nothing
up.
-/
def startSends (s : State) : State :=
  if s.owner == .off || s.slots.any (·.stage == .sending) then
    s
  else
    match (List.range s.slots.length).find? (fun entry => (s.slotOf entry).stage == .queued) with
    | some entry =>
      if s.waits entry then
        s
      else
        s.setSlot entry fun slot =>
          { slot with stage := .sending, requests := slot.requests + 1, wait := none, cutOff := false }
    | none => s

/-- Every handle that hasn't settled ends as `outcome`. -/
def settle (outcome : Handle) (handles : List Handle) : List Handle :=
  handles.map fun handle => if handle == .pending then outcome else handle

/--
What an attaching handle does for an entry that waited for one: an owed revert runs, and an entry
that was sent without a handle is committed. It also finishes a commit that failed before.
-/
def Slot.settleOwed (slot : Slot) : Slot :=
  let undone :=
    if slot.revertOwed then
      { slot with reverted := slot.reverted + 1, revertOwed := false }
    else
      slot
  if undone.commit == .owed || undone.commit == .unknown then
    { undone with commit := .done }
  else
    undone

/-- `settleOwed` for the entries that still wait for a handle, as the engine runs it late. -/
def Slot.settleLate (slot : Slot) : Slot :=
  if slot.revertOwed || slot.commit == .owed || slot.commit == .unknown then
    slot.settleOwed
  else
    slot

/--
Under the design that settles late, a request that ends while a handle is attached settles what
still waits for the handle. Under the rule nothing waits then, so this changes nothing.
-/
def lateSettle (d : Design) (s : State) : State :=
  if !d.settlesAtAttach && s.owner == .attached then s.mapSlots Slot.settleLate else s

/--
The entry fails for good. With a handle attached its change is reverted and its handles fail. With
none the revert waits for a handle, and no handle is left to fail, since a stop cancelled them.
-/
def failForGood (entry : Nat) (s : State) : State :=
  s.setSlot entry fun slot =>
    if s.owner == .attached then
      { slot with
        stage := .failed
        wait := none
        reverted := slot.reverted + 1
        handles := settle .failed slot.handles }
    else
      { slot with stage := .failed, wait := none, revertOwed := true }

/-- Whether the caller can enqueue `entry` now: a handle is attached and it's the next one. -/
def canEnqueue (s : State) (entry : Nat) : Bool :=
  s.owner == .attached && s.called == entry && entry < s.slots.length

/-- Whether attaching a handle now is the step that `Bounds.attachesMidSend` describes. -/
def attachLeftOut (s : State) : Bool :=
  s.slots.any (·.stage == .sending) &&
    s.slots.any fun slot => slot.revertOwed || slot.commit == .owed || slot.commit == .unknown

def canAttach (b : Bounds) (s : State) : Bool :=
  s.owner == .on && (b.attachesMidSend || !attachLeftOut s)

/-! ## Events -/

/-- What a test can cause. `OutboxStoreWorld.kt` has a step of the same name for each. -/
inductive Event where
  /-- The caller enqueues the entry. Entries are enqueued in the order of their numbers. -/
  | enqueue (entry : Nat)
  /-- The caller enqueues the entry and the store's insert throws. -/
  | enqueueLost (entry : Nat)
  /-- The caller enqueues the entry and its apply throws. -/
  | enqueueUnapplied (entry : Nat)
  /-- The server takes the entry's request. -/
  | accept (entry : Nat)
  /-- The entry's request fails in a way that a later one may not. -/
  | fail (entry : Nat)
  /-- The server rejects the entry for good (`PermanentFailure`). -/
  | reject (entry : Nat)
  /-- The caller retries the failed entry. -/
  | retry (entry : Nat)
  /-- The caller discards the entry. -/
  | discard (entry : Nat)
  /-- The caller asks a later owner's handle for the entry's operation by id. -/
  | reattach (entry : Nat)
  /-- Time passes: up to the next deadline, and no further than the world's tick. -/
  | tick
  /-- The owner stops. -/
  | stop
  /-- A new owner starts with the sender and no handle. -/
  | start
  /-- The owner's repository attaches its handle. -/
  | attach
  /-- The handle attaches, and the store fails the first write that marks an entry committed. -/
  | attachUncommitted
  deriving DecidableEq, Repr, Hashable

def Event.name : Event → String
  | .enqueue entry => s!"enqueue{entry}"
  | .enqueueLost entry => s!"enqueueLost{entry}"
  | .enqueueUnapplied entry => s!"enqueueUnapplied{entry}"
  | .accept entry => s!"accept{entry}"
  | .fail entry => s!"fail{entry}"
  | .reject entry => s!"reject{entry}"
  | .retry entry => s!"retry{entry}"
  | .discard entry => s!"discard{entry}"
  | .reattach entry => s!"reattach{entry}"
  | .tick => "tick"
  | .stop => "stop"
  | .start => "start"
  | .attach => "attach"
  | .attachUncommitted => "attachUncommitted"

/--
Whether an event lets a waiting entry go on without the caller: the server takes a request, a
backoff ends or an owner starts.
-/
def Event.moves : Event → Bool
  | .accept _ | .tick | .start => true
  | _ => false

/-- Every event of a world, in the order `OutboxStoreWorld.kt` declares its steps. -/
def events (b : Bounds) : List Event :=
  ((List.range b.entries).map fun entry =>
      [.enqueue entry, .enqueueLost entry, .enqueueUnapplied entry, .accept entry, .fail entry,
        .reject entry, .retry entry, .discard entry, .reattach entry]).flatten ++
    [.tick, .stop, .start, .attach, .attachUncommitted]

/-- The state after `event`, or `none` when the event can't happen now. -/
def fire (d : Design) (b : Bounds) (s : State) : Event → Option State
  | .enqueue entry =>
    if canEnqueue s entry then
      some
        (startSends
          (s.setSlot entry fun slot =>
            { slot with
              stage := .queued, applied := slot.applied + 1, handles := [.pending, .succeeded] }))
    else
      none
  | .enqueueLost entry =>
    if canEnqueue s entry && s.lostInserts < b.lostInserts then
      -- Nothing is stored, the change is undone and both handles fail
      let counted := { s with lostInserts := s.lostInserts + 1 }
      some
        (counted.setSlot entry fun slot =>
          { slot with
            stage := .dropped
            applied := slot.applied + 1
            reverted := slot.reverted + 1
            handles := [.failed, .failed] })
    else
      none
  | .enqueueUnapplied entry =>
    if canEnqueue s entry && s.lostApplies < b.lostApplies then
      -- Nothing is stored and nothing is reverted, since the apply made no change
      let counted := { s with lostApplies := s.lostApplies + 1 }
      some
        (counted.setSlot entry fun slot =>
          { slot with
            stage := .dropped
            applied := slot.applied + 1
            unapplied := true
            handles := [.failed, .failed] })
    else
      none
  | .accept entry =>
    if (s.slotOf entry).stage == .sending then
      let settled := lateSettle d s
      -- With a handle the entry is committed now, unless a commit before it failed. With none it
      -- waits for a handle.
      let commit : Commit :=
        if settled.owner != .attached then
          .owed
        else if settled.slots.any (·.commit == .held) then
          .held
        else if settled.slots.any (·.commit == .unknown) then
          .unknown
        else
          .done
      some
        (startSends
          (settled.setSlot entry fun slot =>
            { slot with
              stage := .sent
              delivered := slot.delivered + 1
              commit := commit
              handles := settle .succeeded slot.handles }))
    else
      none
  | .fail entry =>
    let slot := s.slotOf entry
    if slot.stage == .sending && s.fails < b.fails && slot.attemptsKnown then
      let counted := lateSettle d { s with fails := s.fails + 1 }
      let attempts := slot.attempts + 1
      let noted := counted.setSlot entry fun slot => { slot with attempts := attempts }
      if b.maxAttempts ≤ attempts then
        some (startSends (failForGood entry noted))
      else
        some
          (startSends
            (noted.setSlot entry fun slot =>
              { slot with stage := .queued, wait := some (s.now + b.delay) }))
    else
      none
  | .reject entry =>
    if (s.slotOf entry).stage == .sending && s.rejects < b.rejects then
      let counted := lateSettle d { s with rejects := s.rejects + 1 }
      let noted := counted.setSlot entry fun slot => { slot with attempts := slot.attempts + 1 }
      some (startSends (failForGood entry noted))
    else
      none
  | .retry entry =>
    if s.owner == .attached && (s.slotOf entry).stage == .failed && s.retries < b.retries then
      -- Back in line with no failed sends, a new handle, and its change applied again. The
      -- handles that failed stay failed.
      let counted := { s with retries := s.retries + 1 }
      some
        (startSends
          (counted.setSlot entry fun slot =>
            { slot with
              stage := .queued
              attempts := 0
              attemptsKnown := true
              applied := slot.applied + 1
              handles := slot.handles ++ [.pending] }))
    else
      none
  | .discard entry =>
    let slot := s.slotOf entry
    if s.owner == .attached && s.discards < b.discards && !slot.cutOff &&
        (slot.stage == .failed || slot.stage == .queued) then
      let counted := { s with discards := s.discards + 1 }
      some
        (startSends
          (counted.setSlot entry fun slot =>
            -- A waiting entry's change is undone. A failed entry's already is.
            let reverted := if slot.stage == .queued then slot.reverted + 1 else slot.reverted
            { slot with
              stage := .discarded
              wait := none
              reverted := reverted
              handles := settle .cancelled slot.handles ++ [.succeeded] }))
    else
      none
  | .reattach entry =>
    if s.owner == .attached && s.owners > 1 && s.reattaches < b.reattaches && entry < s.called then
      let handle : Handle :=
        match (s.slotOf entry).stage with
        | .queued | .sending => .pending
        | .failed => .failed
        | .dropped => .cancelled
        | _ => .unknown
      let counted := { s with reattaches := s.reattaches + 1 }
      some (counted.setSlot entry fun slot => { slot with handles := slot.handles ++ [handle] })
    else
      none
  | .tick =>
    -- A commit that failed may have run again once time has moved
    let passed :=
      s.mapSlots fun slot => if slot.commit == .held then { slot with commit := .unknown } else slot
    match nextDeadline s with
    | some deadline => some (startSends { passed with now := min deadline (s.now + b.tick) })
    | none =>
      if s.slots.any (·.commit == .held) then
        some { passed with now := s.now + b.tick }
      else
        none
  | .stop =>
    if s.owner != .off && s.stops < b.stops then
      -- Unsettled handles are cancelled and stored entries stay. A send in flight is cut off. A
      -- commit that failed in this instant can't have run again.
      let stopped :=
        s.mapSlots fun slot =>
          let cut :=
            if slot.stage == .sending then
              { slot with stage := .queued, cutOff := true, attemptsKnown := false }
            else
              slot
          let commit := if cut.commit == .held then Commit.owed else cut.commit
          { cut with commit := commit, handles := settle .cancelled cut.handles }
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
      if d.settlesAtAttach || !s.slots.any (·.stage == .sending) then
        let settled := s.mapSlots Slot.settleOwed
        some { settled with owner := .attached }
      else
        some { s with owner := .attached }
    else
      none
  | .attachUncommitted =>
    if canAttach b s && s.lostCommits < b.lostCommits && s.slots.any (·.commit == .owed) &&
        !s.slots.any (·.revertOwed) then
      -- Every owed commit waits behind the one that failed
      let held :=
        s.mapSlots fun slot => if slot.commit == .owed then { slot with commit := .held } else slot
      some { held with owner := .attached, lostCommits := s.lostCommits + 1 }
    else
      none

/-- The events a state offers, in the order of `events`. -/
def enabled (d : Design) (b : Bounds) (s : State) : List Event :=
  (events b).filter fun event => (fire d b s event).isSome

/-! ## What a test sees -/

/--
An entry's row in the caller's store: `-` when it isn't listed, `d` when it's sent and not
committed, and `?` where the docs don't say.
-/
def rowText (s : State) (entry : Nat) : String :=
  let slot := s.slotOf entry
  if slot.cutOff || slot.commit == .unknown then
    "?"
  else
    let attempts := if slot.attemptsKnown then toString slot.attempts else "?"
    match slot.stage with
    | .queued =>
      let deadline :=
        match slot.wait with
        | some time => if s.waits entry then s!"@{time}" else ""
        | none => ""
      s!"q{attempts}{deadline}"
    | .sending => s!"s{attempts}"
    | .failed => s!"f{attempts}"
    | .sent => if slot.commit == .done then "-" else "d"
    | _ => "-"

/-- How often the listener heard `entryCommitted` for an entry. -/
def Commit.text : Commit → String
  | .done => "1"
  | .unknown => "?"
  | _ => "0"

def Handle.letter : Handle → String
  | .pending => "p"
  | .succeeded => "s"
  | .failed => "f"
  | .cancelled => "c"
  | .unknown => "?"

def Owner.text : Owner → String
  | .off => "off"
  | .on => "on"
  | .attached => "att"

/--
`DataScope.Factory.backlog`: `empty` while no owner runs or nothing is left to send, `ready` while
the first entry in line can send or is sending, and its deadline while it sits out a backoff.
-/
def backlogText (s : State) : String :=
  if s.owner == .off then
    "empty"
  else
    match (List.range s.slots.length).find? (fun entry => (s.slotOf entry).stage.pending) with
    | some entry =>
      if s.waits entry then
        match (s.slotOf entry).wait with
        | some time => s!"wait@{time}"
        | none => "ready"
      else
        "ready"
    | none => "empty"

/--
The text `OutboxStoreWorld.observe` builds from the engine: the time, the owner and the backlog,
then for each entry its row, the requests the server got and took, the apply and revert calls, its
commit reports and its handles. A `?` stands for something the docs don't say.
-/
def observe (s : State) : String :=
  let slots :=
    (indexed s.slots 0).map fun (entry, slot) =>
      s!" e{entry}={rowText s entry} r{slot.requests}/{slot.delivered} " ++
        s!"a{slot.applied}/{slot.reverted} c{slot.commit.text} h" ++
        String.join (slot.handles.map Handle.letter)
  s!"t={s.now} {s.owner.text} {backlogText s}" ++ String.join slots

/-! ## What must hold -/

/-- Whether an entry's change is in place where it shouldn't be, or missing where it should be. -/
def Slot.unbalanced (slot : Slot) : Bool :=
  let kept := if slot.stage.pending || slot.stage == .sent || slot.revertOwed then 1 else 0
  let thrown := if slot.unapplied then 1 else 0
  slot.applied != slot.reverted + kept + thrown

/-- Whether a handle is attached and an entry still waits for one. -/
def State.owesWhileAttached (s : State) : Bool :=
  s.owner == .attached && s.slots.any fun slot => slot.revertOwed || slot.commit == .owed

/--
What must hold in every state:

* An entry's change is in place while the entry still has to be sent, once the server took it, and
  while its revert waits for a handle. It isn't once the entry failed or was discarded.
* The server took an entry once if it's sent, and never otherwise.
* An entry has a commit to speak of exactly when it's sent.
* One request is with the server at most, and none while no owner runs.
* With a handle attached, no entry waits for one.
-/
def State.sound (s : State) : Bool :=
  s.slots.all (fun slot =>
    !slot.unbalanced && slot.delivered == (if slot.stage == .sent then 1 else 0) &&
      ((slot.commit == .notSent) == (slot.stage != .sent))) &&
    (s.slots.filter (·.stage == .sending)).length ≤ 1 &&
    (s.owner != .off || !s.slots.any (·.stage == .sending)) &&
    !s.owesWhileAttached

/-- Whether some entry still has to be sent. -/
def State.pending (s : State) : Bool :=
  s.slots.any (·.stage.pending)

/-- Whether an entry still has to be sent and nothing but the caller would move it. -/
def stuck (d : Design) (b : Bounds) (s : State) : Bool :=
  s.pending && !(enabled d b s).any Event.moves

/--
What must hold once no event is left: a handle is attached, every entry was dropped or is sent,
failed or discarded, every handle the docs speak of has settled, and nothing waits for a handle.
-/
def State.rightAtRest (s : State) : Bool :=
  s.owner == .attached &&
    s.slots.all fun slot =>
      (slot.stage == .dropped || slot.stage == .sent || slot.stage == .failed ||
        slot.stage == .discarded) && !slot.handles.contains .pending && !slot.revertOwed &&
        slot.commit != .owed && slot.commit != .held

/-- The whole check of one state. -/
def restful (d : Design) (b : Bounds) (s : State) : Bool :=
  s.sound && !stuck d b s && (!(enabled d b s).isEmpty || s.rightAtRest)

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

end DataCore.OutboxStore
