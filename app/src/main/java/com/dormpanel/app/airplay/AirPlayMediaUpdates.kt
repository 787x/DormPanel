package com.dormpanel.app.airplay

/** One bounded batch per session, drained by the service worker in callback order. */
internal class AirPlayMediaUpdates {
    data class Batch(
        val track: AirPlayTrack?,
        val trackChanged: Boolean = false,
        val artwork: ByteArray? = null,
        val progress: AirPlayProgress? = null,
        val volume: Float? = null,
    )

    private var currentTrack: AirPlayTrack? = null
    private var pending: Batch? = null

    @Synchronized fun track(track: AirPlayTrack): Boolean = enqueue { previous ->
        if (currentTrack == track) previous
        else {
            currentTrack = track
            Batch(track, trackChanged = true, volume = previous.volume)
        }
    }

    @Synchronized fun artwork(data: ByteArray): Boolean = enqueue { it.copy(artwork = data) }

    @Synchronized fun progress(progress: AirPlayProgress): Boolean = enqueue { it.copy(progress = progress) }

    @Synchronized fun volume(volume: Float): Boolean = enqueue { it.copy(volume = volume) }

    @Synchronized fun take(active: AirPlayMediaUpdates? = this): Batch? =
        pending.takeIf { active === this }.also { pending = null }

    private inline fun enqueue(update: (Batch) -> Batch): Boolean {
        val needsDrain = pending == null
        pending = update(pending ?: Batch(currentTrack))
        return needsDrain
    }
}
