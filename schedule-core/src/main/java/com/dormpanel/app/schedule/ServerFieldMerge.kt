package com.dormpanel.app.schedule

/**
 * 客户端侧字段级三方重放合并。
 * 当设备正在向服务器同步 captured 状态期间，用户在本地又产生了新编辑（current），
 * 用本函数将 (captured -> current) 的增量无损重放到服务端返回的 merged 状态上，避免丢失上传期间的新编辑。
 */
object ServerFieldMerge {
    private fun <T> pick(base: T, local: T, remote: T): T = when {
        local == remote -> local
        local == base -> remote
        remote == base -> local
        else -> local
    }

    private fun <K, V> mergeMap(
        base: Map<K, V>,
        local: Map<K, V>,
        remote: Map<K, V>,
        combine: (V, V, V) -> V,
    ): List<V> {
        val keys = (base.keys + local.keys + remote.keys).toSet()
        val out = mutableListOf<V>()
        for (k in keys) {
            val b = base[k]
            val l = local[k]
            val r = remote[k]
            when {
                l == r -> if (l != null) out += l
                l == b -> if (r != null) out += r
                r == b -> if (l != null) out += l
                b != null && l != null && r != null -> out += combine(b, l, r)
                l != null -> out += l
            }
        }
        return out
    }

    fun replay(captured: ScheduleState, current: ScheduleState, serverMerged: ScheduleState): ScheduleState {
        if (ScheduleMerge.same(captured, current)) return serverMerged
        val events = mergeMap(
            captured.events.associateBy { it.id },
            current.events.associateBy { it.id },
            serverMerged.events.associateBy { it.id },
        ) { b, l, r ->
            val merged = CalendarEvent(
                id = b.id,
                title = pick(b.title, l.title, r.title),
                start = pick(b.start, l.start, r.start),
                end = pick(b.end, l.end, r.end),
                note = pick(b.note, l.note, r.note),
            )
            if (merged.end <= merged.start) l else merged
        }
        val entries = mergeMap(
            captured.entries.associateBy { it.id },
            current.entries.associateBy { it.id },
            serverMerged.entries.associateBy { it.id },
        ) { b, l, r ->
            val merged = TimetableEntry(
                id = b.id,
                title = pick(b.title, l.title, r.title),
                day = pick(b.day, l.day, r.day),
                startMinute = pick(b.startMinute, l.startMinute, r.startMinute),
                endMinute = pick(b.endMinute, l.endMinute, r.endMinute),
                location = pick(b.location, l.location, r.location),
            )
            if (merged.endMinute <= merged.startMinute) l else merged
        }
        val dayAdjustments = mergeMap(
            captured.dayAdjustments.associateBy { it.date },
            current.dayAdjustments.associateBy { it.date },
            serverMerged.dayAdjustments.associateBy { it.date },
        ) { b, l, r ->
            val merged = DayAdjustment(
                date = b.date,
                mode = pick(b.mode, l.mode, r.mode),
                weekday = pick(b.weekday, l.weekday, r.weekday),
                label = pick(b.label, l.label, r.label),
            )
            when {
                merged.mode == "none" -> merged.copy(weekday = null)
                merged.mode == "weekday" && merged.weekday == null -> l
                else -> merged
            }
        }
        val classOverrides = mergeMap(
            captured.classOverrides.associateBy { it.key },
            current.classOverrides.associateBy { it.key },
            serverMerged.classOverrides.associateBy { it.key },
        ) { b, l, r ->
            val merged = ClassOverride(
                key = b.key,
                sourceId = b.sourceId,
                seriesId = b.seriesId,
                anchorDate = b.anchorDate,
                title = pick(b.title, l.title, r.title),
                weekday = pick(b.weekday, l.weekday, r.weekday),
                date = pick(b.date, l.date, r.date),
                periodStart = pick(b.periodStart, l.periodStart, r.periodStart),
                periodEnd = pick(b.periodEnd, l.periodEnd, r.periodEnd),
                timingMode = pick(b.timingMode, l.timingMode, r.timingMode),
                startMinute = pick(b.startMinute, l.startMinute, r.startMinute),
                endMinute = pick(b.endMinute, l.endMinute, r.endMinute),
                location = pick(b.location, l.location, r.location),
                teacher = pick(b.teacher, l.teacher, r.teacher),
                note = pick(b.note, l.note, r.note),
            )
            val badMin = merged.startMinute != null && merged.endMinute != null && merged.endMinute <= merged.startMinute
            val badPeriod = merged.periodStart != null && merged.periodEnd != null && merged.periodEnd < merged.periodStart
            val badScope = (merged.anchorDate == null && merged.date != null) || (merged.anchorDate != null && merged.weekday != null)
            if (badMin || badPeriod || badScope) l else merged
        }
        val sourcesAndImported = run {
            fun pack(s: ScheduleState): Map<String, Pair<ImportSource, List<ImportedClassOccurrence>>> =
                s.sources.associate { src -> src.id to (src to s.imported.filter { it.sourceId == src.id }) }
            fun comparable(p: Pair<ImportSource, List<ImportedClassOccurrence>>?) =
                p?.let { (src, occs) -> src.copy(importedAt = 0L) to occs }
            val bMap = pack(captured)
            val lMap = pack(current)
            val rMap = pack(serverMerged)
            val keys = (bMap.keys + lMap.keys + rMap.keys).toSet()
            val outSources = mutableListOf<ImportSource>()
            val outImported = mutableListOf<ImportedClassOccurrence>()
            for (k in keys) {
                val b = bMap[k]
                val l = lMap[k]
                val r = rMap[k]
                val chosen = when {
                    comparable(l) == comparable(r) -> l
                    comparable(l) == comparable(b) -> r
                    comparable(r) == comparable(b) -> l
                    else -> l
                }
                if (chosen != null) {
                    outSources += chosen.first
                    outImported += chosen.second
                }
            }
            outSources to outImported
        }
        val mergedProfiles = linkedMapOf<String, TermScheduleProfile>()
        val mergedCustomKeys = linkedSetOf<String>()
        run {
            val keys = (captured.profiles.keys + current.profiles.keys + serverMerged.profiles.keys).toSet()
            for (k in keys) {
                val b = captured.profiles[k]
                val l = current.profiles[k]
                val r = serverMerged.profiles[k]
                val chosen = when {
                    l == r -> l
                    l == b -> r
                    r == b -> l
                    else -> l
                }
                if (chosen != null) {
                    mergedProfiles[k] = chosen
                    val isCustom = pick(
                        k in captured.customProfileKeys,
                        k in current.customProfileKeys,
                        k in serverMerged.customProfileKeys,
                    )
                    if (isCustom) mergedCustomKeys += k
                }
            }
        }
        val shared = mergeMap(
            (captured.sharedRecords ?: emptyList()).associateBy { "${it.typeId}/${it.recordId}" },
            (current.sharedRecords ?: emptyList()).associateBy { "${it.typeId}/${it.recordId}" },
            (serverMerged.sharedRecords ?: emptyList()).associateBy { "${it.typeId}/${it.recordId}" },
        ) { _, l, _ -> l }

        return serverMerged.copy(
            events = events,
            entries = entries,
            sources = sourcesAndImported.first,
            imported = sourcesAndImported.second,
            dayAdjustments = dayAdjustments,
            classOverrides = classOverrides,
            profiles = mergedProfiles,
            customProfileKeys = mergedCustomKeys,
            sharedRecords = shared,
        )
    }
}
