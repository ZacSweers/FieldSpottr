// Copyright (C) 2024 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.di

import co.touchlab.kermit.Logger
import co.touchlab.kermit.loggerConfigInit
import com.slack.circuit.foundation.Circuit
import com.slack.circuit.retained.CircuitRetainedSettings
import com.slack.circuit.retained.ExperimentalCircuitRetainedApi
import com.slack.circuit.runtime.presenter.Presenter
import com.slack.circuit.runtime.ui.Ui
import com.slack.circuit.serialization.CircuitSerializerRegistration
import com.slack.circuit.serialization.SerializableCircuitSaver
import com.slack.circuitx.gesturenavigation.GestureNavigationDecorationFactory
import dev.zacsweers.fieldspottr.BuildConfig
import dev.zacsweers.fieldspottr.FSDatabase
import dev.zacsweers.fieldspottr.FieldSpottrApp
import dev.zacsweers.fieldspottr.SqlDriverFactory
import dev.zacsweers.fieldspottr.createFSDatabase
import dev.zacsweers.fieldspottr.data.NetworkMonitor
import dev.zacsweers.fieldspottr.data.SqlDelightOutboxStores
import dev.zacsweers.fieldspottr.data.core.DataScope
import dev.zacsweers.fieldspottr.data.core.OutboxScheduler
import dev.zacsweers.fieldspottr.data.core.OutboxSender
import dev.zacsweers.fieldspottr.data.core.OutboxStores
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ForScope
import dev.zacsweers.metro.Multibinds
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.SuspendLazy
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.SYSTEM

interface FSGraph {
  val fsApp: FieldSpottrApp

  /**
   * The factory behind every data scope here, for a background drain that waits on its outboxes.
   */
  val dataScopeFactory: DataScope.Factory

  /**
   * The app data scope. Reading it creates it, and from then on it drains every outbox sender in
   * the graph. A background drain reads it before it waits, so rows send with no repository built.
   */
  @ForScope(AppScope::class) val appDataScope: DataScope

  /**
   * The sender of each app outbox. A feature contributes its sender into this set from the file
   * that holds its outbox key. The set may be empty.
   */
  @Multibinds(allowEmpty = true) val outboxSenders: Set<OutboxSender<*>>

  @Provides @SingleIn(AppScope::class) fun provideFileSystem(): FileSystem = FileSystem.SYSTEM

  @Provides
  @SingleIn(AppScope::class)
  fun provideJson(): Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
  }

  @Provides @SingleIn(AppScope::class) fun provideHttpClient(): HttpClient = HttpClient()

  @Provides @IoDispatcher fun provideIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

  @Provides
  suspend fun provideDatabase(
    sqlDriverFactory: SqlDriverFactory,
    @IoDispatcher io: CoroutineDispatcher,
  ): FSDatabase =
    withContext(io) {
      sqlDriverFactory.create(FSDatabase.Schema, "fs.db").createFSDatabase()
    }

  @Provides
  @SingleIn(AppScope::class)
  @ForScope(AppScope::class)
  fun provideAppCoroutineScope(logger: Logger): CoroutineScope {
    val log = logger.withTag("AppScope")
    return CoroutineScope(
      SupervisorJob() +
        Dispatchers.Default +
        CoroutineExceptionHandler { _, t -> log.e(t) { "Uncaught error" } }
    )
  }

  /** Outbox rows live in the app's database, so they survive a restart. */
  @Provides
  @SingleIn(AppScope::class)
  fun provideOutboxStores(
    db: SuspendLazy<FSDatabase>,
    @IoDispatcher io: CoroutineDispatcher,
  ): OutboxStores = SqlDelightOutboxStores({ db.await().outboxRowQueries }, io)

  @Provides
  @SingleIn(AppScope::class)
  fun provideDataScopeFactory(
    logger: Logger,
    network: NetworkMonitor,
    stores: OutboxStores,
    scheduler: OutboxScheduler,
  ): DataScope.Factory {
    val log = logger.withTag("Data")
    return DataScope.Factory(
      // Each fetch reports its own failure, so an action that fails with one only summarizes it
      onFailure = { log.w(it) { "Action failed" } },
      onFetchFailure = { log.e(it) { "Fetch failed" } },
      online = network.online,
      stores = stores,
      scheduler = scheduler,
    )
  }

  /**
   * Data work that lives as long as the app, for the repositories in this graph. It drains every
   * outbox in [senders] from its creation, and each repository builds its outbox handle on it.
   */
  @Provides
  @SingleIn(AppScope::class)
  @ForScope(AppScope::class)
  fun provideAppDataScope(
    factory: DataScope.Factory,
    @ForScope(AppScope::class) scope: CoroutineScope,
    senders: Set<OutboxSender<*>>,
  ): DataScope = factory.create(scope, senders)

  @Provides
  @SingleIn(AppScope::class)
  fun provideLogger(): Logger =
    if (BuildConfig.IS_RELEASE) {
      object : Logger(loggerConfigInit()) {
        // No op in release
      }
    } else {
      Logger.Companion
    }

  @Provides
  @SingleIn(AppScope::class)
  @OptIn(ExperimentalCircuitRetainedApi::class)
  fun provideCircuit(
    uiFactories: Set<Ui.Factory>,
    presenterFactories: Set<Presenter.Factory>,
    serializerRegistrations: Set<CircuitSerializerRegistration>,
  ): Circuit {
    CircuitRetainedSettings.useFirstParty = true
    return Circuit.Builder()
      .setAnimatedNavDecoratorFactory(GestureNavigationDecorationFactory())
      .addUiFactories(uiFactories)
      .addPresenterFactories(presenterFactories)
      .setCircuitSaver(SerializableCircuitSaver(serializerRegistrations))
      .build()
  }
}
