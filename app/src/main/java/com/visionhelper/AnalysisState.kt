package com.visionhelper

import java.util.concurrent.CopyOnWriteArrayList

data class DetectionStats(
    val running: Boolean = false,
    val heads: Int = 0,
    val persons: Int = 0,
    val maxConfidence: Float = 0f,
    val fps: Float = 0f,
    val inferenceMs: Float = 0f,
    val frames: Long = 0L,
    val overlayActive: Boolean = false,
    val accelerator: String = "CPU (4 threads)"
)

data class HistoryEntry(
    val time: String,
    val heads: Int,
    val persons: Int,
    val maxConfidence: Float,
    val fps: Float,
    val inferenceMs: Float
)

/**
 * Etat partage entre le service de capture et l'activite (meme processus).
 */
object AnalysisState {

    @Volatile
    var stats: DetectionStats = DetectionStats()
        private set

    private val historyList = ArrayList<HistoryEntry>()
    private val listeners = CopyOnWriteArrayList<(DetectionStats) -> Unit>()
    private val historyListeners = CopyOnWriteArrayList<() -> Unit>()

    fun update(newStats: DetectionStats) {
        stats = newStats
        for (l in listeners) {
            try {
                l(newStats)
            } catch (_: Throwable) {
            }
        }
    }

    fun addListener(l: (DetectionStats) -> Unit) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: (DetectionStats) -> Unit) {
        listeners.remove(l)
    }

    fun addHistoryListener(l: () -> Unit) {
        if (!historyListeners.contains(l)) historyListeners.add(l)
    }

    fun removeHistoryListener(l: () -> Unit) {
        historyListeners.remove(l)
    }

    fun addHistory(entry: HistoryEntry) {
        synchronized(historyList) {
            historyList.add(0, entry)
            while (historyList.size > 30) {
                historyList.removeAt(historyList.size - 1)
            }
        }
        notifyHistory()
    }

    fun historySnapshot(): List<HistoryEntry> =
        synchronized(historyList) { ArrayList(historyList) }

    fun clearHistory() {
        synchronized(historyList) { historyList.clear() }
        notifyHistory()
    }

    private fun notifyHistory() {
        for (l in historyListeners) {
            try {
                l()
            } catch (_: Throwable) {
            }
        }
    }
}
