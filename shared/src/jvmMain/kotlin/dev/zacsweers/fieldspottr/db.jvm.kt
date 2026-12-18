// Copyright (C) 2024 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr

import androidx.compose.runtime.Stable
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import java.sql.SQLException
import java.util.Properties
import kotlin.io.path.absolutePathString

@Stable
@Inject
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
class JvmSqlDriverFactory(private val appDirs: FSAppDirs) : SqlDriverFactory {
  override suspend fun create(
    schema: SqlSchema<QueryResult.AsyncValue<Unit>>,
    name: String,
  ): SqlDriver {
    val dbPath = appDirs.userConfig.resolve("$name.db")
    val driver = fileSqliteDriver(dbPath.toNioPath().absolutePathString())
    schema.create(driver).await()
    driver.ensureDbPermitOverlayColumns()
    driver.ensureOutboxRejectKeyColumn()
    return driver
  }
}

private suspend fun SqlDriver.ensureDbPermitOverlayColumns() {
  ensureColumn("dbPermit", "isOverlap", "INTEGER NOT NULL DEFAULT 0")
  ensureColumn("dbPermit", "advisory", "TEXT")
}

/** Adds the column from 5.sqm, since this driver creates the schema and never migrates it. */
internal suspend fun SqlDriver.ensureOutboxRejectKeyColumn() {
  ensureColumn("outboxRow", "rejectKey", "TEXT")
}

/**
 * Adds [column] to [table] unless the table has it. The ALTER fails when the column is there, which
 * is the usual case, since the schema creates a new table with it. A failure that leaves the column
 * missing, like a database another process has locked, is thrown.
 */
private suspend fun SqlDriver.ensureColumn(table: String, column: String, definition: String) {
  try {
    execute(null, "ALTER TABLE $table ADD COLUMN $column $definition", 0).await()
  } catch (e: SQLException) {
    if (!hasColumn(table, column)) {
      throw e
    }
  }
}

private suspend fun SqlDriver.hasColumn(table: String, column: String): Boolean =
  executeQuery(
      identifier = null,
      sql = "SELECT 1 FROM pragma_table_info('$table') WHERE name = '$column'",
      mapper = { cursor -> cursor.next() },
      parameters = 0,
    )
    .await()

/**
 * A driver for the database file at [path], with [properties]. Each transaction takes the write
 * lock before its first statement, as [ImmediateTransactionDriver] describes.
 */
internal fun fileSqliteDriver(
  path: String,
  properties: Properties = sqliteDriverProperties(),
): SqlDriver =
  ImmediateTransactionDriver(JdbcSqliteDriver(url = "jdbc:sqlite:$path", properties = properties))

/**
 * Settings for a file database. A connection waits up to the busy timeout for a lock. IMMEDIATE
 * applies only to transactions that JDBC begins. SQLDelight's driver begins its own with a plain
 * BEGIN, so [fileSqliteDriver] begins them with BEGIN IMMEDIATE instead.
 */
internal fun sqliteDriverProperties(): Properties =
  Properties().apply {
    setProperty("transaction_mode", "IMMEDIATE")
    setProperty("busy_timeout", "5000")
  }
