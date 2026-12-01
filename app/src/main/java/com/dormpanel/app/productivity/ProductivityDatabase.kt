package com.dormpanel.app.productivity

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dormpanel.app.schedule.ProductivityRecord
import com.dormpanel.app.schedule.SharedProductivity
import com.dormpanel.app.schedule.SharedRecord
import com.dormpanel.app.schedule.TodoPlan
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

@Entity(tableName = "owners")
data class ProductivityEntity(@PrimaryKey val owner: String, val memo: String, val duration: Long,
    val remaining: Long, val status: String, val wallDeadline: Long)
@Entity(tableName = "todos", primaryKeys = ["owner", "id"])
data class TodoEntity(val owner: String, val id: String, val text: String, val completed: Boolean, val position: Int,
    val plan: String? = null)

// The local row identity can predate UUID validation; its payload uses the same versioned field codec.
internal const val LOCAL_PLAN_MAX_LENGTH = 186
private const val LOCAL_PLAN_ID = "00000000-0000-0000-0000-000000000001"
internal fun TodoPlan.toLocalPayload(): String? = takeUnless { it == TodoPlan() }?.let {
    val record = SharedProductivity.encode(ProductivityRecord.TaskPlan(LOCAL_PLAN_ID, it))
    val encoded = java.util.Base64.getEncoder().encodeToString(record.payload.toByteArray())
    if (record.schemaVersion == 1) encoded else "2:$encoded"
}
internal fun String?.toTodoPlan(): TodoPlan = this?.let {
    val version = if (it.startsWith("2:")) 2 else 1
    require(it.length <= if (version == 1) 52 else LOCAL_PLAN_MAX_LENGTH) { "本机任务属性超限" }
    val bytes = java.util.Base64.getDecoder().decode(if (version == 1) it else it.substring(2))
    (SharedProductivity.decode(SharedRecord(SharedProductivity.PLAN, LOCAL_PLAN_ID, version, true,
        listOf(SharedProductivity.TASK), bytes.toList())) as ProductivityRecord.TaskPlan).plan
} ?: TodoPlan()
@Dao
interface ProductivityDao {
    @Query("SELECT * FROM owners") fun owners(): List<ProductivityEntity>
    @Query("SELECT * FROM todos ORDER BY position, id") fun todos(): List<TodoEntity>
    @Query("SELECT DISTINCT owner FROM todos") fun todoOwners(): List<String>
    @Query("SELECT EXISTS(SELECT 1 FROM owners WHERE owner = :owner)") fun hasOwner(owner: String): Boolean
    @Query("SELECT * FROM owners WHERE owner = :owner") fun owner(owner: String): ProductivityEntity?
    @Query("SELECT * FROM todos WHERE owner = :owner ORDER BY position, id") fun todos(owner: String): List<TodoEntity>
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun putOwner(owner: ProductivityEntity)
    @Query("DELETE FROM todos WHERE owner = :owner") fun deleteTodos(owner: String)
    @Insert fun putTodos(todos: List<TodoEntity>)
}
@Database(entities = [ProductivityEntity::class, TodoEntity::class], version = 2, exportSchema = false)
abstract class ProductivityDatabase : RoomDatabase() { abstract fun dao(): ProductivityDao }

internal val productivityMigration = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE todos ADD COLUMN plan TEXT")
    }
}

object ProductivityStores {
    @Volatile var overrideFactory: ((Context) -> ProductivityStore)? = null
    // All production stores and imports use the same admission order, including across Activity recreation.
    internal val legacyQueue = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue()).apply {
        allowCoreThreadTimeOut(true)
    }
    fun create(context: Context): ProductivityStore = overrideFactory?.invoke(context) ?: RoomProductivityStore(
        Room.databaseBuilder(context.applicationContext, ProductivityDatabase::class.java, "productivity.db")
            .addMigrations(productivityMigration).build(), legacyQueue, ownsExecutor = false,
        onTodosCommitted = { com.dormpanel.app.today.ReminderRuntime.get(context).localDataChanged() })
}
object AndroidProductivityClock : ProductivityClock {
    override fun wallMillis() = System.currentTimeMillis()
    override fun elapsedMillis() = SystemClock.elapsedRealtime()
}
/** Admission and close share a lock; queued writes drain before the database is closed.
 * Posted callbacks recheck closed, so they cannot resurrect a disposed source. */
class RoomProductivityStore(private val database: ProductivityDatabase,
    private val executor: java.util.concurrent.ExecutorService = Executors.newSingleThreadExecutor(),
    private val closeDatabase: Boolean = true, private val ownsExecutor: Boolean = true,
    private val onTodosCommitted: () -> Unit = {}) : ProductivityStore {
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var closed = false
    @Synchronized private fun <T> submit(callback: (Result<T>) -> Unit, operation: () -> T) {
        if (closed) return
        executor.execute {
            val result = runCatching(operation)
            handler.post { if (!closed) callback(result) }
        }
    }
    override fun load(callback: (Result<Map<String, ProductivityState>>) -> Unit) = submit(callback) {
        database.runInTransaction<Map<String, ProductivityState>> {
            val dao = database.dao()
            val todos = dao.todos().groupBy { it.owner }
            dao.owners().associate { entity -> entity.owner to entity.state(todos[entity.owner].orEmpty()) }
        }
    }

    private fun ProductivityEntity.state(todos: List<TodoEntity>) = ProductivityState(
        todos.map(::readTodo), memo,
        TimerState(duration, remaining, TimerStatus.valueOf(status), wallDeadline))

    private fun readTodo(row: TodoEntity) = TodoItem(row.id, row.text, row.completed, row.plan.toTodoPlan())

    override fun readReminderTodos(selected: Set<String>, discover: Boolean,
        callback: (Result<Map<String, Result<List<TodoItem>?>>>) -> Unit) = submit(callback) {
        database.runInTransaction<Map<String, Result<List<TodoItem>?>>> {
            val dao = database.dao()
            val owners = if (discover) selected + dao.todoOwners() else selected
            owners.associateWith { owner -> runCatching {
                if (dao.hasOwner(owner)) dao.todos(owner).map(::readTodo) else null
            } }
        }
    }

    private fun ProductivityDao.readOwner(owner: String) =
        owner(owner)?.state(todos(owner)) ?: ProductivityState()

    private fun readOwner(owner: String) =
        database.runInTransaction<ProductivityState> { database.dao().readOwner(owner) }

    override fun loadOwner(owner: String, callback: (Result<ProductivityState>) -> Unit) = submit(callback) { readOwner(owner) }

    // Read, apply and commit within one admitted operation, including across Source replacement.
    override fun edit(owner: String, change: (ProductivityState) -> ProductivityState, callback: (ProductivityWrite) -> Unit) =
        submit({ callback(it.getOrElse { error -> ProductivityWrite(null, error) }) }) {
            var todosChanged = false
            val result = runCatching {
                database.runInTransaction<ProductivityState> {
                    val dao = database.dao()
                    val before = dao.readOwner(owner)
                    val state = change(before)
                    if (state != before) {
                        val timer = state.timer
                        dao.putOwner(ProductivityEntity(owner, state.memo, timer.duration, timer.remaining, timer.status.name, timer.wallDeadline))
                        if (state.todos != before.todos) {
                            todosChanged = true
                            dao.deleteTodos(owner)
                            dao.putTodos(state.todos.mapIndexed { index, item ->
                                TodoEntity(owner, item.id, item.text, item.completed, index, item.plan.toLocalPayload())
                            })
                        }
                    }
                    state
                }
            }
            if (todosChanged) handler.post(onTodosCommitted)
            result.fold({ ProductivityWrite(it) }, { error ->
                ProductivityWrite(runCatching { readOwner(owner) }.getOrNull(), error)
            })
        }
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        executor.execute { if (closeDatabase) database.close() }
        if (ownsExecutor) executor.shutdown()
    }
}
