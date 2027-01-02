-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0

/-!
# A proof of the query group's rule for schedules of any length

The searches in `QueryGroupGraph.lean` try every schedule of a few small worlds. This file proves
the group's main rule for every schedule, however long: whenever no write and no store call holds
the lock, the row holds the server's count.

The proof is about a small model, `Group`, with one query, its fetches and the group's writes.
It keeps only what the rule needs: the two counts, the generation, who holds the lock, and the
request in flight. `QueryGroupRefinement.lean` checks, by search in a few small worlds, that every
step of the larger model in `QueryGroup.lean` either changes nothing this model can see or is a
step of this one. So the proof is about this model for any schedule, and about the larger model
only as far as that search goes.

A proof by induction has two parts. `good` is a statement about one state that is true at the
start. `good_step` shows that no step can make it false. `good_run` then follows a whole schedule
one step at a time.
-/

namespace DataCore.QueryGroup.Core

/-- Who holds the group's lock. -/
inductive Lock where
  | free
  /-- A write, before its server call. -/
  | beforeCommit
  /-- A write, after its server call and before it edits the row. -/
  | afterCommit
  /-- A fetch, in the store call for `answer`. -/
  | storing (answer : Nat)
  deriving DecidableEq, Repr

/-- A request in flight: the generation it was sent in, and the count it read, once it has. -/
structure Request where
  sentIn : Nat
  answer : Option Nat
  deriving DecidableEq, Repr

structure Group where
  /-- The completions the server holds. -/
  server : Nat := 0
  /-- The count in the query's row. -/
  stored : Nat := 0
  /-- How many writes have taken the lock. -/
  generation : Nat := 0
  lock : Lock := .free
  request : Option Request := none
  deriving DecidableEq, Repr

/-- One step of the engine. -/
inductive Step where
  /-- A fetch notes the generation, with the lock free, and sends its request. -/
  | send
  /-- The request reads the server. -/
  | read
  /-- A fetch takes the free lock and compares generations. A request from an older one is dropped. -/
  | check
  /-- The store call writes the answer and the fetch gives the lock back. -/
  | store
  /-- A write takes the free lock, which starts a new generation. -/
  | begin
  /-- The write's server call. -/
  | commit
  /-- The write edits the row and gives the lock back. -/
  | edit
  deriving DecidableEq, Repr

/--
The state after one step, or `none` when the step can't happen now. With `checks` false, a fetch
stores its answer whatever generation it was sent in.
-/
def step (checks : Bool) (g : Group) : Step → Option Group
  | .send =>
    match g.lock, g.request with
    | .free, none => some { g with request := some { sentIn := g.generation, answer := none } }
    | _, _ => none
  | .read =>
    match g.request with
    | some { sentIn, answer := none } =>
      some { g with request := some { sentIn, answer := some g.server } }
    | _ => none
  | .check =>
    match g.lock, g.request with
    | .free, some { sentIn, answer := some answer } =>
      if !checks || sentIn == g.generation then
        some { g with lock := .storing answer, request := none }
      else
        some { g with request := none }
    | _, _ => none
  | .store =>
    match g.lock with
    | .storing answer => some { g with stored := answer, lock := .free }
    | _ => none
  | .begin =>
    match g.lock with
    | .free => some { g with lock := .beforeCommit, generation := g.generation + 1 }
    | _ => none
  | .commit =>
    match g.lock with
    | .beforeCommit => some { g with server := g.server + 1, lock := .afterCommit }
    | _ => none
  | .edit =>
    match g.lock with
    | .afterCommit => some { g with stored := g.stored + 1, lock := .free }
    | _ => none

/-- The state after the steps of a schedule, in order, or `none` when one of them can't happen. -/
def run (checks : Bool) : Group → List Step → Option Group
  | g, [] => some g
  | g, next :: rest =>
    match step checks g next with
    | some after => run checks after rest
    | none => none

/--
What is true of every state the engine's design can reach. It has two parts.

The first is about the row. It holds the server's count, except between a write's server call and
its row edit, where it is one behind. An answer in a store call is the server's count too.

The second is about the request in flight. It was sent in this generation or an older one. If it
was sent in this one, then no write has taken the lock since, so the lock is free and any answer
it read is still the server's count. This part is what makes the generation check enough.

`Prop` is the type of statements. Unlike a `Bool`, a `Prop` doesn't have to be computable, and a
theorem is a function that builds a proof of one.
-/
def good (g : Group) : Prop :=
  (match g.lock with
    | .free => g.stored = g.server
    | .beforeCommit => g.stored = g.server
    | .afterCommit => g.stored + 1 = g.server
    | .storing answer => g.stored = g.server ∧ answer = g.server) ∧
    (match g.request with
    | none => True
    | some request =>
      request.sentIn ≤ g.generation ∧
        (request.sentIn = g.generation →
          g.lock = .free ∧
            match request.answer with
            | none => True
            | some answer => answer = g.server))

/-- The start is good: both counts are 0, the lock is free and no request is in flight. -/
theorem good_start : good {} := by
  simp [good]

/--
No step of the engine's design makes a good state bad.

The proof splits the state into its fields, then looks at every step in every kind of state. In
each case `simp` computes what the step does and `omega` settles what is left about the numbers.
-/
theorem good_step {g after : Group} {next : Step} (h : good g) (hs : step true g next = some after) :
    good after := by
  rcases g with ⟨server, stored, generation, lock, request⟩
  cases next <;> cases lock <;> rcases request with _ | ⟨sentIn, _ | answer⟩ <;>
    simp [step] at hs <;> (try split at hs) <;> (try simp at hs) <;> (try subst hs) <;>
    simp_all [good] <;> omega

/-- A good state stays good through a whole schedule. -/
theorem good_run :
    ∀ (schedule : List Step) (g after : Group), good g → run true g schedule = some after → good after
  | [], g, after, h, hr => by
    simp [run] at hr
    subst hr
    exact h
  | next :: rest, g, after, h, hr => by
    simp only [run] at hr
    split at hr
    · rename_i middle hstep
      exact good_run rest middle after (good_step h hstep) hr
    · simp at hr

/--
After any schedule, of any length, a free lock means the row holds the server's count. No
completion is lost and none is counted twice.
-/
theorem stored_matches_server (schedule : List Step) (g : Group)
    (h : run true {} schedule = some g) (free : g.lock = .free) : g.stored = g.server := by
  have reached := good_run schedule {} g good_start h
  simp [good, free] at reached
  exact reached.1

/-- After any schedule the row never holds more completions than the server. -/
theorem never_counts_twice (schedule : List Step) (g : Group) (h : run true {} schedule = some g) :
    g.stored ≤ g.server := by
  have reached := good_run schedule {} g good_start h
  rcases g with ⟨server, stored, generation, lock, request⟩
  cases lock <;> simp_all [good] <;> omega

/--
The theorems need the generation check. Without it, an answer from before a write is stored
after the write's edit, and the row is one completion behind with the lock free.
-/
theorem unchecked_losesCompletion :
    (run false {} [.send, .read, .begin, .commit, .edit, .check, .store]).map
        (fun g => g.lock == .free && g.stored != g.server) =
      some true := by
  decide

end DataCore.QueryGroup.Core
