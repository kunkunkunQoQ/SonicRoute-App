package org.sonicroute.platform

import android.os.Build
import android.os.Handler
import android.os.Looper
import org.sonicroute.core.AppUpdateEvaluator
import org.sonicroute.core.SonicRouteRepository
import org.sonicroute.core.UpdateCheckOutcome
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

data class AppUpdateState(
    val checking: Boolean = false,
    val checkId: Long = 0L,
    val outcome: UpdateCheckOutcome? = null
)

data class HttpUpdateResponse(
    val statusCode: Int,
    val headers: Map<String, String>,
    val body: ByteArray?
)

class UpdateCallHandle {
    private val cancelled = AtomicBoolean(false)
    private val activeConnection = AtomicReference<HttpsURLConnection?>(null)

    val isCancelled: Boolean get() = cancelled.get()

    internal fun bind(connection: HttpsURLConnection) {
        activeConnection.set(connection)
        if (cancelled.get()) {
            disconnectQuietly(connection)
        }
    }

    internal fun clear(connection: HttpsURLConnection) {
        activeConnection.compareAndSet(connection, null)
    }

    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        val connection = activeConnection.getAndSet(null) ?: return
        val closer = Thread({ disconnectQuietly(connection) }, "SonicRoute-UpdateCancel")
        closer.isDaemon = true
        closer.start()
    }

    private fun disconnectQuietly(connection: HttpsURLConnection) {
        runCatching { connection.disconnect() }
    }
}

fun interface AppUpdateTransport {
    @Throws(IOException::class)
    fun fetchReleases(url: String, userAgent: String, handle: UpdateCallHandle): HttpUpdateResponse
}

/**
 * Native Android HTTPS client for GitHub Releases API.
 * Strictly enforces HTTPS without any GitHub token, enforces timeouts and body size limits,
 * and releases connections deterministically.
 */
object GitHubHttpsUpdateTransport : AppUpdateTransport {
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
    private const val MAX_REDIRECTS = 3

    override fun fetchReleases(url: String, userAgent: String, handle: UpdateCallHandle): HttpUpdateResponse {
        var currentUrl = url
        var redirects = 0
        while (true) {
            if (handle.isCancelled || Thread.currentThread().isInterrupted) {
                throw IOException("Update check cancelled")
            }
            if (!SonicRouteRepository.isSafeGitHubApiUrl(currentUrl)) {
                throw IOException("Refusing non-GitHub or non-HTTPS API URL")
            }
            val connection = (URL(currentUrl).openConnection() as? HttpsURLConnection)
                ?: throw IOException("Expected HTTPS connection")
            handle.bind(connection)
            try {
                connection.requestMethod = "GET"
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                connection.setRequestProperty("User-Agent", userAgent)

                val status = connection.responseCode
                if (status in listOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location")?.trim()
                    if (location.isNullOrEmpty() || redirects >= MAX_REDIRECTS || !SonicRouteRepository.isSafeGitHubApiUrl(location)) {
                        throw IOException("Invalid or excessive HTTPS redirect")
                    }
                    redirects++
                    currentUrl = location
                    continue
                }

                val headers = LinkedHashMap<String, String>()
                for ((key, values) in connection.headerFields) {
                    if (key != null && !values.isNullOrEmpty()) {
                        headers[key] = values.joinToString(", ")
                    }
                }
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.use { readBounded(it, handle) }
                return HttpUpdateResponse(status, headers, body)
            } finally {
                handle.clear(connection)
                runCatching { connection.disconnect() }
            }
        }
    }

    private fun readBounded(stream: InputStream, handle: UpdateCallHandle): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            if (handle.isCancelled || Thread.currentThread().isInterrupted) {
                throw IOException("Update check cancelled")
            }
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_RESPONSE_BYTES) {
                throw IOException("GitHub API response exceeded size cap")
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }
}

/**
 * User-triggered update check controller.
 * Holds zero background timers, zero polling loops, zero idle threads, and zero Activity references.
 */
class AppUpdateController(
    private val currentVersionProvider: () -> String,
    private val supportedAbisProvider: () -> List<String> = { Build.SUPPORTED_ABIS.toList() },
    defaultTransport: AppUpdateTransport = GitHubHttpsUpdateTransport
) {
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val listeners = CopyOnWriteArraySet<(AppUpdateState) -> Unit>()

    @Volatile
    private var transport: AppUpdateTransport = defaultTransport

    private var activeToken = 0L
    private var activeHandle: UpdateCallHandle? = null
    private var activeThread: Thread? = null
    private var state = AppUpdateState()

    fun currentState(): AppUpdateState = synchronized(lock) { state }

    fun addListener(listener: (AppUpdateState) -> Unit) {
        listeners += listener
        listener(currentState())
    }

    fun removeListener(listener: (AppUpdateState) -> Unit) {
        listeners -= listener
    }

    /**
     * Starts a manual update check. Returns false if a check is already in progress.
     */
    fun checkNow(includePrerelease: Boolean = false): Boolean {
        val token: Long
        val handle: UpdateCallHandle
        val snapshot: AppUpdateState
        val version = currentVersionProvider().trim()
        val abis = supportedAbisProvider()
        val currentTransport = transport

        synchronized(lock) {
            if (state.checking) return false
            token = ++activeToken
            handle = UpdateCallHandle()
            activeHandle = handle
            snapshot = state.copy(checking = true)
            state = snapshot
        }
        publish(snapshot)

        val worker = Thread({
            val outcome = try {
                val userAgent = "SonicRoute-Android/${version.ifEmpty { "unknown" }}"
                val response = currentTransport.fetchReleases(
                    url = SonicRouteRepository.RELEASES_API_URL,
                    userAgent = userAgent,
                    handle = handle
                )
                AppUpdateEvaluator.evaluateHttpResponse(
                    statusCode = response.statusCode,
                    headers = response.headers,
                    body = response.body,
                    currentVersion = version,
                    includePrerelease = includePrerelease,
                    dedicatedAndroidRepo = true,
                    supportedAbis = abis
                )
            } catch (_: IOException) {
                if (handle.isCancelled || Thread.currentThread().isInterrupted) null
                else UpdateCheckOutcome.NetworkError
            } catch (_: Exception) {
                if (handle.isCancelled || Thread.currentThread().isInterrupted) null
                else UpdateCheckOutcome.InvalidResponse
            }

            val updated: AppUpdateState? = synchronized(lock) {
                if (token != activeToken) return@synchronized null
                activeHandle = null
                activeThread = null
                if (outcome == null) {
                    state = state.copy(checking = false)
                } else {
                    state = AppUpdateState(
                        checking = false,
                        checkId = state.checkId + 1L,
                        outcome = outcome
                    )
                }
                state
            }
            if (updated != null) {
                publish(updated)
            }
        }, "SonicRoute-UpdateCheck")
        worker.isDaemon = true
        synchronized(lock) {
            if (token == activeToken && state.checking) {
                activeThread = worker
            } else {
                return false
            }
        }
        worker.start()
        return true
    }

    /**
     * Cancels any in-flight check and releases its network resources immediately.
     */
    fun cancelInFlight() {
        val handle: UpdateCallHandle?
        val worker: Thread?
        val updated: AppUpdateState?
        synchronized(lock) {
            if (!state.checking) return
            activeToken++
            handle = activeHandle
            worker = activeThread
            activeHandle = null
            activeThread = null
            state = state.copy(checking = false)
            updated = state
        }
        handle?.cancel()
        worker?.interrupt()
        if (updated != null) {
            publish(updated)
        }
    }

    /** Test-only seam for deterministic instrumentation tests; restores production transport when null. */
    fun setTransportForTesting(override: AppUpdateTransport?) {
        cancelInFlight()
        transport = override ?: GitHubHttpsUpdateTransport
        val reset = synchronized(lock) {
            state = AppUpdateState()
            state
        }
        publish(reset)
    }

    private fun publish(snapshot: AppUpdateState) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            for (listener in listeners) listener(snapshot)
        } else {
            main.post {
                for (listener in listeners) listener(snapshot)
            }
        }
    }
}
