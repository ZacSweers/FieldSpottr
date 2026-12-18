// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
@file:OptIn(ExperimentalKotlinGradlePluginApi::class)

import dev.zacsweers.metro.gradle.DelicateMetroGradleApi
import dev.zacsweers.metro.gradle.MetroPluginExtension
import dev.zacsweers.metro.gradle.RequiresIdeSupport
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode
import org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget

val catalog = rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs")

pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
  configure<KotlinMultiplatformExtension> {
    jvmToolchain(catalog.findVersion("jvmTarget").get().toString().toInt())

    // Reports an ignored result of any function in this build, in test code too. A function whose
    // result is optional takes @IgnorableReturnValue, and a call site drops one with `val _ =`.
    returnValueCheckerMode = ReturnValueCheckerMode.Full

    compilerOptions {
      progressiveMode = true
      optIn.add("kotlin.time.ExperimentalTime")
      freeCompilerArgs.addAll("-Xexpect-actual-classes")
    }

    pluginManager.withPlugin("org.jetbrains.compose") {
      compilerOptions.optIn.addAll(
        "androidx.compose.material3.ExperimentalMaterial3Api",
        "androidx.compose.foundation.ExperimentalFoundationApi",
      )
    }

    targets.withType<KotlinJvmTarget>().configureEach {
      compilerOptions { configureCommonJvmCompilerOptions() }
    }

    pluginManager.withPlugin("dev.zacsweers.metro") {
      compilerOptions { optIn.add("dev.zacsweers.metro.ExperimentalMetroCoroutinesApi") }
      afterEvaluate {
        configure<MetroPluginExtension> {
          @OptIn(DelicateMetroGradleApi::class, RequiresIdeSupport::class)
          enableTopLevelFunctionInjection.set(true)
        }
      }
    }
  }
}
