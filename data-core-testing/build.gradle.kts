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
    namespace = "dev.zacsweers.fieldspottr.data.core.testing"
    withHostTest {}
  }
  jvm()
  iosArm64()
  iosSimulatorArm64()

  sourceSets {
    jvmMain { dependencies { api(kotlin("test-junit")) } }
    androidMain { dependencies { api(kotlin("test-junit")) } }
    commonMain {
      dependencies {
        api(project(":data-core"))
        api(kotlin("test"))
        api(libs.coroutines.test)
        implementation(libs.kotlinx.immutable)
        implementation(libs.turbine)
        implementation(libs.assertk)
      }
    }
  }
}
