package com.lanpage.app

import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Global download queue / adaptive concurrency settings (3.6.0). */
data class DownloadSettings(
    val enabled: Boolean = true,
    /** Uplink capacity of this machine in Mbps. 100 Mbps = 12.5 MB/s. */
    val uplinkMbps: Int = 100,
    /** Files at or above this size enter the managed queue. */
    val thresholdMb: Int = 64
) {
    val thresholdBytes: Long get() = thresholdMb.toLong() * 1024L * 1024L
}

/**
 * Adaptive concurrency rule for one large file download:
 *  - every stream reserves 20 Mbps so downloaders keep reasonable speed;
 *  - files >= 512 MB are capped at 5 concurrent downloads (1 GB example);
 *  - files >= 2 GB are capped at 2;
 *  - never more than 16 concurrent streams.
 */
object DownloadRules {
    const val PER_STREAM_MBPS = 20
    fun maxConcurrentFor(totalBytes: Long, uplinkMbps: Int): Int {
        val mb = totalBytes.toDouble() / (1024.0 * 1024.0)
        val up = uplinkMbps.coerceIn(1, 100000)
        val byBandwidth = floor(up.toDouble() / PER_STREAM_MBPS.toDouble()).toInt().coerceIn(1, 16)
        return when {
            mb >= 2048.0 -> min(byBandwidth, 2)
            mb >= 512.0 -> min(byBandwidth, 5)
            else -> byBandwidth
        }
    }
}

/** Result of asking for a download slot. */
sealed class DownloadSlot {
    class Granted(val lease: DownloadLease) : DownloadSlot()
    class Queued(
        val ticket: String,
        val position: Int,
        val ahead: Int,
        val waitingCount: Int,
        val maxConcurrent: Int,
        val estWaitSec: Int
    ) : DownloadSlot()
}

/** A granted download slot; [release] must be called when the response finishes or aborts. */
class DownloadLease internal constructor(
    internal val queue: DownloadQueue,
    internal val activeId: Long
) {
    private val released = java.util.concurrent.atomic.AtomicBoolean(false)
    fun release() {
        if (released.compareAndSet(false, true)) queue.releaseActive(activeId)
    }
}

data class ActiveDownloadInfo(
    val id: Long, val ticket: String, val ip: String, val site: String, val siteTitle: String,
    val path: String, val fileName: String, val totalBytes: Long, val sentBytes: Long,
    val speedBps: Long, val startedAt: Long, val maxConcurrent: Int
)
data class WaitingDownloadInfo(
    val position: Int, val ticket: String, val ip: String, val waitedSec: Int,
    val sizeBytes: Long, val maxConcurrent: Int, val estWaitSec: Int
)
data class FileQueueInfo(
    val key: String, val site: String, val siteTitle: String, val path: String, val fileName: String,
    val totalBytes: Long, val maxConcurrent: Int, val activeCount: Int, val waiting: List<WaitingDownloadInfo>
)
data class DownloadQueueSnapshot(
    val active: List<ActiveDownloadInfo>, val queues: List<FileQueueInfo>, val totalWaiting: Int
)

/**
 * In-memory per-file download queue. Large files are limited to an adaptive
 * number of active streams; extra requests get a ticket and a position, and
 * the waiting page polls [status] until it becomes their turn.
 */
class DownloadQueue {
    private class Active(
        val id: Long, val key: String, val ticket: String, val ip: String,
        val site: String, val siteTitle: String, val path: String, val fileName: String,
        val totalBytes: Long, val startedAt: Long, val maxConcurrent: Int,
        val progress: () -> Long
    ) {
        var lastBytes: Long = 0L
        var lastAt: Long = startedAt
        var speedBps: Long = 0L
        fun sample(now: Long): Long {
            val b = try { progress() } catch (_: Throwable) { lastBytes }
            val dt = now - lastAt
            if (dt >= 250L) {
                val delta = b - lastBytes
                if (delta >= 0L) {
                    val inst = delta * 1000L / dt
                    speedBps = if (speedBps <= 0L) inst else (speedBps * 2L + inst) / 3L
                }
                lastBytes = b
                lastAt = now
            }
            return b
        }
    }

    private class Waiter(
        val ticket: String, val ip: String, val at: Long,
        var lastSeen: Long, val sizeBytes: Long, val maxConcurrent: Int
    )

    private val lock = Any()
    private val rng = SecureRandom()
    private var seq = 1L
    private val active = ArrayList<Active>()
    private val queues = LinkedHashMap<String, ArrayDeque<Waiter>>()
    private val ticketKey = HashMap<String, String>()
    private val queueMeta = HashMap<String, Pair<String, String>>()

    private fun newTicket(): String {
        val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
        val sb = StringBuilder("q")
        repeat(15) { sb.append(alphabet[rng.nextInt(alphabet.length)]) }
        return sb.toString()
    }

    private fun cleanTicket(raw: String?): String? {
        val t = raw?.trim().orEmpty()
        if (t.length !in 6..40) return null
        if (!Regex("^[A-Za-z0-9_-]+$").matches(t)) return null
        return t
    }

    private fun queueOf(key: String): ArrayDeque<Waiter> = queues.getOrPut(key) { ArrayDeque() }

    private fun dropQueueIfEmpty(key: String) {
        val q = queues[key] ?: return
        if (q.isEmpty()) queues.remove(key)
    }

    /** Removes waiting pages that stopped polling for 90 seconds. */
    private fun pruneLocked(now: Long) {
        val it = queues.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            val dq = e.value
            val removed = ArrayList<Waiter>()
            val keep = ArrayDeque<Waiter>()
            for (w in dq) {
                if (!(now - w.lastSeen > 90_000L)) keep.add(w) else { removed.add(w); ticketKey.remove(w.ticket, e.key) }
            }
            if (keep.isEmpty()) it.remove()
            else if (removed.isNotEmpty()) { e.setValue(keep) }
        }
        // also remove orphan ticket mappings
        val valid = HashSet<String>()
        for (e in queues) for (w in e.value) valid.add(w.ticket)
        ticketKey.keys.removeAll { it !in valid }
    }

    private fun activeFor(key: String): List<Active> = active.filter { it.key == key && it.startedAt > 0L }

    private fun estimateWaitLocked(key: String, ahead: Int, size: Long, maxC: Int, uplinkMbps: Int): Int {
        val act = activeFor(key)
        // Even the head waiter must wait for one active stream to finish when all slots are busy.
        val jobs = if (ahead <= 0) { if (act.size >= maxC) 1 else 0 } else ahead
        if (jobs <= 0) return 0
        val avgRemaining = if (act.isNotEmpty()) {
            act.map { max(0L, it.totalBytes - it.lastBytes) }.average().toLong()
        } else size
        val perStreamBps = (uplinkMbps.coerceAtLeast(1) * 1_000_000.0 / 8.0) / max(1, maxC)
        val bps = max(perStreamBps, 1.0)
        val sec = ceil(jobs.toDouble() * max(1L, avgRemaining).toDouble() / bps).toLong()
        return sec.coerceIn(1L, 86_400L).toInt()
    }

    private fun queuedLocked(key: String, w: Waiter, uplinkMbps: Int): DownloadSlot.Queued {
        val dq = queues[key] ?: ArrayDeque<Waiter>()
        var index = 0
        var found = false
        for ((i, x) in dq.withIndex()) { if (x.ticket == w.ticket) { index = i; found = true; break } }
        if (!found) { dq.addLast(w); index = dq.size - 1 }
        return DownloadSlot.Queued(
            ticket = w.ticket, position = index + 1, ahead = index, waitingCount = dq.size,
            maxConcurrent = w.maxConcurrent, estWaitSec = estimateWaitLocked(key, index, w.sizeBytes, w.maxConcurrent, uplinkMbps)
        )
    }

    /**
     * Requests a slot for one file download. When the caller supplies a ticket
     * from the waiting page, the same queue position is kept. A new request
     * never jumps ahead of existing waiters.
     */
    fun acquire(
        key: String, ip: String, rawTicket: String?, totalBytes: Long, fileName: String,
        site: String, siteTitle: String, path: String, maxConcurrent: Int, uplinkMbps: Int,
        progress: () -> Long
    ): DownloadSlot {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            pruneLocked(now)
            val given = cleanTicket(rawTicket)
            val dq = queues[key]
            if (given != null && dq != null) {
                val existing = dq.firstOrNull { it.ticket == given }
                if (existing != null) {
                    existing.lastSeen = now
                    // Only the head of the queue may take a free slot.
                    if (dq.first().ticket == given && activeFor(key).size < maxConcurrent) {
                        dq.remove(existing)
                        ticketKey.remove(given, key)
                        dropQueueIfEmpty(key)
                        return DownloadSlot.Granted(makeActiveLocked(key, given, ip, totalBytes, fileName, site, siteTitle, path, maxConcurrent, progress, now))
                    }
                    return queuedLocked(key, existing, uplinkMbps)
                }
            }
            val q = queues[key]
            if ((q == null || q.isEmpty()) && activeFor(key).size < maxConcurrent) {
                val ticket = given ?: newTicket()
                return DownloadSlot.Granted(makeActiveLocked(key, ticket, ip, totalBytes, fileName, site, siteTitle, path, maxConcurrent, progress, now))
            }
            var ticket = given
            if (ticket == null || ticketKey.containsKey(ticket)) ticket = newTicket()
            queueMeta[key] = site to siteTitle
            val w = Waiter(ticket, ip, now, now, totalBytes, maxConcurrent)
            val dq2 = queueOf(key)
            dq2.addLast(w)
            ticketKey[ticket] = key
            return queuedLocked(key, w, uplinkMbps)
        }
    }

    private fun makeActiveLocked(
        key: String, ticket: String, ip: String, totalBytes: Long, fileName: String,
        site: String, siteTitle: String, path: String, maxConcurrent: Int, progress: () -> Long, now: Long
    ): DownloadLease {
        val id = seq++
        active.add(Active(id, key, ticket, ip, site, siteTitle, path, fileName, totalBytes, now, maxConcurrent, progress))
        return DownloadLease(this, id)
    }

    internal fun releaseActive(id: Long) {
        synchronized(lock) { active.removeAll { it.id == id } }
    }

    /** Polled by the waiting page. Returns null when expired/unknown or key mismatch. */
    fun status(key: String, rawTicket: String?, uplinkMbps: Int): Map<String, Any>? {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            pruneLocked(now)
            val ticket = cleanTicket(rawTicket) ?: return null
            val dq = queues[key] ?: return null
            val list = dq.toList()
            val idx = list.indexOfFirst { it.ticket == ticket }
            if (idx < 0) return null
            val w = list[idx]
            w.lastSeen = now
            val maxC = w.maxConcurrent
            val act = activeFor(key).size
            val ready = idx == 0 && act < maxC
            return linkedMapOf(
                "ok" to true, "ready" to ready, "ticket" to ticket,
                "position" to idx + 1, "ahead" to idx, "waiting" to dq.size,
                "maxConcurrent" to maxC, "active" to act, "sizeBytes" to w.sizeBytes,
                "estWaitSec" to if (ready) 0 else estimateWaitLocked(key, idx, w.sizeBytes, maxC, uplinkMbps)
            )
        }
    }

    fun snapshot(uplinkMbps: Int = 100): DownloadQueueSnapshot {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            pruneLocked(now)
            val actOut = active.map { a ->
                val b = a.sample(now)
                ActiveDownloadInfo(a.id, a.ticket, a.ip, a.site, a.siteTitle, a.path, a.fileName,
                    a.totalBytes, b, a.speedBps, a.startedAt, a.maxConcurrent)
            }
            val qOut = ArrayList<FileQueueInfo>()
            var totalWaiting = 0
            for ((key, dq) in queues) {
                if (dq.isEmpty()) continue
                val head = dq.first()
                val actCount = activeFor(key).size
                val wOut = ArrayList<WaitingDownloadInfo>()
                var i = 0
                for (w in dq) {
                    wOut.add(WaitingDownloadInfo(i + 1, w.ticket, w.ip, ((now - w.at) / 1000L).toInt(),
                        w.sizeBytes, w.maxConcurrent, estimateWaitLocked(key, i, w.sizeBytes, w.maxConcurrent, uplinkMbps)))
                    i++
                }
                val (site, path) = key.split('|', limit = 2).let { it.getOrElse(0) { "" } to it.getOrElse(1) { "" } }
                val meta = queueMeta[key]
                qOut.add(FileQueueInfo(key, meta?.first ?: site, meta?.second ?: site, path,
                    path.substringAfterLast('/'), head.sizeBytes, head.maxConcurrent, actCount, wOut))
                totalWaiting += dq.size
            }
            return DownloadQueueSnapshot(actOut, qOut, totalWaiting)
        }
    }
}
