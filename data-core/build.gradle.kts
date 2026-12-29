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
    // Lincheck is a JVM model checker, so its tests and the model-checked races run here only
    jvmTest { dependencies { implementation(libs.lincheck) } }
  }
}
