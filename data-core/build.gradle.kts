// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
plugins {
  alias(libs.plugins.agp.kotlin.multiplatform)
  alias(libs.plugins.kotlin.multiplatform)
  alias(libs.plugins.kotlin.plugin.serialization)
  id("fs.base")
  id("fs.android")
}

kotlin {
  compilerOptions { optIn.add("kotlinx.coroutines.ExperimentalCoroutinesApi") }
  android {
    namespace = "dev.zacsweers.fieldspottr.data.core"
    withHostTest {}
  }
  jvm()
  iosArm64()
  iosSimulatorArm64()

  sourceSets {
    commonMain {
      dependencies {
        api(libs.coroutines)
        api(libs.kotlinx.serialization.core)
        api(libs.kotlinx.serialization.json)
        api(libs.okio)
        api(libs.androidx.datastore.core.okio)
        implementation(libs.kotlinx.immutable)
      }
    }
    commonTest {
      dependencies {
        implementation(project(":data-core-testing"))
        implementation(kotlin("test"))
        implementation(libs.coroutines.test)
        implementation(libs.okio.fakefilesystem)
        implementation(libs.turbine)
        implementation(libs.assertk)
      }
    }
    // Lincheck is a JVM model checker, so its tests and the model-checked races compile here only
    jvmTest { dependencies { implementation(libs.lincheck) } }
  }
}

val jvmTest =
  tasks.named<Test>("jvmTest") {
    // These need Lincheck's model checker, which only `lincheckTest` turns on
    filter {
      excludeTestsMatching("*LincheckTest")
      excludeTestsMatching("*ModelCheckedRaceTest")
    }
  }

// Runs the races and the Lincheck tests under Lincheck's model checker. That search takes minutes,
// so it has a task of its own that `check` leaves out, and `jvmTest` runs the same races for rounds
// on real threads. A Kotlin test run (`testRuns`) always joins `check`, so this is a plain `Test`
// task over the classes that `jvmTest` compiles.
tasks.register<Test>("lincheckTest") {
  group = LifecycleBasePlugin.VERIFICATION_GROUP
  description = "Runs the race tests and the Lincheck tests under Lincheck's model checker."
  val compiled = jvmTest.get()
  classpath = compiled.classpath
  testClassesDirs = compiled.testClassesDirs
  javaLauncher = compiled.javaLauncher
  // A class of races is found by its name
  filter {
    includeTestsMatching("*RaceTest")
    includeTestsMatching("*LincheckTest")
  }
  // `raceTest` model-checks a race when this is set, and runs it for rounds in any other JVM
  systemProperty("fs.race.modelChecking", "true")

  // Lincheck logs an internal error and goes on, and a pass after one proves nothing. It writes its
  // log to this file so the tests can read it back and fail. The path is relative to the project,
  // and one file serves the task because it runs its tests in one JVM.
  val lincheckLog = "build/lincheck/lincheck.log"
  systemProperty("lincheck.logFile", lincheckLog)
  // The tests read warnings too, so no environment setting gets to turn them off
  systemProperty("lincheck.logLevel", "WARN")
  // The tests take every line of the file for their own JVM's, so an earlier run's file has to go
  val staleLog = layout.projectDirectory.file(lincheckLog).asFile
  doFirst {
    check(!staleLog.exists() || staleLog.delete()) { "Couldn't delete the old log $staleLog" }
  }

  // -Pfs_race_schedules=<n> makes the model checker try more schedules of each race
  providers.gradleProperty("fs_race_schedules").orNull?.let {
    systemProperty("fs.race.schedules", it)
  }
}
