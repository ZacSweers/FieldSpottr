-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0

/-!
# List helpers the models share

Each recurses on the list itself, so Lean's kernel can run it inside a `by decide` proof.
-/

namespace DataCore

/-- `f` applied to the item at `index`, with the other items unchanged. -/
def update {α : Type} (f : α → α) : Nat → List α → List α
  | _, [] => []
  | 0, item :: rest => f item :: rest
  | index + 1, item :: rest => item :: update f index rest

/-- Each item with its position, counted from `first`. -/
def indexed {α : Type} : List α → Nat → List (Nat × α)
  | [], _ => []
  | item :: rest, first => (first, item) :: indexed rest (first + 1)

/-- Whether each number is larger than the one before it. -/
def ascending : List Nat → Bool
  | first :: second :: rest => decide (first < second) && ascending (second :: rest)
  | _ => true

end DataCore
