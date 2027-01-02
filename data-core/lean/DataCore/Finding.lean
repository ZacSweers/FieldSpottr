-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0

/-! The report line that every bounded search returns, so `lake exe check-models` prints them alike. -/

namespace DataCore

/-- One line of a search report, and whether the search came out as it must. -/
structure Finding where
  ok : Bool
  line : String

end DataCore
