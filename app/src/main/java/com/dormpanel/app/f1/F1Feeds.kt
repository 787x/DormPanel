package com.dormpanel.app.f1

import com.dormpanel.app.BuildConfig
import biweekly.Biweekly
import biweekly.component.VEvent
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.text.Normalizer
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

internal data class F1Payload(val feed: F1Feed, val body: String) {
    fun parse(year: Int): List<F1GrandPrix> = when (feed) {
        F1Feed.JOLPICA -> parseJolpica(year, body) ?: error("Empty season")
        F1Feed.CALENDAR_F1 -> parseCalendarF1(year, body).rounds.validated()
    }
}

internal fun interface F1Api {
    fun fetch(year: Int, previousFeed: F1Feed?): F1Payload
    fun confirmedCancellations(year: Int): Set<String> = emptySet()
}

internal class F1SeasonUnavailable : IOException("No published season")

internal class F1HttpException(
    val status: Int, val retryAfter: Duration?, val budgetBlocked: Boolean = false,
) : IOException("HTTP $status") {
    val holdRetry get() = status == 429 || status == 503 || (retryAfter != null && retryAfter > Duration.ZERO)
}

internal class F1HttpApi(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .build(),
    private val jolpica: String = jolpicaBase,
    private val calendar: String = "https://calendarf1.com",
    private val now: () -> Instant = Instant::now,
    private val budget: F1RequestBudget = if (jolpica == jolpicaBase) f1JolpicaBudget else F1RequestBudget(),
) : F1Api, F1PageSource {
    override fun fetch(year: Int, previousFeed: F1Feed?): F1Payload {
        val primary = get("$jolpica/$year/races.json?limit=100")
        if (parseJolpica(year, primary) != null) return F1Payload(F1Feed.JOLPICA, primary)
        // An empty primary response cannot erase previously published session data.
        check(previousFeed != F1Feed.JOLPICA) { "Previously available season returned empty" }
        return try {
            F1Payload(F1Feed.CALENDAR_F1, get("$calendar/f1-calendar-$year.ics"))
        } catch (error: F1HttpException) {
            if (error.status == 404 || error.status == 410) throw F1SeasonUnavailable()
            throw error
        }
    }

    override fun confirmedCancellations(year: Int): Set<String> =
        parseCalendarF1Cancellations(year, get("$calendar/f1-calendar-$year.ics"))

    override fun fetch(query: F1Query, offset: Int, limit: Int): String =
        get("$jolpica/${query.path}?limit=$limit&offset=$offset")

    private fun get(url: String): String {
        val primary = url.startsWith("$jolpica/")
        if (primary) budget.acquire(now())
        val call = client.newCall(Request.Builder().url(url)
            .header("User-Agent", "DormPanel/${BuildConfig.VERSION_NAME}").build())
        val answer = CompletableFuture<String>()
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { answer.completeExceptionally(e) }
            override fun onResponse(call: Call, response: Response) {
                runCatching { response.use { read(it, primary) } }.fold(answer::complete, answer::completeExceptionally)
            }
        })
        return try {
            answer.get()
        } catch (error: InterruptedException) {
            call.cancel()
            throw error
        } catch (error: ExecutionException) {
            throw checkNotNull(error.cause)
        }
    }

    private fun read(response: Response, primary: Boolean): String {
        if (!response.isSuccessful) {
            val header = response.header("Retry-After")
            val delay = header?.toLongOrNull()?.takeIf { it >= 0 }?.let(Duration::ofSeconds)
                ?: header?.let {
                    runCatching {
                        Duration.between(now(), java.time.ZonedDateTime.parse(it, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant())
                    }.getOrNull()
                }
            val error = F1HttpException(response.code, delay)
            if (primary && error.holdRetry) {
                val hold = runCatching { now().plus(f1RetryDelay(1, error)) }.getOrDefault(Instant.MAX)
                budget.hold(hold)
            }
            throw error
        }
        val source = checkNotNull(response.body).source()
        check(!source.request(512 * 1024 + 1L)) { "Oversize F1 response" }
        return source.readUtf8()
    }

    private companion object {
        const val jolpicaBase = "https://api.jolpi.ca/ergast/f1"
    }
}

internal fun parseJolpica(year: Int, body: String): List<F1GrandPrix>? {
    val data = JSONObject(body).getJSONObject("MRData")
    val table = data.getJSONObject("RaceTable")
    val races = table.getJSONArray("Races")
    val total = data.requiredInt("total")
    require(table.requiredInt("season") == year && data.requiredInt("offset") == 0)
    require(total in 0..100 && races.length() == total && data.requiredInt("limit") >= total)
    if (total == 0) return null
    val seenRounds = HashSet<Int>()
    return List(total) { index ->
        val row = races.getJSONObject(index)
        val round = row.requiredInt("round")
        require(row.requiredInt("season") == year && round > 0 && seenRounds.add(round))
        val name = row.requiredText("raceName")
        val circuit = row.getJSONObject("Circuit")
        val circuitId = circuit.requiredText("circuitId")
        val location = circuit.getJSONObject("Location")
        val race = parseSession(F1SessionType.RACE, row, year)
        val sessions = listOf(race) + F1SessionType.entries.mapNotNull { type ->
            val alternatives = type.fields.filter { !row.isNull(it) }.map { parseSession(type, row.getJSONObject(it), year) }
            require(alternatives.map { it.date }.distinct().size <= 1 && alternatives.mapNotNull { it.start }.distinct().size <= 1)
            alternatives.firstOrNull { it.start != null } ?: alternatives.firstOrNull()
        }
        F1GrandPrix(year, grandPrixId(name), name, circuit.requiredText("circuitName"),
            "${location.requiredText("locality")}, ${location.requiredText("country")}", sessions,
            round = round, circuitId = circuitId, city = location.requiredText("locality"),
            country = location.requiredText("country"),
            latitude = location.f1Text("lat")?.toDoubleOrNull()?.takeIf { it in -90.0..90.0 },
            longitude = location.f1Text("long")?.toDoubleOrNull()?.takeIf { it in -180.0..180.0 })
    }.validated()
}

private fun parseSession(type: F1SessionType, row: JSONObject, year: Int): F1Session {
    val date = LocalDate.parse(row.requiredText("date"))
    require(date in LocalDate.of(year, 1, 1).minusDays(3)..LocalDate.of(year, 12, 31).plusDays(3))
    val time = if (row.isNull("time")) "" else row.get("time") as String
    val start = time.takeIf { it.isNotBlank() }?.let { OffsetDateTime.parse("${date}T$it").toInstant() }
    return F1Session(type, date, start)
}

internal data class F1DateCalendar(val rounds: List<F1GrandPrix>, val cancelled: Set<String>)

private fun calendarF1Events(year: Int, body: String): List<VEvent> {
    val calendar = Biweekly.parse(body).all().single()
    require(calendar.productId.value.startsWith("-//CalendarF1.com//F1 Calendar $year//"))
    val events = calendar.events
    require(events.size in 1..100)
    require(events.map { it.uid.value }.toSet().size == events.size)
    val promotion = Regex("The $year F1 season starts on [A-Za-z]+ - get the CalendarF1 app")
    return events.filterNot { event ->
        val summary = event.summary.value
        val auxiliary = summary == "F1 $year: Pre-season testing" || promotion.matches(summary)
        if (auxiliary) require(!event.description?.value.orEmpty().contains("in the $year F1 season."))
        auxiliary
    }.also { require(it.isNotEmpty()) }
}

private fun calendarF1Name(year: Int, summary: String): String {
    val match = checkNotNull(Regex("""F1 $year: (.+?) GP(?: \(Sprint\)| \(CANCELLED\))?""").matchEntire(summary))
    return "${match.groupValues[1]} Grand Prix"
}

private fun VEvent.isCancelled() = status?.value.equals("CANCELLED", ignoreCase = true)

internal fun parseCalendarF1Cancellations(year: Int, body: String): Set<String> {
    val events = calendarF1Events(year, body)
    if (events.any { calendarRoundCount(year).containsMatchIn(it.description?.value.orEmpty()) } ||
        events.all { !it.dateStart.value.hasTime() }) return parseCalendarF1(year, body).cancelled
    // CalendarF1 also publishes a timed race-only calendar without round counts in the description.
    val rounds = events.associate { event ->
        val start = event.dateStart.value
        require(start.hasTime() && start.rawComponents.year == year)
        grandPrixId(calendarF1Name(year, event.summary.value)) to event
    }
    require(rounds.size == events.size)
    return rounds.filterValues { it.isCancelled() }.keys
}

private fun calendarRoundCount(year: Int) = Regex("""Round (\d+) of (\d+) in the $year F1 season\.""")

internal fun parseCalendarF1(year: Int, body: String): F1DateCalendar {
    val events = calendarF1Events(year, body)
    val seasonCount = calendarRoundCount(year)
    val seenRounds = HashSet<Int>()
    val seenIds = HashSet<String>()
    val cancelled = HashSet<String>()
    val rounds = events.mapNotNull { event ->
        val count = checkNotNull(seasonCount.find(event.description.value))
        val ordinal = count.groupValues[1].toInt()
        require(count.groupValues[2].toInt() == events.size &&
            ordinal in 1..events.size && seenRounds.add(ordinal))
        val name = calendarF1Name(year, event.summary.value)
        val id = grandPrixId(name)
        require(seenIds.add(id))
        if (event.isCancelled()) {
            cancelled += id
            return@mapNotNull null
        }
        val start = event.dateStart.value
        val end = event.dateEnd.value
        require(start.hasTime() == end.hasTime())
        val first = LocalDate.parse(start.rawComponents.toString().take(8), DateTimeFormatter.BASIC_ISO_DATE)
        val time = if (start.hasTime()) {
            require(start.rawComponents.isUtc && end.rawComponents.isUtc)
            val instant = start.toInstant()
            val duration = Duration.between(instant, end.toInstant())
            require(duration > Duration.ZERO && duration <= Duration.ofDays(1))
            instant
        } else null
        val last = if (time != null) first else {
            LocalDate.parse(end.rawComponents.toString().take(8), DateTimeFormatter.BASIC_ISO_DATE).minusDays(1)
        }
        require(first.year == year && last >= first && last <= first.plusDays(6))
        val location = event.location.value.split(',', limit = 2)
        require(location.size == 2 && location.all { it.isNotBlank() })
        val place = location[1].split(',').map(String::trim).takeIf { it.size == 2 && it.all(String::isNotEmpty) }
        // The published final day of a date-only weekend is the only race date here.
        // Other session details in descriptions are not structured calendar times.
        F1GrandPrix(year, id, name, location[0].trim(), location[1].trim(),
            listOf(F1Session(F1SessionType.RACE, last, time)),
            provisional = event.status?.value.equals("TENTATIVE", ignoreCase = true),
            city = place?.get(0), country = place?.get(1),
            sprintWeekend = event.summary.value.endsWith(" (Sprint)"), weekendStart = first)
    }
    return F1DateCalendar(rounds, cancelled)
}

private fun List<F1GrandPrix>.validated(): List<F1GrandPrix> {
    require(isNotEmpty() && map { it.id }.toSet().size == size)
    return sortedBy { it.race.date }
}

private fun JSONObject.requiredInt(key: String) = get(key).toString().toInt()

private fun JSONObject.requiredText(key: String) = (get(key) as String).trim().also {
    require(it.isNotEmpty() && it.length <= 300)
}

internal fun grandPrixId(name: String): String {
    val normalized = Normalizer.normalize(name.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        .replace(Regex("""\p{M}"""), "")
        .replace("grand prix", "")
        .trim()
        .replace(Regex("[^a-z0-9]+"), "-").trim('-')
    return when (normalized) {
        "sao-paulo", "brazil" -> "brazilian"
        "barcelona-catalunya" -> "barcelona"
        "madrid" -> "spanish"
        "mexican", "mexico" -> "mexico-city"
        "bahrain-in-malaysia", "bahrain-malaysia" -> "bahrain-in-malaysia"
        "australia" -> "australian"
        "portugal" -> "portuguese"
        "turkiye", "turkey" -> "turkish"
        else -> normalized.also { require(it.isNotEmpty()) }
    }
}
