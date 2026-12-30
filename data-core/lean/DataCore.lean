-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Finding
import DataCore.Lists
import DataCore.OutboxCommit
import DataCore.OutboxCommitGraph
import DataCore.OutboxCommitRegressions
import DataCore.OutboxLines
import DataCore.OutboxLinesGraph
import DataCore.OutboxLinesRegressions
import DataCore.OutboxRetries
import DataCore.OutboxRetriesGraph
import DataCore.OutboxRetriesRegressions
import DataCore.OutboxStore
import DataCore.OutboxStoreGraph
import DataCore.OutboxStoreRegressions
import DataCore.Projection
import DataCore.ProjectionCases
import DataCore.ProjectionLaws
import DataCore.ProjectionRegressions
import DataCore.QueryGroup
import DataCore.QueryGroupGraph
import DataCore.QueryGroupProof
import DataCore.QueryGroupRefinement
import DataCore.QueryGroupRegressions
import DataCore.QueryFetch
import DataCore.QueryFetchGraph
import DataCore.QueryFetchRegressions
import DataCore.ReleaseTail
import DataCore.Runner
import DataCore.RunnerGraph
import DataCore.RunnerProof
import DataCore.RunnerRefinement
import DataCore.RunnerRegressions
import DataCore.Search

/-!
Lean models of data-core rules. Each module models one part of the engine and states what the
build checks about it.
-/
