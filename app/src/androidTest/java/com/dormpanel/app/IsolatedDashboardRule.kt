package com.dormpanel.app

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.dashboard.persistence.*
import com.dormpanel.app.productivity.ProductivityState
import com.dormpanel.app.productivity.ProductivityStore
import com.dormpanel.app.productivity.ProductivityWrite
import org.junit.Assert.assertTrue
import org.junit.rules.ExternalResource
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** Owns only in-memory persistence. ActivityScenario must close before this rule tears down. */
class IsolatedDashboardRule : ExternalResource() {
    private lateinit var scheduleDatabase: com.dormpanel.app.schedule.ScheduleDatabase
    private lateinit var productivityDatabase: com.dormpanel.app.productivity.ProductivityDatabase
    private lateinit var database: DashboardDatabase
    var interceptNextSave: (((Result<Unit>) -> Unit) -> Unit)? = null
    var failNextRestore: Throwable? = null
    var deferNextSave: ((() -> Unit) -> Unit)? = null
    var interceptNextProductivityEdit: (((((ProductivityWrite) -> Unit) -> Unit), (ProductivityWrite) -> Unit) -> Unit)? = null
    private val executors = mutableListOf<ExecutorService>()
    override fun before() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        com.dormpanel.app.schedule.WebDavSettings.overrideNamespace = "webdav_test"
        context.getSharedPreferences("webdav_test_settings", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("webdav_test_credentials", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        scheduleDatabase = Room.inMemoryDatabaseBuilder(context, com.dormpanel.app.schedule.ScheduleDatabase::class.java).build()
        com.dormpanel.app.schedule.ScheduleStores.overrideFactory = {
            val executor = Executors.newSingleThreadExecutor()
            executors += executor
            com.dormpanel.app.schedule.RoomScheduleStore(scheduleDatabase, executor, closeDatabase = false,
                profiles = com.dormpanel.app.schedule.TermScheduleProfileStore(context))
        }
        database = Room.inMemoryDatabaseBuilder(context, DashboardDatabase::class.java).build()
        productivityDatabase = Room.inMemoryDatabaseBuilder(context, com.dormpanel.app.productivity.ProductivityDatabase::class.java).build()
        com.dormpanel.app.productivity.ProductivityStores.overrideFactory = {
            val executor = Executors.newSingleThreadExecutor()
            executors += executor
            val store = com.dormpanel.app.productivity.RoomProductivityStore(productivityDatabase, executor, closeDatabase = false)
            object : ProductivityStore by store {
                override fun edit(owner: String, change: (ProductivityState) -> ProductivityState, callback: (ProductivityWrite) -> Unit) {
                    val intercept = interceptNextProductivityEdit
                    interceptNextProductivityEdit = null
                    if (intercept == null) store.edit(owner, change, callback)
                    else intercept({ receive -> store.edit(owner, change, receive) }, callback)
                }
            }
        }
        DashboardStores.overrideFactory = {
            val executor = Executors.newSingleThreadExecutor()
            executors += executor
            val store = RoomDashboardStore(database, executor)
            object : DashboardStore by store {
                override fun saveAtRevision(expectedRevision: Long, cards: List<com.dormpanel.app.dashboard.model.PlacedCard>,
                    callback: (Result<Unit>) -> Unit) {
                    store.saveAtRevision(expectedRevision, cards, callback)
                }

                override fun restore(expectedRevision: Long, cards: List<com.dormpanel.app.dashboard.model.PlacedCard>,
                    isolated: List<QuarantinedCard>, callback: (Result<Unit>) -> Unit) {
                    val failure = failNextRestore
                    failNextRestore = null
                    if (failure == null) store.restore(expectedRevision, cards, isolated, callback)
                    else callback(Result.failure(failure))
                }

                override fun save(cards: List<com.dormpanel.app.dashboard.model.PlacedCard>, callback: (Result<Unit>) -> Unit) {
                    val intercept = interceptNextSave
                    interceptNextSave = null
                    val defer = deferNextSave
                    deferNextSave = null
                    when {
                        intercept != null -> intercept(callback)
                        defer != null -> defer { store.save(cards, callback) }
                        else -> store.save(cards, callback)
                    }
                }
            }
        }
    }
    override fun after() {
        com.dormpanel.app.schedule.WebDavSettings.overrideNamespace = null
        com.dormpanel.app.schedule.ScheduleStores.overrideFactory = null
        com.dormpanel.app.productivity.ProductivityStores.overrideFactory = null
        DashboardStores.overrideFactory = null
        // ViewModel destruction shuts down each store without blocking the UI thread.
        try {
            executors.forEach {
                assertTrue("Activity/ViewModel did not close its store", it.isShutdown)
                assertTrue("Store did not drain", it.awaitTermination(10, TimeUnit.SECONDS))
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        } finally {
            executors.forEach { it.shutdown() }
            database.close()
            productivityDatabase.close()
            scheduleDatabase.close()
        }
    }
}
