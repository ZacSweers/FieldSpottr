// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.lincheck

import java.io.File
import java.io.RandomAccessFile

/**
 * Runs [check], which is one Lincheck run, and fails if Lincheck logged an internal error during
 * it.
 *
 * Lincheck 4.0 can lose track of a coroutine's calls. It then logs an `[ERROR]` line, goes on, and
 * can still report a pass. A pass after such an error proves nothing, and the log is the only place
 * that tells of it. The build points Lincheck's log at a file with the `lincheck.logFile` system
 * property, and this reads what the run added to it.
 */
internal fun failOnLincheckError(check: () -> Unit) {
  val path =
    checkNotNull(System.getProperty(LOG_FILE_PROPERTY)) {
      "Run Lincheck tests through Gradle, which sets the $LOG_FILE_PROPERTY system property"
    }
  val log = File(path)
  // Lincheck creates the file when it first logs, so it can be missing here
  val before = log.length()
  check()
  val added =
    if (log.length() > before) {
      RandomAccessFile(log, "r").use { file ->
        file.seek(before)
        ByteArray((file.length() - before).toInt()).also(file::readFully).decodeToString()
      }
    } else {
      ""
    }
  added
    .lineSequence()
    .firstOrNull { it.startsWith(ERROR_TAG) }
    ?.let { line ->
      throw AssertionError(
        "Lincheck logged an internal error, so this run proves nothing: $line (see $log)"
      )
    }
}

private const val LOG_FILE_PROPERTY = "lincheck.logFile"
private const val ERROR_TAG = "[ERROR]"
