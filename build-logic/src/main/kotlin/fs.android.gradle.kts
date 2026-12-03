// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
@file:OptIn(ExperimentalKotlinGradlePluginApi::class)

import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import com.android.build.api.dsl.Lint
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

val catalog = rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs")

/**
 * The compileSdk as `major.minor`, like `37.1`. Some AndroidX libraries, like Compose 1.13, require
 * a minor API level, and AGP sets it apart from the major level. The `fs` prefix keeps AGP's own
 * `compileSdkMinor` property from shadowing these names inside its extension blocks.
 */
val fsCompileSdkParts =
  catalog.findVersion("androidCompileSdk").get().toString().split(".").map { it.toInt() }
val fsCompileSdkMajor = fsCompileSdkParts[0]
val fsCompileSdkMinor = fsCompileSdkParts.getOrElse(1) { 0 }

/**
 * The oldest Android API level the app runs on. The library sets it too, because lint checks each
 * module's code, tests included, against that module's own value, and a module without one counts
 * as API 1.
 */
val minSdkVersion = 29
val jvmTargetVersion = catalog.findVersion("jvmTarget").get().toString()

fun Lint.configureCommonLint() {
  lintConfig = rootProject.file("lint.xml")
  checkTestSources = true
  disable += "ComposableNaming"
}

pluginManager.withPlugin("com.android.application") {
  configure<ApplicationExtension> {
    compileSdk { version = release(fsCompileSdkMajor) { minorApiLevel = fsCompileSdkMinor } }
    defaultConfig {
      minSdk = minSdkVersion
      targetSdk = 36
    }
    lint { configureCommonLint() }
    compileOptions {
      sourceCompatibility = JavaVersion.toVersion(jvmTargetVersion)
      targetCompatibility = JavaVersion.toVersion(jvmTargetVersion)
    }
    buildTypes { debug { matchingFallbacks += listOf("release") } }
  }
}

pluginManager.withPlugin("com.android.kotlin.multiplatform.library") {
  pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
    configure<KotlinMultiplatformExtension> {
      androidLibrary {
        compileSdk { version = release(fsCompileSdkMajor) { minorApiLevel = fsCompileSdkMinor } }
        minSdk = minSdkVersion
        lint { configureCommonLint() }
        compilerOptions { configureCommonJvmCompilerOptions() }
      }
    }
  }
}

private fun KotlinMultiplatformExtension.androidLibrary(
  block: KotlinMultiplatformAndroidLibraryTarget.() -> Unit
) {
  configure<KotlinMultiplatformAndroidLibraryTarget>(block)
}
