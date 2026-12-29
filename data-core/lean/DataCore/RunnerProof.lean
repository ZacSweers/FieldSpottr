-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0

/-!
# A proof of the runner's key rule for schedules of any length

The searches in `RunnerGraph.lean` try every schedule of a few small worlds. This file proves the
rules of one key for every schedule, however long and with however many commands:

* At most one block holds the key at a time.
* No block starts while a command ahead of it still waits, so blocks start in call order.
* A command that was replaced or cancelled while it waited never starts.

The proof is about a small model of the runner's mechanism for one key. Each command has a
`Claim`, which the runner sets once: a command that takes its turn claims `started`, and a newer
command or the caller's cancel claims it `superseded` first. A command's turn comes by the rule of
`waitForTurn` in `RealActionRunner.kt`: it waits for the commands ahead of it, newest first, up to
one that started and has given up the key.

The model doesn't say which commands a new one replaces. A `claim` step can replace any waiting
command at any time, so the proof holds for every mode and every join or pass rule.

`RunnerRefinement.lean` checks, by search in the worlds the Kotlin test replays, that every step
of the larger model in `Runner.lean` is a run of this model's steps on each key. So the proof is
about this model for any schedule, and about the larger model only as far as that search goes.

A proof by induction has two parts. `good` is a statement about one state that is true at the
start. `good_step` shows that no step can make it false. `good_run` then follows a whole schedule
one step at a time.
-/

namespace DataCore.Runner.Core

/-- What became of a command's turn. The runner sets it once, with a compare-and-set. -/
inductive Claim where
  /-- It waits for its turn. -/
  | undecided
  /-- A newer command replaced it, or its caller cancelled it, before it started. -/
  | superseded
  /-- Its block started. -/
  | started
  deriving DecidableEq, Repr

/-- One command on the key. -/
structure Command where
  claim : Claim := .undecided
  /--
  Whether it has given up the key. A block gives it up when it ends, or earlier if it's built to.
  A command that never started gives it up when its cancelled coroutine ends.
  -/
  released : Bool := false
  deriving DecidableEq, Repr

/-!
A key's line is a `List Command` with the newest command first, so the tail of the list after a
command is the commands ahead of it. A command's number is how many commands are ahead of it,
which never changes.
-/

/--
Whether a command's turn has come, given the commands ahead of it. Each one has given up the key,
up to the first that started. That one only started once everything ahead of it had given up the
key, so the walk can stop there.
-/
def ready : List Command → Bool
  | [] => true
  | c :: ahead => c.released && (c.claim == .started || ready ahead)

/--
Changes command number `k` with `f`, which also sees the commands ahead of it. `none` when the
line has no such command or `f` refuses.
-/
def change (k : Nat) (f : Command → List Command → Option Command) :
    List Command → Option (List Command)
  | [] => none
  | c :: ahead =>
    if ahead.length = k then
      match f c ahead with
      | some changed => some (changed :: ahead)
      | none => none
    else
      match change k f ahead with
      | some rest => some (c :: rest)
      | none => none

/-- A waiting command is replaced or cancelled. -/
def claimIt (c : Command) (_ : List Command) : Option Command :=
  if c.claim = .undecided then some { c with claim := .superseded } else none

/-- A waiting command takes its turn. With `checks` false it doesn't wait for the ones ahead. -/
def startIt (checks : Bool) (c : Command) (ahead : List Command) : Option Command :=
  if c.claim = .undecided ∧ (ready ahead = true ∨ checks = false) then
    some { c with claim := .started }
  else
    none

/-- A block that started gives up the key. -/
def finishIt (c : Command) (_ : List Command) : Option Command :=
  if c.claim = .started ∧ c.released = false then some { c with released := true } else none

/-- The coroutine of a replaced or cancelled command ends. -/
def dropIt (c : Command) (_ : List Command) : Option Command :=
  if c.claim = .superseded ∧ c.released = false then some { c with released := true } else none

/-- One step of the runner on this key. -/
inductive Step where
  /-- A new command joins the line. -/
  | submit
  /-- Command `k` is replaced or cancelled while it waits. -/
  | claim (k : Nat)
  /-- Command `k` takes its turn and its block starts. -/
  | start (k : Nat)
  /-- The block of command `k` gives up the key. -/
  | finish (k : Nat)
  /-- The coroutine of command `k`, which never started, ends. -/
  | drop (k : Nat)
  deriving DecidableEq, Repr

/-- The line after one step, or `none` when the step can't happen now. -/
def step (checks : Bool) (line : List Command) : Step → Option (List Command)
  | .submit => some ({} :: line)
  | .claim k => change k claimIt line
  | .start k => change k (startIt checks) line
  | .finish k => change k finishIt line
  | .drop k => change k dropIt line

/-- The line after the steps of a schedule, in order, or `none` when one of them can't happen. -/
def run (checks : Bool) : List Command → List Step → Option (List Command)
  | line, [] => some line
  | line, next :: rest =>
    match step checks line next with
    | some after => run checks after rest
    | none => none

/-! ## What stays true -/

/--
What is true of every line the runner's design can reach. For each command:

* If it started, every command ahead of it has given up the key.
* If it has given up the key, it started or was replaced first.

`Prop` is the type of statements. `∧` is "and", `→` is "implies" and `≠` is "isn't".
-/
def good : List Command → Prop
  | [] => True
  | c :: ahead =>
    (c.claim = .started → ahead.all (·.released) = true) ∧
      (c.released = true → c.claim ≠ .undecided) ∧ good ahead

/--
The turn rule is enough. When a command's turn has come in a good line, every command ahead of it
has given up the key, including the ones the walk never looked at.

The proof follows the walk. At a command that started, `good` covers everything ahead of it. At
any other, the walk goes on, and so does the proof, with `ready_released` for the shorter line.
-/
theorem ready_released :
    ∀ (ahead : List Command), good ahead → ready ahead = true → ahead.all (·.released) = true
  | [], _, _ => by simp
  | c :: rest, hg, hr => by
    simp only [good] at hg
    simp only [ready, Bool.and_eq_true, Bool.or_eq_true, beq_iff_eq] at hr
    obtain ⟨hstarted, _, hrest⟩ := hg
    rcases hr with ⟨hrel, hst | hrd⟩
    · simp [hrel, hstarted hst]
    · simp [hrel, ready_released rest hrest hrd]

/-- A change that never takes a key back leaves a line that had given up every key that way. -/
theorem change_released {k : Nat} {f : Command → List Command → Option Command}
    (hrel : ∀ c ahead changed, f c ahead = some changed → c.released = true → changed.released = true) :
    ∀ (line after : List Command),
      change k f line = some after → line.all (·.released) = true → after.all (·.released) = true
  | [], _, h, _ => by simp [change] at h
  | c :: ahead, after, h, hall => by
    simp only [List.all_cons, Bool.and_eq_true] at hall
    simp only [change] at h
    split at h
    · split at h
      · rename_i changed hf
        cases h
        simp [hrel c ahead changed hf hall.1, hall.2]
      · cases h
    · split at h
      · rename_i rest hrest
        cases h
        simp [hall.1, change_released hrel ahead rest hrest hall.2]
      · cases h

/--
A change keeps a line good when it never takes a key back and leaves its own command good. The
commands behind the changed one only need the ones ahead of them to have kept giving up the key.
-/
theorem change_good {k : Nat} {f : Command → List Command → Option Command}
    (hrel : ∀ c ahead changed, f c ahead = some changed → c.released = true → changed.released = true)
    (hgood : ∀ c ahead changed, f c ahead = some changed → good (c :: ahead) → good (changed :: ahead)) :
    ∀ (line after : List Command), change k f line = some after → good line → good after
  | [], _, h, _ => by simp [change] at h
  | c :: ahead, after, h, hg => by
    simp only [change] at h
    split at h
    · split at h
      · rename_i changed hf
        cases h
        exact hgood c ahead changed hf hg
      · cases h
    · split at h
      · rename_i rest hrest
        cases h
        simp only [good] at hg ⊢
        obtain ⟨hstarted, hreleased, hahead⟩ := hg
        exact
          ⟨fun hst => change_released hrel ahead rest hrest (hstarted hst), hreleased,
            change_good hrel hgood ahead rest hrest hahead⟩
      · cases h

/-- The empty line is good. -/
theorem good_start : good [] := by
  simp [good]

/--
No step of the runner's design makes a good line bad.

A new command waits and has given up nothing, so it adds nothing to check. Each other step changes
one command, and `change_good` asks two things of it. `start` is the one that needs the turn rule,
through `ready_released`.
-/
theorem good_step {line after : List Command} {next : Step} (h : good line)
    (hs : step true line next = some after) : good after := by
  cases next with
  | submit =>
    simp only [step] at hs
    cases hs
    simp [good, h]
  | claim k =>
    refine change_good ?_ ?_ line after hs h
    · intro c ahead changed hf hrel
      simp only [claimIt] at hf
      split at hf <;> cases hf
      exact hrel
    · intro c ahead changed hf hg
      simp only [claimIt] at hf
      split at hf <;> cases hf
      simp only [good] at hg ⊢
      exact ⟨by simp, by simp, hg.2.2⟩
  | start k =>
    refine change_good ?_ ?_ line after hs h
    · intro c ahead changed hf hrel
      simp only [startIt] at hf
      split at hf <;> cases hf
      exact hrel
    · intro c ahead changed hf hg
      simp only [startIt] at hf
      split at hf
      · rename_i hturn
        cases hf
        simp only [good] at hg ⊢
        have hready : ready ahead = true := by
          rcases hturn.2 with hready | hunchecked
          · exact hready
          · simp at hunchecked
        exact ⟨fun _ => ready_released ahead hg.2.2 hready, by simp, hg.2.2⟩
      · cases hf
  | finish k =>
    refine change_good ?_ ?_ line after hs h
    · intro c ahead changed hf _
      simp only [finishIt] at hf
      split at hf <;> cases hf
      rfl
    · intro c ahead changed hf hg
      simp only [finishIt] at hf
      split at hf
      · rename_i hruns
        cases hf
        simp only [good] at hg ⊢
        exact ⟨fun _ => hg.1 hruns.1, by simp [hruns.1], hg.2.2⟩
      · cases hf
  | drop k =>
    refine change_good ?_ ?_ line after hs h
    · intro c ahead changed hf _
      simp only [dropIt] at hf
      split at hf <;> cases hf
      rfl
    · intro c ahead changed hf hg
      simp only [dropIt] at hf
      split at hf
      · rename_i hdropped
        cases hf
        simp only [good] at hg ⊢
        exact ⟨by simp [hdropped.1], by simp [hdropped.1], hg.2.2⟩
      · cases hf

/-- A good line stays good through a whole schedule. -/
theorem good_run :
    ∀ (schedule : List Step) (line after : List Command),
      good line → run true line schedule = some after → good after
  | [], line, after, h, hr => by
    simp [run] at hr
    subst hr
    exact h
  | next :: rest, line, after, h, hr => by
    simp only [run] at hr
    split at hr
    · rename_i middle hstep
      exact good_run rest middle after (good_step h hstep) hr
    · simp at hr

/-! ## One block at a time -/

/-- How many blocks hold the key: the commands that started and haven't given it up. -/
def holders (line : List Command) : Nat :=
  (line.filter fun c => c.claim == .started && !c.released).length

/-- A line where every command has given up the key has no holder. -/
theorem released_holders :
    ∀ (line : List Command), line.all (·.released) = true → holders line = 0
  | [], _ => by simp [holders]
  | c :: rest, h => by
    simp only [List.all_cons, Bool.and_eq_true] at h
    have ih := released_holders rest h.2
    simp only [holders] at ih ⊢
    simp [h.1, ih]

/--
A good line has at most one holder. If the newest command holds the key, every command ahead of
it has given it up. If it doesn't, the holders are those of the line ahead.
-/
theorem good_holders : ∀ (line : List Command), good line → holders line ≤ 1
  | [], _ => by simp [holders]
  | c :: rest, h => by
    simp only [good] at h
    have ih := good_holders rest h.2.2
    by_cases hholds : (c.claim == .started && !c.released) = true
    · have hstarted : c.claim = .started := by
        simp only [Bool.and_eq_true, beq_iff_eq] at hholds
        exact hholds.1
      have hnone := released_holders rest (h.1 hstarted)
      simp only [holders] at hnone ⊢
      simp [hholds, hnone]
    · simp only [holders] at ih ⊢
      simp [hholds, ih]

/-- After any schedule, of any length, at most one block holds the key. -/
theorem one_block_holds_the_key (schedule : List Step) (line : List Command)
    (h : run true [] schedule = some line) : holders line ≤ 1 :=
  good_holders line (good_run schedule [] line good_start h)

/-! ## Call order -/

/--
Whether no command that started is behind one that still waits. A block that starts takes
`started`, so this says blocks start in call order.
-/
def inOrder : List Command → Prop
  | [] => True
  | c :: ahead => (c.claim = .started → ∀ a, a ∈ ahead → a.claim ≠ .undecided) ∧ inOrder ahead

/-- In a good line, every command that has given up the key has left the waiting state. -/
theorem released_decided :
    ∀ (line : List Command),
      good line → line.all (·.released) = true → ∀ a, a ∈ line → a.claim ≠ .undecided
  | [], _, _, a, ha => by simp at ha
  | c :: rest, hg, hall, a, ha => by
    simp only [good] at hg
    simp only [List.all_cons, Bool.and_eq_true] at hall
    rcases List.mem_cons.mp ha with hhead | htail
    · subst hhead
      exact hg.2.1 hall.1
    · exact released_decided rest hg.2.2 hall.2 a htail

theorem good_inOrder : ∀ (line : List Command), good line → inOrder line
  | [], _ => by simp [inOrder]
  | c :: rest, h => by
    simp only [good] at h
    simp only [inOrder]
    exact
      ⟨fun hstarted => released_decided rest h.2.2 (h.1 hstarted), good_inOrder rest h.2.2⟩

/-- After any schedule, no block has started while a command ahead of it still waited. -/
theorem blocks_start_in_call_order (schedule : List Step) (line : List Command)
    (h : run true [] schedule = some line) : inOrder line :=
  good_inOrder line (good_run schedule [] line good_start h)

/-! ## A replaced command never starts -/

/-- The claim of command number `k`, or `none` when the line has no such command. -/
def claimOf : List Command → Nat → Option Claim
  | [], _ => none
  | c :: ahead, k => if ahead.length = k then some c.claim else claimOf ahead k

/-- Only a command of the line has a claim. `<` on numbers is "less than". -/
theorem claimOf_lt :
    ∀ (line : List Command) (k : Nat) (claim : Claim), claimOf line k = some claim → k < line.length
  | [], _, _, h => by simp [claimOf] at h
  | c :: rest, k, claim, h => by
    simp only [claimOf] at h
    split at h
    · rename_i hlength
      simp [← hlength]
    · have := claimOf_lt rest k claim h
      simp only [List.length_cons]
      omega

/-- A change keeps the line's length. -/
theorem change_length {k : Nat} {f : Command → List Command → Option Command} :
    ∀ (line after : List Command), change k f line = some after → after.length = line.length
  | [], _, h => by simp [change] at h
  | c :: ahead, after, h => by
    simp only [change] at h
    split at h
    · split at h
      · cases h
        simp
      · cases h
    · split at h
      · rename_i rest hrest
        cases h
        simp [change_length ahead rest hrest]
      · cases h

/-- A change that leaves a `superseded` claim alone leaves every such claim of the line alone. -/
theorem change_keeps {k : Nat} {f : Command → List Command → Option Command}
    (hkeeps : ∀ c ahead changed, f c ahead = some changed → c.claim = .superseded →
      changed.claim = .superseded) (number : Nat) :
    ∀ (line after : List Command),
      change k f line = some after → claimOf line number = some .superseded →
        claimOf after number = some .superseded
  | [], _, h, _ => by simp [change] at h
  | c :: ahead, after, h, hc => by
    simp only [change] at h
    simp only [claimOf] at hc
    split at h
    · split at h
      · rename_i changed hf
        cases h
        simp only [claimOf]
        split at hc
        · rename_i hnumber
          simp only [hnumber, ite_true]
          simp only [Option.some.injEq] at hc
          simp [hkeeps c ahead changed hf hc]
        · rename_i hnumber
          simp only [hnumber, ite_false]
          exact hc
      · cases h
    · split at h
      · rename_i rest hrest
        cases h
        simp only [claimOf, change_length ahead rest hrest]
        split at hc
        · rename_i hnumber
          simp only [hnumber, ite_true]
          exact hc
        · rename_i hnumber
          simp only [hnumber, ite_false]
          exact change_keeps hkeeps number ahead rest hrest hc
      · cases h

/--
No step changes a `superseded` claim. Each step that changes a claim asks for `undecided` first,
as the runner's compare-and-set does.
-/
theorem step_keeps {checks : Bool} {line after : List Command} {next : Step} {number : Nat}
    (hs : step checks line next = some after) (hc : claimOf line number = some .superseded) :
    claimOf after number = some .superseded := by
  cases next with
  | submit =>
    simp only [step] at hs
    cases hs
    have hlt := claimOf_lt line number _ hc
    have hne : ¬line.length = number := by omega
    simp only [claimOf, hne, ite_false]
    exact hc
  | claim k =>
    refine change_keeps ?_ number line after hs hc
    intro c ahead changed hf hsuperseded
    simp only [claimIt] at hf
    split at hf <;> cases hf
    rfl
  | start k =>
    refine change_keeps ?_ number line after hs hc
    intro c ahead changed hf hsuperseded
    simp only [startIt] at hf
    split at hf
    · rename_i hturn
      simp [hsuperseded] at hturn
    · cases hf
  | finish k =>
    refine change_keeps ?_ number line after hs hc
    intro c ahead changed hf hsuperseded
    simp only [finishIt] at hf
    split at hf <;> cases hf
    exact hsuperseded
  | drop k =>
    refine change_keeps ?_ number line after hs hc
    intro c ahead changed hf hsuperseded
    simp only [dropIt] at hf
    split at hf <;> cases hf
    exact hsuperseded

/--
Once a command was replaced or cancelled while it waited, no schedule starts its block, however
long, and whether or not its turn would have come. This one doesn't need the turn rule, so it
holds with `checks` false too.
-/
theorem replaced_command_never_starts {checks : Bool} (number : Nat) :
    ∀ (schedule : List Step) (line after : List Command),
      run checks line schedule = some after → claimOf line number = some .superseded →
        claimOf after number = some .superseded
  | [], line, after, hr, hc => by
    simp [run] at hr
    subst hr
    exact hc
  | next :: rest, line, after, hr, hc => by
    simp only [run] at hr
    split at hr
    · rename_i middle hstep
      exact replaced_command_never_starts number rest middle after hr (step_keeps hstep hc)
    · simp at hr

/-! ## Why the turn rule is needed -/

/--
The first two theorems need the turn rule. Without it a second command starts while the first
still holds the key.
-/
theorem unchecked_turn_runsTwoBlocks :
    (run false [] [.submit, .start 0, .submit, .start 1]).map holders = some 2 := by
  decide

/-- The runner's design refuses that last step: command 1's turn hasn't come. -/
theorem turn_waitsForTheKey :
    run true [] [.submit, .start 0, .submit, .start 1] = none ∧
      (run true [] [.submit, .start 0, .submit, .finish 0, .start 1]).map holders = some 1 := by
  decide

end DataCore.Runner.Core
