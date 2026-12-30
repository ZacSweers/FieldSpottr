-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0

/-!
# Optimistic projection

A model of `impl/OptimisticProjection.kt` and of the record types it reads from
`impl/OptimisticState.kt`. The projection is a pure function. It takes one key's stored value (the
truth) and that key's slice of the outbox, and gives the value a view shows.

Each definition names the Kotlin it follows. The model keeps the Kotlin's shape, so a reader can
compare the two line by line.

Two things differ from the Kotlin on purpose.

* A value is the list of change ids it holds. A change that is applied twice shows as two copies
  of its id, and a lost change shows as none. The engine asks for an idempotent `apply`, which
  hides a double apply. The model's `apply` is not idempotent, so it shows one.
* `apply` never throws here, so the model has no `reportApply`.

`#eval` runs an expression at build time and prints the result. It is the quickest way to try a
definition, like a scratch file in Kotlin.

These rules were first written from the engine's behavior. Each one below names the public sentence
that states it, where one does. Of the 15 rules, 2 have a public sentence that says the same, 7 ask
for more than their sentence says, 5 have none and 1 differs from its sentence. This file,
`ProjectionLaws.lean`, `ProjectionRegressions.lean` and the replay in
`OptimisticProjectionModelTest` check them, and the checks don't carry these numbers.

1. The view holds every sent change at least once, given the promises in `lostPromises`.
   (`OptimisticQueryStore`; it says pending changes survive overlapping fetches, and the rule adds
   changes already sent that an old fetch's row lacks)
2. The view holds every sent change exactly once, given the promises in `twicePromises` too.
   (`OptimisticQueryStore`; it shows the outstanding changes on top of the base, and the rule adds
   "once". README "Mutate" allows a second apply when the base already includes the change)
3. A plan applies the sent records in commit order, then the listed rows in queue order, then the
   known changes that the list doesn't show, in the order the store learned of them.
   (`OptimisticQueryStore`, `Mutations.mutate`; they say changes apply in order, and the rule adds
   the three groups)
4. A plan applies each change at most once. (no public sentence; the engine's own comment in
   `OptimisticProjection.kt` states it)
5. Queued and sending changes show. Failed, discarded and dropped ones don't.
   (`OptimisticQueryStore`, `Mutations.mutate`)
6. A sent row that waits for its commit still shows, unless the base was fetched after its send. (no
   public sentence; the engine's own comment in `OptimisticProjection.kt` states it)
7. The newest server answer that the row lacks replaces the base, and only the changes after it
   apply again. (`DataScope.optimisticStore`; it says the response becomes the base, and the rule
   adds that it overrides an older fetch's row and that later sent changes apply too)
8. A change that landed in a row isn't applied to that row again. The row counts as the same one
   when it has the landing's fetch time, exact or cut to microseconds or milliseconds, or no fetch
   time. A row with another fetch time no later than the send gets the change applied again.
   (`OptimisticQueryStore`) That KDoc says a direct edit after the commit "shows as it is", but an
   edit that brings its own fetch time no later than the send gets the change on top.
9. A row that was fetched after a send holds that send's change. (`OutboxEntry.sentAt`; it says a
   commit uses the time to tell which fetches are older, and the rule adds what the server's answer
   then holds)
10. Applying a change keeps the fetch time and the stale flag. Over nothing stored, the result was
    never fetched. A null result removes the value. (`DataScope.optimisticStore`,
    `Fetched.fetchedAt`; they state the last two parts, and the rule adds that the time and the flag
    stay)
11. With no changes, the view is the base. (`OptimisticQueryStore`)
12. The value a commit writes carries every change committed before it. (no public sentence; the
    engine's own comment in `OptimisticProjection.kt` states it)
13. In a set whose sender answers with values, changes commit in the order they were sent, and each
    answer carries the earlier sends. (`OutboxEntry.sentAt`, `OutboxOrdering.Serial`; they state the
    order, and the rule adds what an answer carries)
14. Landings are accurate, the row holds nothing newer than a missing answer, a missing change isn't
    in the row, and an answer lacks later sends. (no public sentence; the laws take these as given
    and don't check that the store keeps them)
15. A change whose commit ran with an unknown answer doesn't count as waiting. (no public sentence;
    the engine's own comment in `OptimisticProjection.kt` states it)
-/

-- A namespace groups names, like a Kotlin package. Names below are `DataCore.Projection.plan` etc.
namespace DataCore.Projection

/-! ## Values and times -/

/-- A time in nanoseconds. `abbrev` makes a transparent alias, like a Kotlin `typealias`. -/
abbrev Time := Nat

/-- The id of one change, an `EntryId` in Kotlin. -/
abbrev ChangeId := Nat

/-- A stored value: the ids of the changes it holds, in ascending order, repeats included. -/
abbrev Value := List ChangeId

/--
`value` with `c` added, in order. A `def` is a function. It has no side effects and Lean checks
that it ends. The two lines after `:=` match on the list: `[]` is the empty list and `x :: xs` is a
first element `x` followed by the rest `xs`. The recursive call is on `xs`, a smaller list, which
is how Lean knows the function ends.
-/
def insertSorted (c : ChangeId) : Value → Value
  | [] => [c]
  | x :: xs =>
    if c ≤ x then
      c :: x :: xs
    else
      x :: insertSorted c xs

/--
What a change does to a value. `inductive` declares a closed set of cases, like a Kotlin
`sealed interface`. `deriving DecidableEq` generates `==`, and `Repr` generates printing.
-/
inductive Mutation where
  /-- Adds the id `c` to the value. -/
  | add (c : ChangeId)
  /-- Removes the value, like an `apply` that returns null. -/
  | clear
  deriving DecidableEq, Repr

/--
The `apply` function of the model. `Option Value` is Kotlin's `Value?`: `none` is null and `some v`
is a value. `getD` is `?:`, so `value.getD []` is `value ?: emptyList()`.
-/
def applyMutation (value : Option Value) : Mutation → Option Value
  | .add c => some (insertSorted c (value.getD []))
  | .clear => none

/-- `t` cut down to a multiple of `unit` nanoseconds. Follows `Instant.cutTo` in `Landing`. -/
def cutTo (unit : Nat) (t : Time) : Time :=
  t - t % unit

/-- Whole milliseconds since the epoch, like `Instant.toEpochMilliseconds()`. -/
def epochMillis (t : Time) : Nat :=
  t / 1000000

/--
Whether a truth fetched at `fetchedAt` read the server after a send that finished at `sentAt`. It
compares whole milliseconds, as `Instant.isAfterSend` does. `decide` turns a claim that Lean can
compute, here a comparison of two numbers, into a `Bool`.
-/
def isAfterSend (fetchedAt sentAt : Time) : Bool :=
  decide (epochMillis fetchedAt > epochMillis sentAt)

/-! ## Types the projection reads -/

/--
`Fetched<T>`: a value, when it was fetched, and whether it was marked stale. A `structure` is a
Kotlin `data class`. `:= false` is a default value.
-/
structure Fetched where
  value : Value
  fetchedAt : Option Time
  invalidated : Bool := false
  deriving DecidableEq, Repr

/-- `Landing`: the point from which a key's row is known to hold a sent change. -/
structure Landing where
  number : Nat
  fetchedAt : Option Time
  deriving DecidableEq, Repr

/--
Which rule decides whether a row is the landed one. The engine uses `exact`. `wholeMillis` is the
rule that commit `f30bb90` replaced. It is here so the build can show what it got wrong.
-/
inductive LandingRule where
  | exact
  | wholeMillis
  deriving DecidableEq, Repr

/--
`Landing.isInRowFrom`: whether a row fetched at `time` can be the landed one, or comes from no
fetch. `match` is Kotlin's exhaustive `when`.
-/
def Landing.isInRowFrom (rule : LandingRule) (landing : Landing) (time : Option Time) : Bool :=
  match time with
  | none => true
  | some t =>
    match rule, landing.fetchedAt with
    | .exact, some f => t == f || t == cutTo 1000 f || t == cutTo 1000000 f
    | .exact, none => false
    | .wholeMillis, some f => epochMillis t == epochMillis f
    | .wholeMillis, none => false

/-- `TruthRead`: a key's truth as one read gave it, and how many landings came before the read. -/
structure TruthRead where
  truth : Option Fetched
  landings : Nat
  deriving DecidableEq, Repr

/--
`CommittedMutation`: the record of a sent change. It keeps only the fields the projection reads.
`folded` is `FoldedValue`: `none` is no fold, `some none` is a fold that left nothing stored, and
`some (some v)` is a fold written as `v`.
-/
structure Record where
  change : ChangeId
  mutation : Mutation
  sentAt : Time
  truth : Option Fetched
  replaced : Bool
  folded : Option (Option Value) := none
  hasValue : Bool := true
  answerUnknown : Bool := false
  landing : Option Landing := none
  deriving DecidableEq, Repr

/--
`CommittedMutation.isHeldBy`: whether `stored` already holds this change, since its commit wrote
it or the newest fetch folded it in. `stored.map (·.value)` is `stored?.value`.
-/
def Record.isHeldBy (record : Record) (stored : Option Fetched) : Bool :=
  let storedValue := stored.map (·.value)
  (record.hasValue && record.truth.map (·.value) == storedValue) ||
    record.folded == some storedValue

/-- `CommittedMutation.landedIn`: whether this change landed in the row that `read` gave. -/
def Record.landedIn (rule : LandingRule) (record : Record) (read : TruthRead) : Bool :=
  match record.landing with
  | none => false
  | some landing =>
    decide (landing.number ≤ read.landings) &&
      landing.isInRowFrom rule (read.truth.bind (·.fetchedAt))

/-- `OutboxStatus`, without the failure text. -/
inductive RowStatus where
  | queued
  | sending
  | failed
  | sent
  | discarded
  deriving DecidableEq, Repr

/-- `OutboxEntry`: one row of the outbox list, with the fields the projection reads. -/
structure Row where
  id : ChangeId
  mutation : Mutation
  status : RowStatus
  sentAt : Option Time := none
  committed : Bool := false
  deriving DecidableEq, Repr

/--
`OutboxEntry.shows`: whether a row the set knows nothing about shows its change over `stored`.
-/
def Row.shows (row : Row) (stored : Option Fetched) : Bool :=
  match row.status with
  | .queued => true
  | .sending => true
  | .sent =>
    !row.committed &&
      (match row.sentAt, stored.bind (·.fetchedAt) with
      | some sentAt, some fetchedAt => !isAfterSend fetchedAt sentAt
      | _, _ => true)
  | .failed => false
  | .discarded => false

/-- `MutationStatus`: what the set last did or learned of a change. -/
inductive KnownKind where
  | pending
  | handedOff
  | sent
  | failed
  | dropped
  deriving DecidableEq, Repr

/-- `MutationStatus.shows`. -/
def KnownKind.shows : KnownKind → Bool
  | .pending => true
  | .handedOff => true
  | .sent => true
  | .failed => false
  | .dropped => false

/--
`KnownMutation`: what the set knows of one change. `kind` is its newest mark, else its settled
state, else `none`.
-/
structure Known where
  id : ChangeId
  mutation : Mutation
  kind : Option KnownKind
  deriving DecidableEq, Repr

/--
`KeySlice`: one key's rows in queue order, its known changes in the order the set learned of them,
and its records in commit order.
-/
structure Slice where
  rows : List Row := []
  known : List Known := []
  committed : List Record := []
  deriving DecidableEq, Repr

/-- `OptimisticProjection.Planned`: one change a plan applies. -/
structure Planned where
  change : ChangeId
  mutation : Mutation
  waits : Bool := true
  deriving DecidableEq, Repr

/-- `OptimisticProjection.Plan`: the value a view starts from and the changes it applies on top. -/
structure Plan where
  start : Option Fetched
  changes : List Planned
  deriving DecidableEq, Repr

/-! ## Projection -/

/--
The last element of a list that satisfies `p`, with the elements after it. `none` when no element
does. Kotlin's `indexOfLast` gives an index, and this gives what the index is used for.

`{α : Type}` is a type parameter, like `<A>` in Kotlin. `α × List α` is a pair.
-/
def splitAtLast {α : Type} (p : α → Bool) : List α → Option (α × List α)
  | [] => none
  | x :: xs =>
    match splitAtLast p xs with
    | some found => some found
    | none =>
      if p x then
        some (x, xs)
      else
        none

/-- The plan entry that applies a record's change again. -/
def Record.planned (record : Record) : Planned :=
  { change := record.change, mutation := record.mutation, waits := !record.answerUnknown }

/--
Whether a truth with this fetch time can lack a change sent at `sentAt`: it was never fetched, or
fetched no later than the send. Follows `stored?.fetchedAt.let { it == null || it <= sentAt }`.
-/
def mayLack (stored : Option Fetched) (sentAt : Time) : Bool :=
  match stored.bind (·.fetchedAt) with
  | none => true
  | some fetchedAt => decide (fetchedAt ≤ sentAt)

/--
The records after the newest one that `stored` holds. Every record up to that one is in the truth.
Follows `held` in `sentPlan`.
-/
def afterHeld (stored : Option Fetched) (sent : List Record) : List Record :=
  match splitAtLast (fun record => record.isHeldBy stored) sent with
  | some (_, rest) => rest
  | none => sent

/--
The records whose change the truth of `read` may lack: those after the held one that did not land
in this row and that the truth was not fetched after. Follows `missing` in `sentPlan`.
-/
def missing (rule : LandingRule) (read : TruthRead) (sent : List Record) : List Record :=
  (afterHeld read.truth sent).filter fun record =>
    !record.landedIn rule read && mayLack read.truth record.sentAt

/--
`OptimisticProjection.sentPlan`: the plan that puts back on the truth of `read` every sent change
it may lack, oldest first.

If one of the missing records is a server answer, the newest answer replaces the truth and only
the changes after it apply again.
-/
def sentPlan (rule : LandingRule) (read : TruthRead) (sent : List Record) : Plan :=
  let missing := missing rule read sent
  match splitAtLast (fun record => record.replaced && record.hasValue) missing with
  | some (answer, rest) => { start := answer.truth, changes := rest.map Record.planned }
  | none => { start := read.truth, changes := missing.map Record.planned }

/-- The known kind of change `id` in a slice. Follows `slice.known[change]?.kind`. -/
def Slice.kindOf (slice : Slice) (id : ChangeId) : Option KnownKind :=
  (slice.known.find? fun known => known.id == id).bind (·.kind)

/--
`OptimisticProjection.plan`: records first, then the list's rows in queue order, then the changes
the set knows that the list does not show yet.
-/
def plan (rule : LandingRule) (read : TruthRead) : Option Slice → Plan
  | none => { start := read.truth, changes := [] }
  | some slice =>
    let sent := sentPlan rule read slice.committed
    let recorded := slice.committed.map (·.change)
    let listed := slice.rows.map (·.id)
    let shownRows :=
      slice.rows.filter fun row =>
        !recorded.contains row.id &&
          (match slice.kindOf row.id with
          | some kind => kind.shows
          | none => row.shows read.truth)
    let unlisted :=
      slice.known.filter fun known =>
        known.kind.map KnownKind.shows == some true &&
          !recorded.contains known.id && !listed.contains known.id
    { start := sent.start
      changes :=
        sent.changes ++
          shownRows.map (fun row => { change := row.id, mutation := row.mutation }) ++
          unlisted.map (fun known => { change := known.id, mutation := known.mutation }) }

/--
`OptimisticProjection.applied`: `stored` with `mutation` applied. It keeps the fetch time and the
stale flag, and a value built over nothing stored was never fetched. `{ fetched with value := v }`
is Kotlin's `fetched.copy(value = v)`.
-/
def applied (stored : Option Fetched) (mutation : Mutation) : Option Fetched :=
  match applyMutation (stored.map (·.value)) mutation with
  | none => none
  | some value =>
    match stored with
    | some fetched => some { fetched with value := value }
    | none => some { value := value, fetchedAt := none }

/--
`OptimisticProjection.project`: the plan's start with each of its changes applied in order.
`foldl` is Kotlin's `fold`.
-/
def project (plan : Plan) : Option Fetched :=
  plan.changes.foldl (fun result planned => applied result planned.mutation) plan.start

/-- `OptimisticProjection.withSent`: the truth with every sent change it may lack put back. -/
def withSent (rule : LandingRule) (read : TruthRead) (sent : List Record) : Option Fetched :=
  project (sentPlan rule read sent)

/--
How many copies of change `c` a stored value holds. Nothing stored holds none. The laws and the
regression theorems count copies, so they can tell a lost change (none) from one applied twice.
-/
def copies (c : ChangeId) (stored : Option Fetched) : Nat :=
  ((stored.map (·.value)).getD []).count c

end DataCore.Projection
