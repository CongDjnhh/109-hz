package com.ytaudio.offline.audio

import kotlin.random.Random

data class SmartTrackRef(
    val id: String,
    val artist: String
)

/**
 * History-aware Fisher-Yates shuffle that avoids repeating tracks within a cycle
 * and spaces out back-to-back tracks from the same artist when alternatives exist.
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
        val remaining = tracks.indices.filter { it != safeCurrent }.toMutableList()
        remaining.shuffle(random)

        val ordered = mutableListOf(safeCurrent)
        var lastArtist = tracks[safeCurrent].artist.trim().lowercase()

        while (remaining.isNotEmpty()) {
            val diffIdx = remaining.indexOfFirst { idx ->
                val artist = tracks[idx].artist.trim().lowercase()
                artist.isBlank() || artist != lastArtist
            }
            val chosenPos = if (diffIdx >= 0) diffIdx else 0
            val chosenTrackIndex = remaining.removeAt(chosenPos)
            ordered.add(chosenTrackIndex)
            lastArtist = tracks[chosenTrackIndex].artist.trim().lowercase()
        }

        return ordered.toIntArray()
    }
}
