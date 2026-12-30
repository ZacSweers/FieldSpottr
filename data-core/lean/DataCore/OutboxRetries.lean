-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Lists

/-!
# A model of an outbox's failed sends

What a caller of an outbox can rely on when a send fails. The entry waits and sends again, or it
fails for good, and the caller can retry or discard it. This file states those rules as a state
machine: a `State`, and the `Event`s a test can cause.

The rules come from `data-core/README.md`, the KDoc of the public outbox API and the owner's
answers. None comes from the engine's code, and the state holds only what a caller can see: each
entry's row, how often its change was applied and reverted, the requests the server got, its
handles, the network and the time. The model has no drain, no timer and no map of the engine's.

Each event is a call or something the outside does, and the Kotlin `OutboxRetryWorld` has a step of
the same name for each. After an event the rules leave one outcome, so `fire` returns the one next
state. `startSends` is where the rules say which entries go to the server next.

Where the docs are silent the model has no event, or shows only what they still say:

* A send in flight can't fail for now while a newer superseding entry waits behind it. The docs
  don't say which of the two goes next.
* An entry that a newer one superseded shows the reverts it had before with a `+`. The docs don't
  say whether one more runs, and they allow no more than that.
* The handles from before a `retry` that ended a wait show `?`. Once no event is left they show
  `!`: the docs name no outcome for them, and every handle has settled by then.

What the model leaves out: the failure handlers, the listener, the scheduler and the retry policy's
calls, which the Kotlin world checks by itself, a store that fails, an owner that stops, replies,
and `OutboxOrdering.Concurrent`.
-/

namespace DataCore.OutboxRetries

/-! ## A world's entries, its policy and the design -/

/-- One entry a schedule may enqueue. -/
structure Spec where
  /-- The line it queues on. `OutboxRetryWorld.kt` gives line 2 the key `k2`. -/
  line : Nat := 0
  /-- `OutboxOrdering.Supersede` when true. -/
  supersedes : Bool := false
  /-- Its reject key, or `none` for an entry without one. -/
  rejectKey : Option Nat := none
  deriving DecidableEq, Repr, Hashable, Inhabited

/--
The two rules the owner settled, each as a switch. The defaults are the rules. Each `false` is what
the engine did before, kept so the build shows what that behavior breaks.
-/
structure Design where
  /--
  A send that fails for now while the network is down costs no attempt and starts no wait. When
  false it counts as a failed send and waits like one made while the network is up.
  -/
  offlineFailureIsFree : Bool := true
  /--
  `retry` on a failed entry applies its change again. When false the entry is requeued with its
  change still reverted.
  -/
  retryAppliesAgain : Bool := true

/-- How much a world may do in one schedule, and the retry policy it runs under. -/
structure Bounds where
  /-- The entries, enqueued in this order. -/
  entries : List Spec
  /-- The policy's limit on the sends of one entry, the first included. -/
  maxAttempts : Nat := 3
  /-- The wait the policy asks for after a failed send, in seconds. -/
  delay : Nat := 10
  /-- The policy's cap on a wait, or `none` for no cap. -/
  maxDelay : Option Nat := none
  /-- How far one `tick` moves time at most. A shorter tick stops in the middle of a wait. -/
  tick : Nat := 10
  /-- How many sends may fail for now while the network is up. -/
  fails : Nat := 0
  /-- How many sends the server may reject for good, with the network up or down. -/
  rejects : Nat := 0
  /-- How many times the network may drop. -/
  drops : Nat := 0
  /-- How many sends may fail for now while the network is down. -/
  offlineFails : Nat := 0
  /-- How many waits the caller may end with `retry`. -/
  retriesOfWaits : Nat := 0
  /-- How many failed entries the caller may requeue with `retry`. -/
  retriesOfFailed : Nat := 0
  /-- How many entries the caller may discard while they wait or after they failed. -/
  discards : Nat := 0
  /-- How many times the caller may call `discard` on an entry whose send is in flight. -/
  discardsInFlight : Nat := 0
  /-- Whether the network is up at the start. -/
  online : Bool := true
  /--
  Whether a superseding entry may be enqueued while the waiting entry before it had another entry
  stored behind it during a send, or is one that `retry` requeued after it failed. The rule says
  the new entry discards the waiting one. The engine keeps it in both cases, and the owner hasn't
  decided which side changes. Until then the worlds that the Kotlin test replays leave the step
  out.
  -/
  takesTheOpenStep : Bool := false

/-- An entry on line 0 that waits behind the ones before it. -/
def plain : Spec := {}

/-- An entry on line 0 that supersedes a waiting one before it. -/
def superseding : Spec := { supersedes := true }

/-- An entry on `line` with the reject key 0. -/
def rejecting (line : Nat) : Spec := { line := line, rejectKey := some 0 }

def specOf (b : Bounds) (entry : Nat) : Spec :=
  b.entries.getD entry {}

/-- How many lines the entries use. Lines count from 0. -/
def lineCount (b : Bounds) : Nat :=
  (b.entries.map (·.line + 1)).foldl max 0

/-- The entries on a line, in the order they're enqueued. -/
def onLine (b : Bounds) (line : Nat) : List Nat :=
  (List.range b.entries.length).filter fun entry => (specOf b entry).line == line

/-- How long an entry waits after a failed send: what the policy asks for, up to its cap. -/
def waitOf (b : Bounds) : Nat :=
  match b.maxDelay with
  | some cap => min b.delay cap
  | none => b.delay

/-! ## State -/

/-- Where an entry is. A `queued` or `sending` entry still has to be sent. -/
inductive Stage where
  /-- The caller hasn't enqueued it yet. -/
  | notCalled
  /-- Its reject key turned the call away. -/
  | turnedAway
  /-- Stored and not sending: it waits for its line, for the network or for its backoff to end. -/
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

/-- What a handle shows. `unknown` is a handle the docs say nothing about. -/
inductive Handle where
  | pending
  | succeeded
  | failed
  | cancelled
  | unknown
  deriving DecidableEq, Repr, Hashable

/--
What happened to an entry that no later state shows. No rule reads these. They let a cover in
`OutboxRetriesGraph.lean` name a history and count only the states that have it.
-/
structure Notes where
  /-- Its last allowed send failed for now, so it ran out of attempts. -/
  ranOut : Bool := false
  /-- Its send threw a `PermanentFailure` while the network was down. -/
  rejectedOffline : Bool := false
  /-- `retry` requeued it while the network was down. -/
  retriedOffline : Bool := false
  /-- A `discard` of it failed, since its send was in flight. -/
  discardRefused : Bool := false
  /-- It sat out a backoff when the caller discarded it. -/
  discardedInBackoff : Bool := false
  /-- It had failed when the caller discarded it. -/
  discardedFailed : Bool := false
  /-- It sat out a backoff when a newer entry superseded it. -/
  supersededInBackoff : Bool := false
  /-- It was enqueued with a failed entry before it on its line. -/
  arrivedBehindFailed : Bool := false
  /-- A failed entry held the reject key that turned it away. -/
  turnedAwayByFailed : Bool := false
  deriving DecidableEq, Repr, Hashable, Inhabited

/-- One entry, as its caller sees it. -/
structure Slot where
  stage : Stage := .notCalled
  /-- Failed sends since the enqueue or the last requeue (`OutboxEntry.attempts`). -/
  attempts : Nat := 0
  /-- When its backoff ends (`OutboxEntry.retryAt`), or `none` while it has none. -/
  wait : Option Nat := none
  /-- How often its change was applied and reverted. -/
  applied : Nat := 0
  reverted : Nat := 0
  /-- The requests the server got for it, and how many of them the server took. -/
  requests : Nat := 0
  delivered : Nat := 0
  /--
  The handles its caller holds, in the order the calls returned them: the operation of `enqueue`,
  its `stored` handle, then one for each `retry` and `discard`.
  -/
  handles : List Handle := []
  /-- A newer entry on its line discarded it. -/
  superseded : Bool := false
  /-- A newer superseding entry was stored behind it during one of its sends. -/
  passedOver : Bool := false
  /--
  Its failed sends that the rules count, since the enqueue or the requeue: the ones that came back
  while the network was up, and a rejection.
  -/
  counted : Nat := 0
  /-- One of its sends failed for now while the network was down. -/
  failedOffline : Bool := false
  /-- `retry` requeued it after it failed. -/
  requeued : Bool := false
  notes : Notes := {}
  deriving DecidableEq, Repr, Hashable, Inhabited

structure State where
  online : Bool
  /-- Seconds since the start. -/
  now : Nat := 0
  slots : List Slot
  fails : Nat := 0
  rejects : Nat := 0
  drops : Nat := 0
  offlineFails : Nat := 0
  retriesOfWaits : Nat := 0
  retriesOfFailed : Nat := 0
  discards : Nat := 0
  discardsInFlight : Nat := 0
  deriving DecidableEq, Repr, Hashable, Inhabited

def start (b : Bounds) : State :=
  { online := b.online, slots := b.entries.map fun _ => {} }

def State.slotOf (s : State) (entry : Nat) : Slot :=
  s.slots.getD entry {}

def State.setSlot (s : State) (entry : Nat) (f : Slot → Slot) : State :=
  { s with slots := update f entry s.slots }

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

/-! ## The rules -/

/--
Every line that can send starts its next request. A line sends one entry at a time, in the order
the entries were enqueued, so its next entry is the first one that is queued. That entry goes when
the network is up, no other entry of the line is with the server, and its backoff has ended. A
failed entry isn't queued, so it holds nothing up.
-/
def startSends (b : Bounds) (s : State) : State :=
  if !s.online then
    s
  else
    (List.range (lineCount b)).foldl
      (fun s line =>
        let here := onLine b line
        if here.any (fun entry => (s.slotOf entry).stage == .sending) then
          s
        else
          match here.find? (fun entry => (s.slotOf entry).stage == .queued) with
          | some entry =>
            if s.waits entry then
              s
            else
              s.setSlot entry fun slot =>
                { slot with stage := .sending, requests := slot.requests + 1, wait := none }
          | none => s)
      s

/-- Every handle that hasn't settled ends as `outcome`. -/
def settle (outcome : Handle) (handles : List Handle) : List Handle :=
  handles.map fun handle => if handle == .pending then outcome else handle

/-- A revert runs once for each time the change was applied, so only while one is in place. -/
def Slot.revert (slot : Slot) : Slot :=
  if slot.reverted < slot.applied then { slot with reverted := slot.reverted + 1 } else slot

/-- The entry fails for good: its change is reverted and its handles fail. -/
def failForGood (entry : Nat) (s : State) : State :=
  s.setSlot entry fun slot =>
    { slot.revert with stage := .failed, wait := none, handles := settle .failed slot.handles }

/-- Whether `entry` holds the reject key `key`: it has the key, and it still waits or has failed. -/
def holdsKey (b : Bounds) (s : State) (key : Option Nat) (entry : Nat) : Bool :=
  key.isSome && (specOf b entry).rejectKey == key &&
    ((s.slotOf entry).stage.pending || (s.slotOf entry).stage == .failed)

/--
The waiting superseding entry that `entry` discards when it's enqueued, or `none`. It is the last
entry before it on its line that still has to be sent, unless that one is with the server.
-/
def dropsOnEnqueue (b : Bounds) (s : State) (entry : Nat) : Option Nat :=
  let spec := specOf b entry
  if spec.supersedes then
    let earlier :=
      (onLine b spec.line).filter fun other => other < entry && (s.slotOf other).stage.pending
    match earlier.getLast? with
    | some other => if (s.slotOf other).stage == .sending then none else some other
    | none => none
  else
    none

/-- Whether enqueuing `entry` now is the step that `Bounds.takesTheOpenStep` describes. -/
def heldBack (b : Bounds) (s : State) (entry : Nat) : Bool :=
  match dropsOnEnqueue b s entry with
  | some earlier => (s.slotOf earlier).passedOver || (s.slotOf earlier).requeued
  | none => false

/--
Whether the docs say what happens when the send of `entry` fails for now. They don't while a newer
superseding entry waits behind it.
-/
def failureIsSettled (b : Bounds) (s : State) (entry : Nat) : Bool :=
  !(specOf b entry).supersedes ||
    !(onLine b (specOf b entry).line).any fun other =>
      other > entry && (s.slotOf other).stage.pending

/-! ## Events -/

/-- What a test can cause. `OutboxRetryWorld.kt` has a step of the same name for each. -/
inductive Event where
  /-- The caller enqueues the entry. Entries are enqueued in the order of their numbers. -/
  | enqueue (entry : Nat)
  /-- The server takes the entry's request. -/
  | accept (entry : Nat)
  /-- The entry's request fails in a way that a later one may not. -/
  | fail (entry : Nat)
  /--
  The entry's send throws a `PermanentFailure`, which always ends delivery, also while the network
  is down.
  -/
  | reject (entry : Nat)
  /-- The caller retries the entry: a failed one is requeued, and a waiting one stops waiting. -/
  | retry (entry : Nat)
  /-- The caller discards the entry. -/
  | discard (entry : Nat)
  /-- Time passes: up to the next deadline, and no further than the world's tick. -/
  | tick
  /-- The network drops. -/
  | drop
  /-- The network comes back. -/
  | reconnect
  deriving DecidableEq, Repr, Hashable

def Event.name : Event → String
  | .enqueue entry => s!"enqueue{entry}"
  | .accept entry => s!"accept{entry}"
  | .fail entry => s!"fail{entry}"
  | .reject entry => s!"reject{entry}"
  | .retry entry => s!"retry{entry}"
  | .discard entry => s!"discard{entry}"
  | .tick => "tick"
  | .drop => "drop"
  | .reconnect => "reconnect"

/--
Whether an event lets a waiting entry go on without the caller: the server takes a request, a
backoff ends or the network comes back.
-/
def Event.moves : Event → Bool
  | .accept _ | .tick | .reconnect => true
  | _ => false

/-- Every event of a world, in the order `OutboxRetryWorld.kt` declares its steps. -/
def events (b : Bounds) : List Event :=
  ((List.range b.entries.length).map fun entry =>
      [.enqueue entry, .accept entry, .fail entry, .reject entry, .retry entry,
        .discard entry]).flatten ++
    [.tick, .drop, .reconnect]

/-- The state after `event`, or `none` when the event can't happen now. -/
def fire (d : Design) (b : Bounds) (s : State) : Event → Option State
  | .enqueue entry =>
    let called := (s.slots.filter (·.stage != .notCalled)).length
    if called == entry && entry < s.slots.length && (b.takesTheOpenStep || !heldBack b s entry)
    then
      let spec := specOf b entry
      if (List.range s.slots.length).any (holdsKey b s spec.rejectKey) then
        -- The call applies nothing and stores nothing, and both of its handles fail
        let byFailed :=
          (List.range s.slots.length).any fun other =>
            holdsKey b s spec.rejectKey other && (s.slotOf other).stage == .failed
        some (s.setSlot entry fun slot =>
          { slot with
            stage := .turnedAway
            handles := [.failed, .failed]
            notes := { slot.notes with turnedAwayByFailed := byFailed } })
      else
        let passed :=
          if spec.supersedes then
            (onLine b spec.line).foldl
              (fun s other =>
                if other < entry && (s.slotOf other).stage == .sending then
                  s.setSlot other fun slot => { slot with passedOver := true }
                else
                  s)
              s
          else
            s
        -- A send in flight finishes first, and a failed entry isn't waiting
        let dropped :=
          match dropsOnEnqueue b s entry with
          | some earlier =>
            let inBackoff := s.waits earlier
            passed.setSlot earlier fun slot =>
              { slot with
                stage := .discarded
                superseded := true
                wait := none
                handles := settle .cancelled slot.handles
                notes := { slot.notes with supersededInBackoff := inBackoff } }
          | none => passed
        let behindFailed :=
          (onLine b spec.line).any fun other => other < entry && (s.slotOf other).stage == .failed
        let stored :=
          dropped.setSlot entry fun slot =>
            { slot with
              stage := .queued
              applied := slot.applied + 1
              handles := [.pending, .succeeded]
              notes := { slot.notes with arrivedBehindFailed := behindFailed } }
        some (startSends b stored)
    else
      none
  | .accept entry =>
    if (s.slotOf entry).stage == .sending then
      some
        (startSends b
          (s.setSlot entry fun slot =>
            { slot with
              stage := .sent
              delivered := slot.delivered + 1
              handles := settle .succeeded slot.handles }))
    else
      none
  | .fail entry =>
    let slot := s.slotOf entry
    let allowed := if s.online then s.fails < b.fails else s.offlineFails < b.offlineFails
    if slot.stage == .sending && failureIsSettled b s entry && allowed then
      let counted :=
        if s.online then
          { s with fails := s.fails + 1 }
        else
          { s with offlineFails := s.offlineFails + 1 }
      if s.online || !d.offlineFailureIsFree then
        -- A failed send counts, and the entry waits or has no send left
        let attempts := slot.attempts + 1
        let noted :=
          counted.setSlot entry fun slot =>
            { slot with
              attempts := attempts
              counted := if s.online then slot.counted + 1 else slot.counted
              failedOffline := slot.failedOffline || !s.online }
        if b.maxAttempts ≤ attempts then
          let ranOut :=
            noted.setSlot entry fun slot => { slot with notes := { slot.notes with ranOut := true } }
          some (startSends b (failForGood entry ranOut))
        else
          some
            (startSends b
              (noted.setSlot entry fun slot =>
                { slot with stage := .queued, wait := some (s.now + waitOf b) }))
      else
        -- Made while the network is down, it costs no attempt and starts no wait
        some
          (startSends b
            (counted.setSlot entry fun slot =>
              { slot with stage := .queued, failedOffline := true }))
    else
      none
  | .reject entry =>
    if (s.slotOf entry).stage == .sending && s.rejects < b.rejects then
      -- The failed send is the last one of a failed entry, so it counts with the network down too
      let counted := { s with rejects := s.rejects + 1 }
      let noted :=
        counted.setSlot entry fun slot =>
          { slot with
            attempts := slot.attempts + 1
            counted := slot.counted + 1
            notes := { slot.notes with rejectedOffline := slot.notes.rejectedOffline || !s.online } }
      some (startSends b (failForGood entry noted))
    else
      none
  | .retry entry =>
    let slot := s.slotOf entry
    if slot.stage == .failed && s.retriesOfFailed < b.retriesOfFailed then
      -- Back in line with no failed sends, a new handle, and its change applied again. The
      -- handles that failed stay failed.
      let counted := { s with retriesOfFailed := s.retriesOfFailed + 1 }
      some
        (startSends b
          (counted.setSlot entry fun slot =>
            { slot with
              stage := .queued
              attempts := 0
              counted := 0
              requeued := true
              notes := { slot.notes with retriedOffline := slot.notes.retriedOffline || !s.online }
              applied := if d.retryAppliesAgain then slot.applied + 1 else slot.applied
              handles := slot.handles ++ [.pending] }))
    else if s.waits entry && s.retriesOfWaits < b.retriesOfWaits then
      -- The backoff ends and the attempts stay
      let counted := { s with retriesOfWaits := s.retriesOfWaits + 1 }
      some
        (startSends b
          (counted.setSlot entry fun slot =>
            { slot with wait := none, handles := settle .unknown slot.handles ++ [.pending] }))
    else
      none
  | .discard entry =>
    let slot := s.slotOf entry
    if slot.stage == .sending then
      if s.discardsInFlight < b.discardsInFlight then
        -- The call fails and changes nothing
        let counted := { s with discardsInFlight := s.discardsInFlight + 1 }
        some
          (counted.setSlot entry fun slot =>
            { slot with
              handles := slot.handles ++ [.failed]
              notes := { slot.notes with discardRefused := true } })
      else
        none
    else if (slot.stage == .queued || slot.stage == .failed) && s.discards < b.discards then
      let counted := { s with discards := s.discards + 1 }
      let inBackoff := s.waits entry
      some
        (startSends b
          (counted.setSlot entry fun slot =>
            { slot.revert with
              stage := .discarded
              wait := none
              notes :=
                { slot.notes with
                  discardedInBackoff := inBackoff, discardedFailed := slot.stage == .failed }
              handles := settle .cancelled slot.handles ++ [.succeeded] }))
    else
      none
  | .tick =>
    match nextDeadline s with
    | some deadline => some (startSends b { s with now := min deadline (s.now + b.tick) })
    | none => none
  | .drop =>
    if s.online && s.drops < b.drops then
      some { s with online := false, drops := s.drops + 1 }
    else
      none
  | .reconnect =>
    if s.online then
      none
    else
      some (startSends b { s with online := true })

/-- The events a state offers, in the order of `events`. -/
def enabled (d : Design) (b : Bounds) (s : State) : List Event :=
  (events b).filter fun event => (fire d b s event).isSome

/-! ## What a test sees -/

/-- An entry's row in `Outbox.entries`: `-` when it isn't listed. -/
def rowText (s : State) (entry : Nat) : String :=
  let slot := s.slotOf entry
  match slot.stage with
  | .queued =>
    let deadline :=
      match slot.wait with
      | some time => if s.waits entry then s!"@{time}" else ""
      | none => ""
    s!"q{slot.attempts}{deadline}"
  | .sending => s!"s{slot.attempts}"
  | .failed => s!"f{slot.attempts}"
  | _ => "-"

/--
A handle's letter. `rest` says that no event is left. A handle the docs name no outcome for shows
`?` before then and `!` from then on, since every handle has settled once nothing is left to do.
-/
def Handle.letter (rest : Bool) : Handle → String
  | .pending => "p"
  | .succeeded => "s"
  | .failed => "f"
  | .cancelled => "c"
  | .unknown => if rest then "!" else "?"

/--
`DataScope.Factory.backlog`: `ready` while a line's first entry can send or is sending, the
earliest deadline while each line's first entry sits out a backoff, and `empty` when nothing is
left to send. An entry whose deadline has passed counts as ready, also while the network is down.
-/
def backlogText (b : Bounds) (s : State) : String :=
  let heads :=
    (List.range (lineCount b)).filterMap fun line =>
      (onLine b line).find? fun entry => (s.slotOf entry).stage.pending
  if heads.isEmpty then
    "empty"
  else if heads.any (fun entry => !s.waits entry) then
    "ready"
  else
    match (heads.filterMap fun entry => (s.slotOf entry).wait).min? with
    | some time => s!"wait@{time}"
    | none => "ready"

/--
The text `OutboxRetryWorld.observe` builds from the engine: the time, the network and the backlog,
then for each entry its row with its failed sends and the deadline of a backoff that still runs,
the requests the server got and took, the apply and revert calls, and its handles. A superseded
entry's reverts end in `+`: that many, or one more.
-/
def observe (b : Bounds) (s : State) : String :=
  let network := if s.online then "up" else "down"
  let rest := (enabled {} b s).isEmpty
  let slots :=
    (indexed s.slots 0).map fun (entry, slot) =>
      let reverted := if slot.superseded then s!"{slot.reverted}+" else toString slot.reverted
      s!" e{entry}={rowText s entry} r{slot.requests}/{slot.delivered} " ++
        s!"a{slot.applied}/{reverted} h" ++ String.join (slot.handles.map (Handle.letter rest))
  s!"t={s.now} {network} {backlogText b s}" ++ String.join slots

/-! ## What must hold -/

/--
Whether an entry's change is in place where it shouldn't be, or missing where it should be. A
superseded entry's count is the one from before a newer entry discarded it, when its change was in
place. The docs leave open whether one more revert runs.
-/
def Slot.unbalanced (slot : Slot) : Bool :=
  let kept := if slot.stage.pending || slot.stage == .sent || slot.superseded then 1 else 0
  slot.applied != slot.reverted + kept

/-- Whether an entry counts a send that failed for now while the network was down. -/
def Slot.countsOfflineFailure (slot : Slot) : Bool :=
  decide (slot.counted < slot.attempts)

/-- Whether two entries that still wait or have failed hold one reject key. -/
def State.twoHolders (b : Bounds) (s : State) : Bool :=
  let entries := List.range s.slots.length
  entries.any fun entry =>
    match (specOf b entry).rejectKey with
    | none => false
    | key => (entries.filter (holdsKey b s key)).length > 1

/--
What must hold in every state:

* An entry's change is in place while the entry still has to be sent and once the server took it,
  and it isn't once the entry failed or was discarded. A superseded entry's change was in place
  until a newer entry discarded it.
* The server took an entry once if it's sent, and never otherwise.
* An entry counts no send that failed for now while the network was down.
* A line has one request with the server at most.
* At most one entry that still waits or has failed holds a reject key.
-/
def State.sound (b : Bounds) (s : State) : Bool :=
  s.slots.all (fun slot =>
    !slot.unbalanced && slot.delivered == (if slot.stage == .sent then 1 else 0) &&
      !slot.countsOfflineFailure) &&
    (List.range (lineCount b)).all (fun line =>
      ((onLine b line).filter fun entry => (s.slotOf entry).stage == .sending).length ≤ 1) &&
    !s.twoHolders b

/-- Whether some entry still has to be sent. -/
def State.pending (s : State) : Bool :=
  s.slots.any (·.stage.pending)

/-- Whether an entry still has to be sent and nothing but the caller would move it. -/
def stuck (d : Design) (b : Bounds) (s : State) : Bool :=
  s.pending && !(enabled d b s).any Event.moves

/--
What must hold once no event is left: every entry was turned away or is sent, failed or discarded,
and every handle has settled. A handle the docs name no outcome for has no state here, and
`observe` shows it as settled from then on.
-/
def State.rightAtRest (s : State) : Bool :=
  s.slots.all fun slot =>
    (slot.stage == .turnedAway || slot.stage == .sent || slot.stage == .failed ||
      slot.stage == .discarded) && !slot.handles.contains .pending

/-- The whole check of one state. -/
def restful (d : Design) (b : Bounds) (s : State) : Bool :=
  s.sound b && !stuck d b s && (!(enabled d b s).isEmpty || s.rightAtRest)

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

end DataCore.OutboxRetries
