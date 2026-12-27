package com.dormpanel.app.dashboard.persistence

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.dormpanel.app.dashboard.model.PlacedCard
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

internal class DashboardRevisionConflict : IllegalStateException("桌面已修改，请重新预览")
internal class DashboardRestoreRejected : IllegalStateException("隔离区已满，请使用兼容的备份")

data class StoredDashboard(
    val initialized: Boolean,
    val revision: Long,
    val cards: List<PlacedCard>,
    val rawCards: List<RawDashboardCard> = cards.map(RawDashboardCard::from),
    val quarantine: List<QuarantinedCard> = emptyList(),
    val owner: String? = null,
    val parked: List<ParkedCard> = emptyList(),
)

/** Owner calls and completion callbacks are serialized on the UI scheduler. */
interface DashboardStore {
    fun stageLayout(owner: String, parked: List<ParkedCard>) {}
    fun load(callback: (Result<StoredDashboard>) -> Unit)
    fun save(cards: List<PlacedCard>, callback: (Result<Unit>) -> Unit = {})
    fun saveAtRevision(expectedRevision: Long, cards: List<PlacedCard>, callback: (Result<Unit>) -> Unit) {
        callback(Result.failure(UnsupportedOperationException("Revision-guarded edits unavailable")))
    }
    /** Atomically replaces active and recovery snapshots after compatibility repair. */
    fun saveRepair(cards: List<PlacedCard>, quarantine: List<QuarantinedCard>, callback: (Result<Unit>) -> Unit)
    fun restore(expectedRevision: Long, cards: List<PlacedCard>, isolated: List<QuarantinedCard>,
        callback: (Result<Unit>) -> Unit) {
        callback(Result.failure(IllegalStateException("此存储不支持原子恢复")))
    }
    fun close()
}

class RoomDashboardStore(
    private val database: DashboardDatabase,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor(),
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
) : DashboardStore {
    constructor(context: Context) : this(DashboardDatabase.getInstance(context))
    private var owner: String? = null
    private var parked = emptyList<ParkedCard>()
    override fun stageLayout(owner: String, parked: List<ParkedCard>) {
        this.owner = owner
        this.parked = parked.toList()
    }
    private var closed = false
    private val dao = database.dashboardDao()

    @Synchronized
    override fun load(callback: (Result<StoredDashboard>) -> Unit) {
        check(!closed) { "Dashboard store is closed" }
        executor.execute {
            val result = runCatching {
                database.runInTransaction<StoredDashboard> {
                    val state = dao.getState()
                    val raw = dao.getCards().map { it.toRaw() }
                    StoredDashboard(
                        owner = state?.owner, parked = dao.parked(),
                        initialized = state != null,
                        revision = state?.revision ?: 0L,
                        cards = raw.mapNotNull { runCatching { it.toModel() }.getOrNull() },
                        rawCards = raw,
                        quarantine = dao.getQuarantine().map { it.toModel() },
                    )
                }
            }
            mainHandler.post { callback(result) }
        }
    }

    override fun save(cards: List<PlacedCard>, callback: (Result<Unit>) -> Unit) {
        write(cards, null, callback)
    }

    override fun saveAtRevision(expectedRevision: Long, cards: List<PlacedCard>, callback: (Result<Unit>) -> Unit) {
        write(cards, null, callback, expectedRevision)
    }

    override fun saveRepair(cards: List<PlacedCard>, quarantine: List<QuarantinedCard>, callback: (Result<Unit>) -> Unit) {
        write(cards, quarantine, callback)
    }

    override fun restore(expectedRevision: Long, cards: List<PlacedCard>, isolated: List<QuarantinedCard>,
        callback: (Result<Unit>) -> Unit) {
        write(cards, isolated, callback, expectedRevision)
    }

    @Synchronized
    private fun write(cards: List<PlacedCard>, quarantine: List<QuarantinedCard>?,
        callback: (Result<Unit>) -> Unit, expectedRevision: Long? = null) {
        check(!closed) { "Dashboard store is closed" }
        val recoverySnapshot = quarantine?.toList()
        val savedOwner = owner
        val savedParked = parked
        val immutableSnapshot = cards.toList()
        executor.execute {
            val result = runCatching {
                database.runInTransaction {
                    val revision = dao.getState()?.revision ?: 0L
                    if (expectedRevision != null && revision != expectedRevision) throw DashboardRevisionConflict()
                    val additions = if (expectedRevision != null && recoverySnapshot.orEmpty().isNotEmpty()) {
                        val existing = dao.getQuarantine().map { it.toModel() }.toSet()
                        recoverySnapshot.orEmpty().filterNot { it in existing }.also { added ->
                            if (added.isNotEmpty() && existing.count { it.reason == RecoveryReason.BACKUP_ISOLATED } +
                                added.size > 256) throw DashboardRestoreRejected()
                        }
                    } else emptyList()
                    val nextRevision = revision + 1L
                    dao.deleteCards()
                    if (immutableSnapshot.isNotEmpty()) {
                        dao.insertCards(immutableSnapshot.map { it.toEntity() })
                    }
                    if (recoverySnapshot != null) {
                        if (expectedRevision == null) {
                            dao.deleteQuarantine()
                            dao.insertQuarantine(recoverySnapshot.map(DashboardQuarantineEntity::from))
                        } else {
                            // Earlier repair candidates would otherwise reappear on the next startup.
                            dao.markQuarantineSuperseded()
                            dao.insertQuarantine(additions.map(DashboardQuarantineEntity::from))
                        }
                    }
                    if (savedOwner != null) {
                        dao.clearParked()
                        if (savedParked.isNotEmpty()) dao.park(savedParked)
                    }
                    dao.putState(DashboardStateEntity(STATE_ID, nextRevision, savedOwner ?: dao.getState()?.owner))
                }
            }
            mainHandler.post { callback(result) }
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        // shutdown() drains already committed writes instead of cancelling them.
        executor.shutdown()
    }

    private fun DashboardCardEntity.toRaw() = RawDashboardCard(
        id, providerType, columnIndex, rowIndex, columnSpan, rowSpan, configurationJson, visibilityRuleJson,
    )

    private fun PlacedCard.toEntity() = DashboardCardEntity(
        id,
        providerType,
        column,
        row,
        size.columnSpan,
        size.rowSpan,
        configurationJson,
        visibilityRuleJson,
    )

    private companion object {
        const val STATE_ID = 1
    }
}
