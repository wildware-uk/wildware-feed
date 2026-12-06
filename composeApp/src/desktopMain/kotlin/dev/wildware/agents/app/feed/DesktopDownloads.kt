package dev.wildware.agents.app.feed

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import java.net.URI

/**
 * The desktop's downloads. One of these lives as long as the app and has a scope of its own, so a
 * download is not tied to the chip that started it: scrolling away or changing page does nothing to
 * it. Only Cancel, or quitting the app, stops one.
 *
 * Each file goes to `<name>.part` in the folder and takes its final name when whole. If the connection
 * drops it asks again for the rest (`Range`), up to three times, after 1, 3 and 10 seconds.
 */
class DesktopDownloads(
    private val engine: () -> HttpClientEngine,
    private val folder: () -> File = { DesktopMediaHandler.defaultDownloads() },
    private val reveal: (File) -> Boolean = { SavedFiles.reveal(it) },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Waits before try number n (1, 2, 3). Tests make it instant. */
    private val backoff: List<Long> = listOf(1_000, 3_000, 10_000),
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    /** The most a progress update is sent, in milliseconds. */
    private val tickMs: Long = 250,
    private val keep: Int = 30,
) : Downloads {
    private class Entry(val file: FileAttachment, val auth: MediaAuth?, val target: File) {
        val partial: File = File(target.parentFile, target.name + ".part")
        var job: Job? = null
        val result = CompletableDeferred<Download>()
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val state = MutableStateFlow<List<Download>>(emptyList())
    override val all: StateFlow<List<Download>> = state.asStateFlow()

    override fun start(file: FileAttachment, auth: MediaAuth?) {
        begin(file, auth)
    }

    /** Starts [file] (or joins the one already coming down) and waits for how it ended. */
    suspend fun download(file: FileAttachment, auth: MediaAuth?): Download = begin(file, auth).result.await()

    private fun begin(file: FileAttachment, auth: MediaAuth?): Entry = synchronized(lock) {
        entries[file.id]?.let { old ->
            if (current(old.file.id)?.running == true) return old
            // A failed one left its half; starting over takes a fresh name, so the half goes.
            if (current(old.file.id)?.state is DownloadState.Failed) old.partial.delete()
        }
        val dir = folder().apply { mkdirs() }
        val target = reserve(dir, DesktopMediaHandler.safeFileName(file.name))
        val entry = Entry(file, auth, target)
        entries[file.id] = entry
        state.update { list ->
            (listOf(Download(file.id, target.name, target.path, 0, null, 0, null, DownloadState.Running)) + list.filter { it.id != file.id })
                .let { trimmed(it) }
        }
        entry.job = scope.launch { run(entry) }
        entry
    }

    private fun trimmed(list: List<Download>): List<Download> {
        if (list.size <= keep) return list
        var extra = list.size - keep
        return list.reversed().filter { d -> if (extra > 0 && d.finished) { extra--; false } else true }.reversed()
    }

    /** A name nobody has: not in the folder, not a download going to it, and no `.part` of one either. */
    private fun reserve(dir: File, name: String): File {
        val taken = entries.values.filter { current(it.file.id)?.running == true }.map { it.target }.toSet()
        var n = 1
        val stem = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
        while (true) {
            val candidate = if (n == 1) File(dir, name) else File(dir, "$stem ($n)$ext")
            if (!candidate.exists() && candidate !in taken && !File(dir, candidate.name + ".part").exists()) {
                // Claimed on disk too, so a second app instance does not take it.
                File(dir, candidate.name + ".part").createNewFile()
                return candidate
            }
            n++
        }
    }

    private fun current(id: String): Download? = state.value.firstOrNull { it.id == id }

    private fun update(id: String, change: (Download) -> Download) = state.update { list -> list.map { if (it.id == id) change(it) else it } }

    private fun finish(entry: Entry, to: DownloadState) {
        update(entry.file.id) { it.copy(state = to, bytesPerSecond = 0, secondsLeft = null) }
        entry.result.complete(current(entry.file.id)!!)
    }

    private suspend fun run(entry: Entry) {
        try {
            transfer(entry)
            if (!entry.partial.renameTo(entry.target)) {
                entry.partial.copyTo(entry.target, overwrite = true)
                entry.partial.delete()
            }
            // It came from an agent, through the dashboard: the computer treats it as from the internet.
            DesktopMediaHandler.markFromInternet(entry.target)
            update(entry.file.id) { d -> d.copy(done = entry.target.length(), total = d.total ?: entry.target.length()) }
            finish(entry, DownloadState.Done)
        } catch (stopped: CancellationException) {
            entry.partial.delete()
            if (current(entry.file.id)?.running == true) finish(entry, DownloadState.Cancelled)
            throw stopped
        } catch (failed: Throwable) {
            // Only a stopped download deletes its part; a failed one keeps it so Retry carries on.
            finish(entry, DownloadState.Failed(failed.message?.takeIf { it.isNotBlank() } ?: "no connection"))
        }
    }

    /** Fetches until whole, asking again for the rest when the connection drops. */
    private suspend fun transfer(entry: Entry) {
        var tries = 0
        while (true) {
            try {
                fetch(entry)
                return
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (failed: Throwable) {
                if (failed is Refused || tries >= backoff.size) throw failed
                delay(backoff[tries++])
            }
        }
    }

    /** The dashboard said no, and asking again won't change it. */
    private class Refused(words: String) : Exception(words)

    private suspend fun fetch(entry: Entry) {
        HttpClient(engine()) { followRedirects = false; expectSuccess = false }.use { http ->
            var url = entry.file.url
            var hops = 0
            while (true) {
                val have = entry.partial.length()
                val keepGoing = http.prepareGet(url) {
                    // The key goes only to the dashboard's own address, on every hop: a signed link elsewhere gets none.
                    entry.auth.headersFor(url).forEach { (name, value) -> header(name, value) }
                    if (have > 0) header(HttpHeaders.Range, "bytes=$have-")
                }.execute { response ->
                    val code = response.status.value
                    when {
                        code in setOf(301, 302, 303, 307, 308) -> {
                            val to = response.headers[HttpHeaders.Location] ?: throw Refused("the dashboard sent it somewhere with no address")
                            if (++hops > 5) throw Refused("too many redirects")
                            url = URI(url).resolve(to).toString()
                            true
                        }
                        code == 416 -> {
                            // What is here doesn't fit what is there: start the file over.
                            entry.partial.writeBytes(ByteArray(0))
                            throw IllegalStateException("the file changed")
                        }
                        response.status == HttpStatusCode.PartialContent -> {
                            val range = response.headers[HttpHeaders.ContentRange]
                            val from = range?.substringAfter("bytes ", "")?.substringBefore('-')?.toLongOrNull()
                            if (from != have) {
                                entry.partial.writeBytes(ByteArray(0))
                                throw IllegalStateException("the file changed")
                            }
                            val total = range?.substringAfterLast('/')?.toLongOrNull()
                            copy(entry, response, append = true, total = total)
                            false
                        }
                        response.status.isSuccess() -> {
                            // The whole file, whatever was asked: start over.
                            copy(entry, response, append = false, total = response.headers[HttpHeaders.ContentLength]?.toLongOrNull())
                            false
                        }
                        code in 500..599 -> throw IllegalStateException("the dashboard answered $code")
                        else -> throw Refused("the dashboard answered $code")
                    }
                }
                if (!keepGoing) return
            }
        }
    }

    /** The dashboard hands a big file to its media edge when asked with `redirect=1`: the bytes then skip it. */

    private suspend fun copy(entry: Entry, response: HttpResponse, append: Boolean, total: Long?) {
        val id = entry.file.id
        val file = RandomAccessFile(entry.partial, "rw")
        file.use { out ->
            if (append) out.seek(out.length()) else out.setLength(0)
            var done = out.length()
            update(id) { it.copy(done = done, total = total ?: it.total) }
            val samples = ArrayDeque<Pair<Long, Long>>().apply { addLast(now() to done) }
            var lastTick = now()
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(64 * 1024)
            val shown = total
            while (true) {
                val n = channel.readAvailable(buffer, 0, buffer.size)
                if (n < 0) break
                out.write(buffer, 0, n)
                done += n
                val t = now()
                samples.addLast(t to done)
                while (samples.size > 2 && t - samples.first().first > 2_000) samples.removeFirst()
                if (t - lastTick >= tickMs) {
                    lastTick = t
                    publish(id, done, shown, samples)
                }
            }
            publish(id, done, shown, samples)
            if (shown != null && done < shown) throw java.io.IOException("the connection dropped")
        }
    }

    private fun publish(id: String, done: Long, total: Long?, samples: ArrayDeque<Pair<Long, Long>>) {
        val (t0, b0) = samples.first()
        val (t1, b1) = samples.last()
        val speed = if (t1 > t0) (b1 - b0) * 1_000 / (t1 - t0) else 0L
        val left = if (total != null && speed > 0) maxOf(0L, (total - done + speed - 1) / speed) else null
        update(id) { it.copy(done = done, total = total ?: it.total, bytesPerSecond = speed, secondsLeft = left) }
    }

    override fun cancel(id: String) {
        val entry = synchronized(lock) { entries[id] } ?: return
        if (current(id)?.running != true) return
        entry.job?.cancel()
    }

    override fun retry(id: String) {
        val old = synchronized(lock) { entries[id] } ?: return
        val d = current(id) ?: return
        if (d.running || d.state == DownloadState.Done) return
        // The old name is still reserved by its leftover part (a failed one): the part is carried on from.
        synchronized(lock) {
            val entry = Entry(old.file, old.auth, old.target)
            if (!entry.partial.exists()) entry.partial.createNewFile()
            entries[id] = entry
            update(id) { it.copy(state = DownloadState.Running, bytesPerSecond = 0, secondsLeft = null, done = entry.partial.length()) }
            entry.job = scope.launch { run(entry) }
        }
    }

    override fun clearFinished() {
        synchronized(lock) { entries.values.filter { current(it.file.id)?.state is DownloadState.Failed }.forEach { it.partial.delete() } }
        state.update { list -> list.filter { it.running } }
        synchronized(lock) { entries.keys.retainAll(state.value.map { it.id }.toSet()) }
    }

    override fun showInFolder(id: String): Boolean {
        val d = current(id)?.takeIf { it.state == DownloadState.Done } ?: return false
        val file = File(d.target).takeIf { it.exists() } ?: return false
        return reveal(file)
    }

    /** Where [id] was saved, once it is whole. */
    fun savedAs(id: String): File? = current(id)?.takeIf { it.state == DownloadState.Done }?.let { File(it.target) }

    /** Stops everything and removes the half-written files: the app is quitting. Best effort. */
    fun shutdown() {
        val parts = synchronized(lock) { entries.values.filter { current(it.file.id)?.running == true }.map { it.partial } }
        scope.cancel()
        parts.forEach { runCatching { it.delete() } }
    }

    companion object {
        /** [url] asking the dashboard for a signed link to its media edge (`redirect=1`), where it has one. */
        fun withRedirect(url: String): String = if (url.contains("redirect=")) url else url + (if ('?' in url) "&" else "?") + "redirect=1"

        private var shared: DesktopDownloads? = null

        /** The one for the whole app, made when first asked for. */
        fun shared(engine: () -> HttpClientEngine): DesktopDownloads = synchronized(this) {
            shared ?: DesktopDownloads(engine).also { made ->
                shared = made
                Runtime.getRuntime().addShutdownHook(Thread { made.shutdown() })
            }
        }
    }
}
