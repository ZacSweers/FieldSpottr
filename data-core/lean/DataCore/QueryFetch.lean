-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Lists

/-!
# A model of one query's fetches and saves

`RealDataQuery.kt` runs a query's requests, invalidations and saves as commands on one key, one
at a time. This file describes what each call does to the commands already there, and what each
command stores:

* An unforced request checks the stored value and fetches when it's stale. It shares the newest
  command when that's a check or a forced fetch.
* A forced request shares a forced fetch that hasn't settled, else takes over a check that has
  started, else fetches. It replaces an older forced fetch, whose handle then follows the new one.
* `invalidate()` marks the stored value stale when its turn comes. A fetch or a save that started
  before the call stores its value already marked.
* A save stores what its write returns. One with a follow-up gives up the key after that, and
  follow-ups run one at a time.

The query keeps tickets to tell what came first, and the model keeps the same tickets. The rules
in `State.sound` don't read them. They use what a caller can see: the model counts the
`invalidate()` calls made so far (`epoch`) and notes that count when a server call starts and when
it reads. So "this value was read after the newest `invalidate()` call" is a statement about
calls, and the tickets have to make it true.

Each event is a call, or a gate that a test opens, and the Kotlin `QueryWorld` has a step of the
same name for each. A request reads the server at `read` and answers at `answer`, or fails at
`fail`. A save's write changes the server and returns at `write`, or fails at `failWrite`. A
follow-up ends at `endFollowUp`. The model's states are the points where every coroutine is
parked, as in `Runner.lean`, whose rule (one command holds the key at a time) this model takes as
given.

What the model leaves out:

* Time. The clock stands still, so a value is stale when it's missing or marked. Freshness
  windows, hold-off after a failed fetch and "a newer stored value wins" all need a moving clock.
* Collectors and the watcher, with their automatic checks. `QueryFetchSchedulesTest` has two
  worlds with a collector.
* Query groups (`QueryGroup.lean`), permits, optimistic stores, keyed sets and a store that
  fails.
* A fetch or a write that ignores its cancellation, or cancels itself.
-/

namespace DataCore.QueryFetch

/-! ## A world's settings and the design -/

/-- What the store holds when a schedule starts. -/
inductive StartRow where
  /-- Nothing, so the first check fetches. -/
  | empty
  /-- A value no check fetches for, until something marks it. -/
  | fresh
  /-- A value that's marked stale. -/
  | stale
  deriving DecidableEq, Repr, Hashable

/-- The query's choices. The defaults are the engine's, and each `false` is a design it dropped. -/
structure Design where
  /--
  A forced request that takes a check over marks the stored value for the `invalidate()` calls
  it passed. When false the value stays unmarked while the forced fetch runs (PR 674).
  -/
  marksAtTakeover : Bool := true
  /--
  The handle of a replaced forced fetch follows the one that replaced it. When false it settles
  cancelled, and its caller has to ask again (PR 683).
  -/
  replacedFollows : Bool := true
  /--
  A fetch decides just before its write whether its value is already stale. When false it decides
  when it starts, so an `invalidate()` call made while it runs doesn't count.
  -/
  flagAtWrite : Bool := true
  /--
  A forced request shares a forced fetch only when that one was requested after the newest
  `invalidate()` call. When false it shares any forced fetch that hasn't settled.
  -/
  forcedSharesOnlyAfterInvalidation : Bool := true
  /--
  A forced request stops at a queued save when it looks for a forced fetch to replace. When false
  it cancels the fetch that the save waits for.
  -/
  cancelStopsAtSave : Bool := true
  /--
  A follow-up checks that its owner still runs once the follow-up ahead has ended. When false a
  waiting follow-up starts as its owner stops (PR 709).
  -/
  followUpChecksOwner : Bool := true
  /--
  An invalidation skips its mark when a fetch or save that started after the call has written.
  When false it marks that newer value too.
  -/
  markSkipsNewerData : Bool := true
  /--
  An unforced request shares only the newest command. When false it shares a check or forced
  fetch behind a queued invalidation or save.
  -/
  requestSharesNewestOnly : Bool := true

/-- How much a world may do: how many calls of each kind, and how many may fail. -/
structure Bounds where
  start : StartRow := .empty
  /-- Unforced requests. -/
  requests : Nat := 0
  /-- Forced requests. -/
  forces : Nat := 0
  invalidates : Nat := 0
  /-- Saves without a follow-up. -/
  saves : Nat := 0
  /-- Saves with a follow-up. -/
  followed : Nat := 0
  /-- How many requests may fail. -/
  fails : Nat := 0
  /-- How many saves may fail in their write. -/
  writeFails : Nat := 0
  /-- How many times another writer may change the server. -/
  changes : Nat := 0
  /-- How many times the owner may stop: 0 or 1. -/
  stops : Nat := 0
  /-- Whether a check's store read parks until `readStore`. -/
  holdsReads : Bool := false

/-! ## State -/

/-- The kinds of call. -/
inductive Kind where
  | request
  | force
  | invalidate
  | save
  /-- A save with a follow-up. -/
  | followed
  deriving DecidableEq, Repr, Hashable

def Kind.isSave : Kind → Bool
  | .save | .followed => true
  | _ => false

inductive Outcome where
  | succeeded
  | failed
  | cancelled
  deriving DecidableEq, Repr, Hashable

/-- A request in flight: its start ticket, and what it read from the server once it has. -/
structure Request where
  started : Nat
  /-- The `invalidate()` calls made when the request started. -/
  startEpoch : Nat
  /-- The server's count and the `invalidate()` calls made, as of the read. -/
  read : Option (Nat × Nat) := none
  deriving DecidableEq, Repr, Hashable

/-- Whether a forced request has taken a check over. -/
inductive Takeover where
  | open
  /-- Taken over with ticket `taken`. -/
  | replaced (taken : Nat)
  deriving DecidableEq, Repr, Hashable

/-- Where a call is. -/
inductive Phase where
  /-- It got the handle of the command of call `target`. -/
  | shared (target : Nat)
  /-- Its command waits for its turn on the key. -/
  | waiting
  /-- A check parked at its store read. -/
  | reading
  /-- A fetch in flight: a check's own, or a forced one. -/
  | fetching (request : Request) (forced : Bool)
  /-- A save parked in its write, with its start ticket and the `invalidate()` calls then made. -/
  | writing (started startEpoch : Nat)
  /-- A save that wrote, gave up the key, and waits for the follow-up ahead. -/
  | followWaiting
  /-- A save parked in its follow-up. -/
  | following
  | ended (outcome : Outcome)
  deriving DecidableEq, Repr, Hashable

/-- One call. -/
structure Slot where
  kind : Kind := .request
  phase : Phase := .waiting
  /-- The `invalidate()` calls made when this call was made. -/
  callEpoch : Nat := 0
  /-- A forced fetch's request ticket, or an invalidation's. -/
  ticket : Nat := 0
  takeover : Takeover := .open
  /-- For a replaced forced fetch: the call whose forced fetch replaced it. -/
  follows : Option Nat := none
  deriving DecidableEq, Repr, Hashable, Inhabited

def Slot.running (slot : Slot) : Bool :=
  match slot.phase with
  | .reading | .fetching _ _ | .writing _ _ => true
  | _ => false

/-- Whether the call's command stands in the key's line: it runs, or waits for its turn. -/
def Slot.inLine (slot : Slot) : Bool :=
  slot.running || slot.phase == .waiting

def Slot.pending (slot : Slot) : Bool :=
  match slot.phase with
  | .shared _ | .ended _ => false
  | _ => true

/-- A save that hasn't written yet. -/
def Slot.owesWrite (slot : Slot) : Bool :=
  slot.kind.isSave &&
    match slot.phase with
    | .waiting | .writing _ _ => true
    | _ => false

/-- What the store holds. The two epochs are for the rules, and the engine has no such fields. -/
structure Stored where
  count : Nat
  stale : Bool := false
  /-- The `invalidate()` calls made when the server call that brought this value started. -/
  startEpoch : Nat := 0
  /-- The `invalidate()` calls made when that server call read the server. -/
  readEpoch : Nat := 0
  /-- Whether the value was marked for a reason other than an `invalidate()` call. -/
  excused : Bool := false
  deriving DecidableEq, Repr, Hashable

inductive Status where
  | idle
  | fetching (forced : Bool)
  | failed
  deriving DecidableEq, Repr, Hashable

structure State where
  slots : List Slot := []
  /-- The query's ticket counter, and the tickets it remembers. -/
  tickets : Nat := 0
  lastInvalidation : Nat := 0
  lastWrite : Nat := 0
  lastMarked : Nat := 0
  /-- How many `invalidate()` calls were made. -/
  epoch : Nat := 0
  /-- The server's count. -/
  server : Nat := 0
  store : Option Stored := none
  status : Status := .idle
  /-- The saves that count as in progress. -/
  saves : Nat := 0
  /-- How many times the query called its fetch. -/
  fetches : Nat := 0
  failsTaken : Nat := 0
  writeFailsTaken : Nat := 0
  changesTaken : Nat := 0
  stopped : Bool := false
  /-- A value was stored unmarked though an `invalidate()` call came after its server call began. -/
  wroteFreshAcrossInvalidate : Bool := false
  /-- A request succeeded on a value read before an `invalidate()` call that the request followed. -/
  settledOnOldValue : Bool := false
  /-- A request succeeded before a save that was called before it had written. -/
  settledBeforeSave : Bool := false
  /-- A forced request cancelled or replaced a forced fetch across a queued save. -/
  cancelledAcrossSave : Bool := false
  /-- How many follow-ups have started. -/
  followUps : Nat := 0
  /-- A follow-up started after the owner stopped. -/
  followUpAfterStop : Bool := false
  /-- The owner stopped while a follow-up waited for the one ahead. -/
  stoppedAWaitingFollowUp : Bool := false
  /-- An invalidation skipped its mark. -/
  markSkipped : Bool := false
  /-- A takeover marked a stored value that wasn't marked yet. -/
  takeoverMarked : Bool := false
  /-- A check found a value that wasn't stale, so it fetched nothing. -/
  checkedWithoutFetch : Bool := false
  deriving DecidableEq, Repr, Hashable, Inhabited

def start (b : Bounds) : State :=
  { store :=
      match b.start with
      | .empty => none
      | .fresh => some { count := 0 }
      | .stale => some { count := 0, stale := true, excused := true } }

def State.slotOf (s : State) (c : Nat) : Slot :=
  s.slots.getD c {}

def State.setSlot (s : State) (c : Nat) (f : Slot → Slot) : State :=
  { s with slots := update f c s.slots }

def State.setPhase (s : State) (c : Nat) (phase : Phase) : State :=
  s.setSlot c fun slot => { slot with phase := phase }

def calls (s : State) : List Nat :=
  List.range s.slots.length

/-- The calls whose commands stand in the key's line, oldest first. -/
def lineOf (s : State) : List Nat :=
  (calls s).filter fun c => (s.slotOf c).inLine

def State.count (s : State) (kind : Kind) : Nat :=
  (s.slots.filter fun slot => slot.kind == kind).length

/-- A check fetches when nothing is stored or the stored value is marked. -/
def State.isStale (s : State) : Bool :=
  match s.store with
  | none => true
  | some stored => stored.stale

/-- Marks the stored value stale, as `QueryStore.invalidate` does. Nothing stored stays nothing. -/
def State.mark (s : State) (excused : Bool := false) : State :=
  { s with
    store := s.store.map fun stored =>
      { stored with stale := true, excused := stored.excused || excused } }

/-! ## What a call's handle shows -/

/--
The call whose command decides what the handle of call `c` shows: the one it shares, or for a
replaced forced fetch the one that replaced it. Both point at other calls, so the first argument
is fuel.
-/
def resolve (s : State) : Nat → Nat → Nat
  | 0, c => c
  | fuel + 1, c =>
    let slot := s.slotOf c
    match slot.phase with
    | .shared target => resolve s fuel target
    | .ended .cancelled =>
      match slot.follows with
      | some replacement => resolve s fuel replacement
      | none => c
    | _ => c

/-- How the handle of call `c` settled, or `none` while it hasn't. -/
def handleOutcome (s : State) (c : Nat) : Option Outcome :=
  match (s.slotOf (resolve s (s.slots.length + 1) c)).phase with
  | .ended outcome => some outcome
  | _ => none

/-- `p` while the handle hasn't settled, then `s`, `f` or `c`. -/
def handleLetter (s : State) (c : Nat) : String :=
  match handleOutcome s c with
  | some .succeeded => "s"
  | some .failed => "f"
  | some .cancelled => "c"
  | none => "p"

/-! ## Commands -/

/--
The command of call `c` ends. When it succeeded, each request that shows its outcome is checked:
the stored value must have been read no earlier than the newest `invalidate()` call made before
that request, and every save called before the request must have written.
-/
def State.settle (s : State) (c : Nat) (outcome : Outcome) : State :=
  let s := s.setPhase c (.ended outcome)
  if outcome != .succeeded then
    s
  else
    let requests := (calls s).filter fun i =>
      let slot := s.slotOf i
      (slot.kind == .request || slot.kind == .force) && resolve s (s.slots.length + 1) i == c
    let old := requests.any fun i =>
      match s.store with
      | none => true
      | some stored => decide (stored.readEpoch < (s.slotOf i).callEpoch)
    let early := requests.any fun i => (List.range i).any fun save => (s.slotOf save).owesWrite
    { s with
      settledOnOldValue := s.settledOnOldValue || old
      settledBeforeSave := s.settledBeforeSave || early }

/-- A fetch of call `c` starts: it takes a ticket, shows in the status, and calls the server. -/
def State.startFetch (s : State) (c : Nat) (forced : Bool) : State :=
  { s.setPhase c (.fetching { started := s.tickets + 1, startEpoch := s.epoch } forced) with
    tickets := s.tickets + 1
    status := .fetching forced
    fetches := s.fetches + 1 }

/--
A fetch or a save stores its answer. The value is marked stale already when an `invalidate()` call
came after the server call started.
-/
def State.writeValue (d : Design) (s : State) (started startEpoch count readEpoch : Nat) : State :=
  let stale := d.flagAtWrite && decide (s.lastInvalidation > started)
  { s with
    store := some { count, stale, startEpoch, readEpoch }
    lastWrite := max s.lastWrite started
    wroteFreshAcrossInvalidate :=
      s.wroteFreshAcrossInvalidate || (decide (startEpoch < s.epoch) && !stale) }

/--
While no command runs, the oldest waiting one takes its turn, and so on until one parks. An
invalidation ends in its turn. A check ends in its turn when the value isn't stale. The first
argument is fuel, since each turn is another call of this function.
-/
def advance (d : Design) (b : Bounds) : Nat → State → State
  | 0, s => s
  | fuel + 1, s =>
    if s.slots.any (·.running) then
      s
    else
      -- `find?` gives the first item that passes the test, or `none`
      match (calls s).find? fun c => (s.slotOf c).phase == .waiting with
      | none => s
      | some c =>
        let slot := s.slotOf c
        match slot.kind with
        | .invalidate =>
          let marks := !d.markSkipsNewerData || decide (s.lastWrite < slot.ticket)
          let marked : State := if marks then s.mark else { s with markSkipped := true }
          let done : State := { marked with lastMarked := max marked.lastMarked slot.ticket }
          advance d b fuel (done.settle c .succeeded)
        | .request =>
          if b.holdsReads then
            s.setPhase c .reading
          else if s.isStale then
            s.startFetch c false
          else
            advance d b fuel ({ s with checkedWithoutFetch := true }.settle c .succeeded)
        | .force => s.startFetch c true
        | .save | .followed =>
          { s.setPhase c (.writing (s.tickets + 1) s.epoch) with tickets := s.tickets + 1 }

/-- `advance` with enough fuel for every call to take a turn. -/
def State.go (d : Design) (b : Bounds) (s : State) : State :=
  advance d b (s.slots.length + 1) s

/-! ## Calls -/

def State.addSlot (s : State) (slot : Slot) : State :=
  { s with slots := s.slots ++ [{ slot with callEpoch := s.epoch }] }

/-- What a forced request finds when it looks back along the line. -/
inductive Found where
  /-- A forced fetch, or a check taken over earlier, to share. -/
  | share (target : Nat)
  /-- A started check to take over. -/
  | takeOver (target : Nat)
  | nothing

/--
A forced request looks back from the newest command. It shares a forced fetch requested after
the newest `invalidate()` call and stops at any other. It takes over a started check, or shares
one taken over after the newest `invalidate()` call. It looks past other checks and past
invalidations, and stops at a save.
-/
def lookBack (d : Design) (s : State) : List Nat → Found
  | [] => .nothing
  | c :: older =>
    let slot := s.slotOf c
    match slot.kind with
    | .force =>
      if !d.forcedSharesOnlyAfterInvalidation || slot.ticket > s.lastInvalidation then
        .share c
      else
        .nothing
    | .request =>
      if slot.phase == .waiting then
        lookBack d s older
      else
        match slot.takeover with
        | .open => .takeOver c
        | .replaced taken =>
          if taken > s.lastInvalidation then .share c else lookBack d s older
    | .invalidate => lookBack d s older
    | .save | .followed => .nothing

/-- The forced fetch of call `c` is replaced by the one of call `by`. -/
def State.replace (d : Design) (s : State) (c by' : Nat) : State :=
  s.setSlot c fun slot =>
    { slot with
      phase := .ended .cancelled
      follows := if d.replacedFollows then some by' else none }

/--
A new forced fetch, call `new`, replaces the forced fetches ahead of it. It looks back past
waiting checks and invalidations and stops at a save or at the command that runs. A forced fetch
that runs there is cancelled. `crossed` says whether the walk passed a save, which only a dropped
design does.
-/
def replaceAhead (d : Design) (new : Nat) : List Nat → Bool → State → State
  | [], _, s => s
  | c :: older, crossed, s =>
    let slot := s.slotOf c
    match slot.phase with
    | .waiting =>
      match slot.kind with
      | .force =>
        replaceAhead d new older crossed
          { s.replace d c new with cancelledAcrossSave := s.cancelledAcrossSave || crossed }
      | .request | .invalidate => replaceAhead d new older crossed s
      | .save | .followed => if d.cancelStopsAtSave then s else replaceAhead d new older true s
    | .fetching _ _ =>
      if slot.kind == .force then
        { s.replace d c new with
          status := .idle
          cancelledAcrossSave := s.cancelledAcrossSave || crossed }
      else
        s
    | _ => s

/-- A forced request takes over the check of call `c`, which then runs a forced fetch. -/
def State.takeOver (d : Design) (s : State) (c : Nat) : State :=
  let ticket := s.tickets + 1
  let passed := s.lastInvalidation
  let taken : State :=
    { s.setSlot c fun slot => { slot with takeover := .replaced ticket } with
      tickets := ticket }
  -- The marks of the invalidate() calls it passed still wait behind the check
  let marked : State :=
    if d.marksAtTakeover && passed > max taken.lastWrite taken.lastMarked then
      { taken.mark with
        lastMarked := max taken.lastMarked passed
        -- Only a stored value that wasn't marked yet counts
        takeoverMarked := taken.takeoverMarked || !taken.isStale }
    else
      taken
  marked.startFetch c true

/-! ## Events -/

/-- What can happen. Each has a step of the same name in the Kotlin `QueryWorld`. -/
inductive Event where
  /-- An unforced request. -/
  | request
  /-- A forced request. -/
  | force
  | invalidate
  | save
  | saveFollowed
  /-- The request in flight reads the server. -/
  | read
  /-- The request in flight answers with what it read. -/
  | answer
  /-- The request in flight fails. -/
  | fail
  /-- The save's write changes the server and returns the new count. -/
  | write
  | failWrite
  | endFollowUp
  /-- The check's store read returns. -/
  | readStore
  /-- Another writer changes the server. -/
  | serverChange
  /-- The query's owner stops. -/
  | stop
  deriving DecidableEq, Repr, Hashable

def Event.name : Event → String
  | .request => "request"
  | .force => "force"
  | .invalidate => "invalidate"
  | .save => "save"
  | .saveFollowed => "saveFollowed"
  | .read => "read"
  | .answer => "answer"
  | .fail => "fail"
  | .write => "write"
  | .failWrite => "failWrite"
  | .endFollowUp => "endFollowUp"
  | .readStore => "readStore"
  | .serverChange => "serverChange"
  | .stop => "stop"

/-- The events in the order `queryActions` declares its steps. -/
def events (b : Bounds) : List Event :=
  [.request, .force, .invalidate, .save, .saveFollowed, .read, .answer, .fail, .write,
    .failWrite, .endFollowUp] ++
    (if b.holdsReads then [.readStore] else []) ++ [.serverChange, .stop]

/-- Whether an event lets a command on the key go on. A follow-up's end isn't one of them. -/
def Event.movesKey : Event → Bool
  | .read | .answer | .write | .readStore => true
  | _ => false

/-- The call whose fetch is in flight, with its request. -/
def State.inFlight (s : State) : Option (Nat × Request × Bool) :=
  (indexed s.slots 0).findSome? fun (c, slot) =>
    match slot.phase with
    | .fetching request forced => some (c, request, forced)
    | _ => none

/-- The save parked in its write, with its start ticket and epoch. -/
def State.writer (s : State) : Option (Nat × Nat × Nat) :=
  (indexed s.slots 0).findSome? fun (c, slot) =>
    match slot.phase with
    | .writing started startEpoch => some (c, started, startEpoch)
    | _ => none

/-- A new command for a call of `kind`, and then whatever takes its turn. -/
def State.submit (d : Design) (b : Bounds) (s : State) (kind : Kind) (ticket : Nat := 0) : State :=
  (s.addSlot { kind, ticket }).go d b

/-- The state after `event`, or `none` when the event can't happen now. -/
def fire (d : Design) (b : Bounds) (s : State) : Event → Option State
  | .request =>
    if s.stopped || s.count .request ≥ b.requests then
      none
    else
      let sharable := fun c =>
        let kind := (s.slotOf c).kind
        kind == .request || kind == .force
      let line := (lineOf s).reverse
      let target :=
        if d.requestSharesNewestOnly then line.head?.filter sharable else line.find? sharable
      match target with
      | some target => some (s.addSlot { kind := .request, phase := .shared target })
      | none => some (s.submit d b .request)
  | .force =>
    if s.stopped || s.count .force ≥ b.forces then
      none
    else
      -- The request's own ticket comes first, whatever it then finds
      let asked : State := { s with tickets := s.tickets + 1 }
      match lookBack d asked (lineOf asked).reverse with
      | .share target => some (asked.addSlot { kind := .force, phase := .shared target })
      | .takeOver target =>
        some ((asked.takeOver d target).addSlot { kind := .force, phase := .shared target })
      | .nothing =>
        let new := asked.slots.length
        let added := asked.addSlot { kind := .force, ticket := asked.tickets }
        some ((replaceAhead d new (lineOf asked).reverse false added).go d b)
  | .invalidate =>
    if s.stopped || s.count .invalidate ≥ b.invalidates then
      none
    else
      let ticket := s.tickets + 1
      let called : State :=
        { s with tickets := ticket, lastInvalidation := ticket, epoch := s.epoch + 1 }
      some (called.submit d b .invalidate ticket)
  | .save =>
    if s.stopped || s.count .save ≥ b.saves then
      none
    else
      some ({ s with saves := s.saves + 1 }.submit d b .save)
  | .saveFollowed =>
    if s.stopped || s.count .followed ≥ b.followed then
      none
    else
      some ({ s with saves := s.saves + 1 }.submit d b .followed)
  | .read =>
    match s.inFlight with
    | some (c, request, forced) =>
      if request.read.isSome then
        none
      else
        some (s.setPhase c (.fetching { request with read := some (s.server, s.epoch) } forced))
    | none => none
  | .answer =>
    match s.inFlight with
    | some (c, request, _) =>
      match request.read with
      | some (count, readEpoch) =>
        let written := s.writeValue d request.started request.startEpoch count readEpoch
        some (({ written with status := .idle }.settle c .succeeded).go d b)
      | none => none
    | none => none
  | .fail =>
    match s.inFlight with
    | some (c, _, _) =>
      if s.failsTaken ≥ b.fails then
        none
      else
        some
          (({ s with status := .failed, failsTaken := s.failsTaken + 1 }.settle c .failed).go d b)
    | none => none
  | .write =>
    match s.writer with
    | some (c, started, startEpoch) =>
      let changed : State := { s with server := s.server + 1 }
      let written := changed.writeValue d started startEpoch changed.server changed.epoch
      let stored : State := { written with status := .idle, saves := written.saves - 1 }
      if (s.slotOf c).kind == .followed then
        -- It gives up the key, and waits while another follow-up runs or waits
        let ahead := stored.slots.any fun slot =>
          slot.phase == .following || slot.phase == .followWaiting
        let next : State :=
          if ahead then
            stored.setPhase c .followWaiting
          else
            { stored.setPhase c .following with followUps := stored.followUps + 1 }
        some (next.go d b)
      else
        some ((stored.settle c .succeeded).go d b)
    | none => none
  | .failWrite =>
    match s.writer with
    | some (c, _, _) =>
      if s.writeFailsTaken ≥ b.writeFails then
        none
      else
        -- The server may have applied the save, so what's stored is marked
        let failed : State :=
          { s.mark (excused := true) with
            saves := s.saves - 1
            writeFailsTaken := s.writeFailsTaken + 1 }
        some ((failed.settle c .failed).go d b)
    | none => none
  | .endFollowUp =>
    match (calls s).find? fun c => (s.slotOf c).phase == .following with
    | some c =>
      let ended := s.settle c .succeeded
      match (calls ended).find? fun next => (ended.slotOf next).phase == .followWaiting with
      | some next =>
        some { ended.setPhase next .following with followUps := ended.followUps + 1 }
      | none => some ended
    | none => none
  | .readStore =>
    match (calls s).find? fun c => (s.slotOf c).phase == .reading with
    | some c =>
      if s.isStale then
        some (s.startFetch c false)
      else
        some (({ s with checkedWithoutFetch := true }.settle c .succeeded).go d b)
    | none => none
  | .serverChange =>
    if s.changesTaken ≥ b.changes then
      none
    else
      some { s with server := s.server + 1, changesTaken := s.changesTaken + 1 }
  | .stop =>
    if s.stopped || b.stops == 0 then
      none
    else
      -- Without the owner check, the follow-up that waited starts as the one ahead unwinds
      let starts :=
        !d.followUpChecksOwner && s.slots.any (·.phase == .following) &&
          s.slots.any (·.phase == .followWaiting)
      some
        { s with
          slots := s.slots.map fun slot =>
            if slot.pending then { slot with phase := .ended .cancelled } else slot
          stopped := true
          stoppedAWaitingFollowUp := s.slots.any (·.phase == .followWaiting)
          saves := 0
          status :=
            match s.status with
            | .fetching _ => .idle
            | other => other
          followUps := s.followUps + (if starts then 1 else 0)
          followUpAfterStop := s.followUpAfterStop || starts }

def enabled (d : Design) (b : Bounds) (s : State) : List Event :=
  (events b).filter fun event => (fire d b s event).isSome

/-! ## What a test sees -/

def Kind.letter : Kind → String
  | .request => "r"
  | .force => "f"
  | .invalidate => "i"
  | .save => "s"
  | .followed => "a"

/--
The text `QueryWorld.observe` builds from the engine, in parts separated by `|`: the server's
count, the stored count (`-` for nothing, with `!` when marked), the status (with `+` while a save
is in progress), one entry per call, and how many times the query called its fetch. A world that
holds store reads has no `+`, since the collector that tells the test about saves reads the store.
A world with follow-ups ends with how many of them have started.
-/
def observe (b : Bounds) (s : State) : String :=
  let stored :=
    match s.store with
    | none => "-"
    | some stored => s!"{stored.count}" ++ (if stored.stale then "!" else "")
  let status :=
    match s.status with
    | .idle => "i"
    | .fetching false => "u"
    | .fetching true => "F"
    | .failed => "x"
  let saving := if s.saves > 0 && !b.holdsReads then "+" else ""
  let entries := (indexed s.slots 0).map fun (c, slot) =>
    slot.kind.letter ++ handleLetter s c ++
      match slot.phase with
      | .shared target => s!"={target}"
      | _ => ""
  let followUps := if b.followed > 0 then s!"|{s.followUps}" else ""
  s!"{s.server}|{stored}|{status}{saving}|{".".intercalate entries}|{s.fetches}{followUps}"

/-! ## What must hold -/

/--
While a fetch runs that started after an `invalidate()` call, the value from before that call
shows as stale (PR 674).
-/
def State.freshUnderALaterFetch (s : State) : Bool :=
  match s.inFlight, s.store with
  | some (_, request, _), some stored =>
    !stored.stale && decide (stored.readEpoch < request.startEpoch)
  | _, _ => false

/-- Whether a value is marked though no `invalidate()` call came after its server call began. -/
def State.markedWithoutCause (s : State) : Bool :=
  match s.store with
  | some stored => stored.stale && !stored.excused && decide (stored.startEpoch ≥ s.epoch)
  | none => false

/-- Whether a handle shows cancelled while the owner still runs. -/
def State.cancelledHandle (s : State) : Bool :=
  !s.stopped && (calls s).any fun c => handleOutcome s c == some .cancelled

/-- Whether the status shows a fetch exactly while one is in flight, with the same kind. -/
def State.statusFits (s : State) : Bool :=
  match s.inFlight, s.status with
  | some (_, _, forced), .fetching shown => forced == shown
  | none, .fetching _ => false
  | some _, _ => false
  | none, _ => true

/--
What must hold in every state:

* A value whose server call started before an `invalidate()` call is stored already marked.
* A mark has a cause: an `invalidate()` call after the value's server call began, or a failed
  save.
* While a fetch from after an `invalidate()` call runs, an older value shows as stale.
* A request that succeeds leaves a value read no earlier than the newest `invalidate()` call
  before it, and every save called before it has written.
* A forced request never cancels a fetch across a queued save.
* No handle is cancelled while the owner runs, and no follow-up starts after it stopped.
* One follow-up runs at a time. The status shows a fetch while one is in flight. The saves in
  progress are the ones that haven't written.
-/
def State.sound (s : State) : Bool :=
  !s.wroteFreshAcrossInvalidate && !s.markedWithoutCause && !s.freshUnderALaterFetch &&
    !s.settledOnOldValue && !s.settledBeforeSave && !s.cancelledAcrossSave &&
    !s.cancelledHandle && !s.followUpAfterStop &&
    (s.slots.filter (·.phase == .following)).length ≤ 1 && s.statusFits &&
    s.saves == (s.slots.filter (·.owesWrite)).length

/--
Whether work waits for nothing: a command on the key with no step that lets the key's work go
on, or anything pending with no step at all. So no fetch or save ever waits for a follow-up.
-/
def stuck (d : Design) (b : Bounds) (s : State) : Bool :=
  let offered := enabled d b s
  (s.slots.any (·.inLine) && !offered.any Event.movesKey) ||
    (s.slots.any (·.pending) && !offered.any fun event => event.movesKey || event == .endFollowUp)

/--
What must hold once no event is left: every handle settled, no fetch or save in progress, and,
unless the owner stopped, a value that's unmarked was read after the newest `invalidate()` call.
-/
def State.rightAtRest (s : State) : Bool :=
  s.slots.all (fun slot => !slot.pending) && s.saves == 0 &&
    (s.stopped ||
      match s.store with
      | some stored => stored.stale || stored.readEpoch == s.epoch
      | none => true)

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

end DataCore.QueryFetch
