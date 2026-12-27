package com.dormpanel.app.dashboard.persistence

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "dashboard_state")
data class DashboardStateEntity(
    @PrimaryKey val id: Int,
    val revision: Long,
    val owner: String? = null,
)

@Entity(tableName = "dashboard_parked", primaryKeys = ["owner", "id"])
data class ParkedCard(val owner: String, @androidx.room.Embedded val card: RawDashboardCard)
