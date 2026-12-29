package com.ytaudio.offline.audio

import kotlin.random.Random

data class SmartTrackRef(
    val id: String,
    val artist: String,
    val lastPlayedAt: Long = 0L,
    val playCount: Int = 0
)

/**
 * Hidden Smart Shuffle algorithm (runs automatically when Shuffle is enabled):
 * 1. Balanced Artist Spread (Spotify-style jittered equal spacing): spreads songs by the same
 *    artist evenly across the entire queue instead of randomly clumping them.
 * 2. Recency Anti-Repeat Bias: gently pushes recently-played tracks toward the later half of
 *    the cycle so songs just heard don't immediately replay.
 * 3. Adjacent De-Clump Pass: eliminates back-to-back same-artist collisions when any swap exists.
 */
object SmartShuffleEngine {

    fun pickRandomStartIndex(size: Int, random: Random = Random.Default): Int {
        if (size <= 1) return 0
        return random.nextInt(size)
    }

    fun buildSmartShuffleOrder(
        tracks: List<SmartTrackRef>,
        currentIndex: Int,
        random: Random = Random.Default
    ): IntArray {
        if (tracks.isEmpty()) return IntArray(0)
        if (tracks.size == 1) return intArrayOf(0)

        val safeCurrent = currentIndex.coerceIn(0, tracks.lastIndex)
        val remainingIndices = tracks.indices.filter { it != safeCurrent }

        // Normalize recency rank into [0.0, 1.0] (1.0 = most recently played -> biased later)
        val playedTimestamps = remainingIndices
            .map { tracks[it].lastPlayedAt }
            .filter { it > 0L }
            .sorted()
        val recencyScore = HashMap<Int, Double>(remainingIndices.size)
        for (idx in remainingIndices) {
            val ts = tracks[idx].lastPlayedAt
            if (ts <= 0L || playedTimestamps.isEmpty()) {
                recencyScore[idx] = 0.0
            } else {
                val rank = playedTimestamps.indexOfFirst { it >= ts }.coerceAtLeast(0)
                recencyScore[idx] = (rank + 1).toDouble() / playedTimestamps.size.toDouble()
            }
        }

        // Group remaining indices by normalized artist (blank artists stay unique)
        val groups = LinkedHashMap<String, MutableList<Int>>()
        for (idx in remainingIndices) {
            val normArtist = tracks[idx].artist.trim().lowercase()
            val key = if (normArtist.isBlank()) "__unique_$idx" else normArtist
            groups.getOrPut(key) { mutableListOf() }.add(idx)
        }

        // Assign each track a balanced slot in [0.0, 1.0] with controlled random phase + jitter
        val scored = ArrayList<Pair<Int, Double>>(remainingIndices.size)
        for ((_, group) in groups) {
            // Shuffle within artist, then lightly sort by recency so less-recent tracks come earlier
            group.shuffle(random)
            if (group.size > 1) {
                group.sortBy { (recencyScore[it] ?: 0.0) * 0.45 + random.nextDouble() * 0.55 }
            }
            val k = group.size
            val step = 1.0 / k.toDouble()
            val phaseOffset = random.nextDouble() * step
            for (posInGroup in 0 until k) {
                val idx = group[posInGroup]
                val jitter = (random.nextDouble() * 2.0 - 1.0) * (step * 0.18)
                val recencyBias = (recencyScore[idx] ?: 0.0) * 0.14
                val slot = (posInGroup * step + phaseOffset + jitter + recencyBias)
                scored.add(idx to slot)
            }
        }

        scored.sortBy { it.second }
        val ordered = MutableList(tracks.size) { 0 }
        ordered[0] = safeCurrent
        for (i in scored.indices) {
            ordered[i + 1] = scored[i].first
        }

        // Final adjacent de-clump pass (keeps index 0 fixed)
        for (i in 1 until ordered.size) {
            val prevArtist = tracks[ordered[i - 1]].artist.trim().lowercase()
            val curArtist = tracks[ordered[i]].artist.trim().lowercase()
            if (prevArtist.isNotBlank() && prevArtist == curArtist) {
                val swapIdx = ((i + 1) until ordered.size).firstOrNull { j ->
                    val candArtist = tracks[ordered[j]].artist.trim().lowercase()
                    candArtist.isBlank() || candArtist != prevArtist
                }
                if (swapIdx != null) {
                    val tmp = ordered[i]
                    ordered[i] = ordered[swapIdx]
                    ordered[swapIdx] = tmp
                }
            }
        }

        return ordered.toIntArray()
    }
}
