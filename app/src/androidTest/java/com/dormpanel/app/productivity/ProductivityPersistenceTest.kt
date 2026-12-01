package com.dormpanel.app.productivity

import android.os.Looper
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.dormpanel.app.schedule.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.*

class ProductivityPersistenceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    @Test fun migratesVersionOneAndImportsExtendedTasksWithoutLosingOwners() {
        val context = instrumentation.targetContext
        val name = "productivity-migrate-${UUID.randomUUID()}.db"
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        val plan = TodoPlan(ProductivityDate("2024-01-31"), TodoPriority.HIGH, TodoRepeat.MONTHLY)
        val extended = plan.copy(rule = TodoRecurrence(interval = 2, monthEnd = true, count = 3))
        fun open() = Room.databaseBuilder(context, ProductivityDatabase::class.java, name)
            .addMigrations(productivityMigration).build()
        try {
            SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
                db.execSQL("CREATE TABLE owners (owner TEXT NOT NULL PRIMARY KEY, memo TEXT NOT NULL, duration INTEGER NOT NULL, remaining INTEGER NOT NULL, status TEXT NOT NULL, wallDeadline INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE todos (owner TEXT NOT NULL, id TEXT NOT NULL, text TEXT NOT NULL, completed INTEGER NOT NULL, position INTEGER NOT NULL, PRIMARY KEY (owner,id))")
                db.execSQL("INSERT INTO owners VALUES ('owner','原备忘',60000,30000,'PAUSED',0), ('memo-other','第二备忘',60000,60000,'READY',0)")
                db.execSQL("INSERT INTO todos VALUES ('owner','b','  原任务  ',1,8), ('owner','a','先显示',0,0)")
                db.version = 1
            }
            val db = open()
            try {
                val dao = db.dao()
                assertEquals(listOf("a", "b"), dao.todos().map { it.id })
                assertEquals(TodoEntity("owner", "b", "  原任务  ", true, 8), dao.todos().last())
                assertTrue(dao.todos().all { it.plan.toTodoPlan() == TodoPlan() })
                assertEquals(setOf("原备忘", "第二备忘"), dao.owners().map { it.memo }.toSet())
                assertEquals(30000L, dao.owners().single { it.owner == "owner" }.remaining)
                db.openHelper.writableDatabase.execSQL("UPDATE todos SET plan=? WHERE id='a'", arrayOf(plan.advance().toLocalPayload()))
                dao.putTodos(listOf(TodoEntity("owner", "c", "新版计划", false, 10, extended.toLocalPayload())))
            } finally { db.close() }
            val reopened = open()
            try { assertEquals(plan.advance(), reopened.dao().todos().first().plan.toTodoPlan()) }
            finally { reopened.close() }
            val scanned = LinkedBlockingQueue<Result<LegacyProductivityImport.Scan>>()
            LegacyProductivityImport.scan(path) { scanned.add(it) }
            val preview = LegacyProductivityImport.preview(scanned.poll(10, TimeUnit.SECONDS)!!.getOrThrow())
            val todo = preview.items.single { it.key.kind == LegacyProductivityImport.Kind.TODO }
            assertNull(todo.error)
            val content = SharedProductivity.project(todo.records)
            assertEquals(plan.advance(), content.plan(content.tasks.first().id))
            assertTrue(content.tasks.first { it.text.contains("原任务") }.completed)
            assertEquals(extended, content.plan(content.tasks.first { it.text == "新版计划" }.id))
            assertEquals(2, preview.items.count { it.key.kind == LegacyProductivityImport.Kind.MEMO })
        } finally { context.deleteDatabase(name) }
    }
    @Test fun isolatedFileRoundTripAndCallbacksOnMain() {
        val context = instrumentation.targetContext
        val name = "productivity-test-${UUID.randomUUID()}.db"
        fun database() = Room.databaseBuilder(context, ProductivityDatabase::class.java, name).build()
        var executor = Executors.newSingleThreadExecutor()
        var store = RoomProductivityStore(database(), executor)
        val recurring = TodoItem("z", "First", plan = TodoPlan(ProductivityDate("2024-01-31"), repeat = TodoRepeat.MONTHLY,
            rule = TodoRecurrence(interval = 2, monthEnd = true, count = 3)))
        val initial = ProductivityState(listOf(recurring, TodoItem("a", "Second", true)), "line 1\nline 2",
            TimerState(60000, 40000, TimerStatus.RUNNING, System.currentTimeMillis() + 40000))
        val expected = initial.copy(todos = listOf(recurring.copy(plan = recurring.plan.advance()), initial.todos.last()))
        try {
            val saved = CountDownLatch(1)
            instrumentation.runOnMainSync {
                store.edit("owner", { initial }) { assertNull(it.failure) }
                store.edit("owner", { current ->
                    check(current == initial)
                    current.copy(todos = listOf(current.todos.first().copy(plan = current.todos.first().plan.advance()),
                        current.todos.last()))
                }) {
                    assertNull(it.failure)
                    assertEquals(expected, it.state)
                    assertEquals(Looper.getMainLooper(), Looper.myLooper())
                    saved.countDown()
                }
            }
            assertTrue(saved.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { store.close() }
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            executor = Executors.newSingleThreadExecutor(); store = RoomProductivityStore(database(), executor)
            val loaded = CountDownLatch(1)
            instrumentation.runOnMainSync { store.load { result -> assertEquals(expected, result.getOrThrow()["owner"]); loaded.countDown() } }
            assertTrue(loaded.await(5, TimeUnit.SECONDS))
        } finally {
            instrumentation.runOnMainSync { store.close() }
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            // This test owns only its uniquely named file. Never clear/restore production databases.
            context.deleteDatabase(name)
        }
    }
    @Test fun closeDrainsQueuedWritesAndDropsLateCompletions() {
        val database = Room.inMemoryDatabaseBuilder(instrumentation.targetContext, ProductivityDatabase::class.java).build()
        val executor = Executors.newSingleThreadExecutor()
        val gate = CountDownLatch(1)
        executor.execute { gate.await(5, TimeUnit.SECONDS) }
        val store = RoomProductivityStore(database, executor, closeDatabase = false)
        var callbacks = 0
        instrumentation.runOnMainSync {
            store.load { callbacks++ }
            store.edit("owner", { it.copy(memo = "drained") }) { callbacks++ }
            store.close()
            store.edit("ignored", { ProductivityState() }) { callbacks++ }
        }
        gate.countDown()
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        instrumentation.waitForIdleSync()
        assertEquals(0, callbacks)
        assertEquals("drained", database.dao().owners().single().memo)
        database.close()
    }
}
