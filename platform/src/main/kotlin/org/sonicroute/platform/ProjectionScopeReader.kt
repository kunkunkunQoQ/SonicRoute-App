package org.sonicroute.platform

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Parcelable
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import org.sonicroute.core.Backend
import rikka.shizuku.Shizuku
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** Resolves the user's choice for a projection without creating a duplicate virtual display during screen sharing. */
object ProjectionScopeReader {
    sealed interface Scope {
        data object WholeDevice : Scope
        data class SingleApp(val uid: Int) : Scope
        data object Unknown : Scope
    }

    interface ExternalScopeObserver : AutoCloseable {
        fun awaitReady(timeoutMs: Long)
        fun onDisplayCreated(displayId: Int)
    }

    private val main = Handler(Looper.getMainLooper())
    private var active: AutoCloseable? = null

    fun resolve(context: Context, backend: Backend, projection: MediaProjection, resultData: Intent,
                onResult: (Scope) -> Unit): AutoCloseable {
        check(Looper.myLooper() == Looper.getMainLooper())
        active?.close()
        val grant = runCatching { resultData.extras?.getBinder("android.media.projection.extra.EXTRA_MEDIA_PROJECTION") }.getOrNull()
        val allowed = canInspectProjection(backend, grant)
        val read = Read(context.applicationContext, projection, onResult)
        active = read
        if (allowed && grant != null) read.start(grant) else main.post { read.finish(Scope.Unknown) }
        return read
    }

    fun observeDisplay(context: Context, backend: Backend, projection: MediaProjection, resultData: Intent,
                       onResult: (Scope) -> Unit): ExternalScopeObserver {
        check(Looper.myLooper() == Looper.getMainLooper())
        val grant = runCatching { resultData.extras?.getBinder("android.media.projection.extra.EXTRA_MEDIA_PROJECTION") }.getOrNull()
        if (!canInspectProjection(backend, grant) || grant == null) {
            return object : ExternalScopeObserver {
                @Volatile private var closed = false
                @Volatile private var reported = false
                override fun awaitReady(timeoutMs: Long) = Unit
                override fun onDisplayCreated(displayId: Int) {
                    if (closed || reported) return
                    reported = true
                    main.post { if (!closed) onResult(Scope.Unknown) }
                }
                override fun close() { closed = true }
            }
        }
        active?.close()
        val read = ExternalRead(context.applicationContext, projection, onResult)
        active = read
        read.start(grant)
        return read
    }

    private fun canInspectProjection(backend: Backend, grant: IBinder?): Boolean =
        Build.VERSION.SDK_INT == 36 && backend == Backend.SHIZUKU_ROOT && grant != null && runCatching {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED && Shizuku.getUid() == 0
        }.getOrDefault(false)

    private class Read(val context: Context, val projection: MediaProjection, val result: (Scope) -> Unit) :
        ServiceConnection, AutoCloseable {
        private val id = UUID.randomUUID().toString()
        private val args = Shizuku.UserServiceArgs(ComponentName(context.packageName, ProjectionScopeProbeService::class.java.name))
            .daemon(false).tag("projection-scope-$id").processNameSuffix("projection_scope").debuggable(false).version(1)
        private val lifetime = Binder()
        private var grant: IBinder? = null
        private var display: VirtualDisplay? = null
        private var bound = false
        private var finished = false
        private val timeout = Runnable { finish(Scope.Unknown) }
        private val projectionCallback = object : MediaProjection.Callback() {
            override fun onStop() = finish(Scope.Unknown)
        }

        fun start(token: IBinder) {
            grant = token
            main.postDelayed(timeout, 8_000L)
            runCatching {
                projection.registerCallback(projectionCallback, main)
                bound = true
                Shizuku.bindUserService(args, this)
            }.onFailure { main.post { finish(Scope.Unknown) } }
        }

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            main.post {
                val token = grant ?: return@post
                if (finished) return@post
                val probe = IProjectionScopeProbe.Stub.asInterface(binder)
                Thread({
                    val observing = runCatching { probe.observe(token, lifetime) }.getOrDefault(false)
                    main.post create@{
                        if (finished) return@create
                        if (!observing) { finish(Scope.Unknown); return@create }
                        display = runCatching { projection.createVirtualDisplay("SonicRoute-audio-scope-$id",
                            1, 1, 160, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, main) }.getOrNull()
                        val displayId = display?.display?.displayId
                        if (displayId == null || displayId <= 0) { finish(Scope.Unknown); return@create }
                        Thread({
                            val uid = runCatching { probe.readScope(displayId) }.getOrDefault(SCOPE_UNKNOWN)
                            val scope = when {
                                uid == SCOPE_WHOLE -> Scope.WholeDevice
                                uid >= 0 && Process.isApplicationUid(uid) &&
                                    UserHandle.getUserHandleForUid(uid) == Process.myUserHandle() -> Scope.SingleApp(uid)
                                else -> Scope.Unknown
                            }
                            main.post { finish(scope) }
                        }, "SonicRoute-projection-result").apply { isDaemon = true; start() }
                    }
                }, "SonicRoute-projection-authority").apply { isDaemon = true; start() }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) { main.post { finish(Scope.Unknown) } }
        override fun onBindingDied(name: ComponentName) { main.post { finish(Scope.Unknown) } }
        override fun onNullBinding(name: ComponentName) { main.post { finish(Scope.Unknown) } }

        fun finish(answer: Scope?) {
            if (finished) return
            finished = true
            grant = null
            main.removeCallbacks(timeout)
            runCatching { display?.release() }
            display = null
            runCatching { projection.unregisterCallback(projectionCallback) }
            if (bound) runCatching { Shizuku.unbindUserService(args, this, true) }
            if (active === this) active = null
            if (answer != null) result(answer)
        }

        override fun close() {
            if (Looper.myLooper() == Looper.getMainLooper()) finish(null) else main.post { finish(null) }
        }
    }

    private class ExternalRead(val context: Context, val projection: MediaProjection, val result: (Scope) -> Unit) :
        ServiceConnection, ExternalScopeObserver {
        private val id = UUID.randomUUID().toString()
        private val args = Shizuku.UserServiceArgs(ComponentName(context.packageName, ProjectionScopeProbeService::class.java.name))
            .daemon(false).tag("projection-scope-$id").processNameSuffix("projection_scope").debuggable(false).version(1)
        private val lifetime = Binder()
        private val readyLatch = CountDownLatch(1)
        private var grant: IBinder? = null
        private var probe: IProjectionScopeProbe? = null
        private var observed = false
        private var pendingDisplayId: Int? = null
        private var readStarted = false
        private var bound = false
        @Volatile private var finished = false
        private val bindTimeout = Runnable { finish(Scope.Unknown) }
        private val readTimeout = Runnable { finish(Scope.Unknown) }
        private val projectionCallback = object : MediaProjection.Callback() {
            override fun onStop() = finish(null)
        }

        fun start(token: IBinder) {
            grant = token
            main.postDelayed(bindTimeout, 3_000L)
            runCatching {
                projection.registerCallback(projectionCallback, main)
                bound = true
                Shizuku.bindUserService(args, this)
            }.onFailure { main.post { finish(Scope.Unknown) } }
        }

        override fun awaitReady(timeoutMs: Long) {
            if (finished) return
            runCatching { readyLatch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        }

        override fun onDisplayCreated(displayId: Int) {
            if (finished) return
            main.post { beginRead(displayId) }
        }

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            main.post {
                val token = grant ?: return@post
                if (finished) return@post
                val svc = IProjectionScopeProbe.Stub.asInterface(binder)
                Thread({
                    val observing = runCatching { svc.observe(token, lifetime) }.getOrDefault(false)
                    main.post ready@{
                        if (finished) return@ready
                        if (!observing) { finish(Scope.Unknown); return@ready }
                        probe = svc
                        observed = true
                        main.removeCallbacks(bindTimeout)
                        readyLatch.countDown()
                        pendingDisplayId?.let { idToRead ->
                            pendingDisplayId = null
                            beginRead(idToRead)
                        }
                    }
                }, "SonicRoute-projection-authority").apply { isDaemon = true; start() }
            }
        }

        private fun beginRead(displayId: Int) {
            if (finished || readStarted) return
            if (displayId <= 0) { finish(Scope.Unknown); return }
            if (!observed) {
                pendingDisplayId = displayId
                return
            }
            val svc = probe ?: run { finish(Scope.Unknown); return }
            readStarted = true
            main.postDelayed(readTimeout, 4_000L)
            Thread({
                val uid = runCatching { svc.readScope(displayId) }.getOrDefault(SCOPE_UNKNOWN)
                val scope = when {
                    uid == SCOPE_WHOLE -> Scope.WholeDevice
                    uid >= 0 && Process.isApplicationUid(uid) &&
                        UserHandle.getUserHandleForUid(uid) == Process.myUserHandle() -> Scope.SingleApp(uid)
                    else -> Scope.Unknown
                }
                main.post { finish(scope) }
            }, "SonicRoute-projection-result").apply { isDaemon = true; start() }
        }

        override fun onServiceDisconnected(name: ComponentName) { main.post { finish(Scope.Unknown) } }
        override fun onBindingDied(name: ComponentName) { main.post { finish(Scope.Unknown) } }
        override fun onNullBinding(name: ComponentName) { main.post { finish(Scope.Unknown) } }

        fun finish(answer: Scope?) {
            if (finished) return
            finished = true
            grant = null
            probe = null
            pendingDisplayId = null
            main.removeCallbacks(bindTimeout)
            main.removeCallbacks(readTimeout)
            readyLatch.countDown()
            runCatching { projection.unregisterCallback(projectionCallback) }
            if (bound) runCatching { Shizuku.unbindUserService(args, this, true) }
            if (active === this) active = null
            if (answer != null) result(answer)
        }

        override fun close() {
            if (Looper.myLooper() == Looper.getMainLooper()) finish(null) else main.post { finish(null) }
        }
    }
}

private const val SCOPE_UNKNOWN = -2
private const val SCOPE_WHOLE = -1
private const val OWNER = "org.sonicroute.app"
private const val MANAGE = "android.permission.MANAGE_MEDIA_PROJECTION"
private const val PROJECTION_NS = "android.media.projection."

/** Non-daemon, root-authorized Shizuku service. Its only observation is the passed live owner grant. */
class ProjectionScopeProbeService : IProjectionScopeProbe.Stub {
    private val context: Context?
    constructor(context: Context) : super() { this.context = context }
    constructor() : super() { context = null }

    private var observation: ProjectionObservation? = null
    private fun owner(uid: Int): Boolean = runCatching {
        val pm = context?.packageManager ?: return false
        pm.getPackagesForUid(uid)?.singleOrNull() == OWNER && pm.getPackageUid(OWNER, 0) == uid
    }.getOrDefault(false)

    @Synchronized override fun observe(ownGrant: IBinder, ownerLifetime: IBinder): Boolean {
        val uid = Binder.getCallingUid()
        val ctx = context ?: return false
        if (observation != null || Build.VERSION.SDK_INT != 36 || Process.myUid() != 0 || !owner(uid) ||
            ctx.checkPermission(MANAGE, Process.myPid(), Process.myUid()) != PackageManager.PERMISSION_GRANTED) return false
        val calling = Binder.clearCallingIdentity()
        try {
            val observer = ProjectionObservation(uid, ownGrant, ctx)
            observation = observer
            return try {
                ownerLifetime.linkToDeath({ observer.close() }, 0)
                observer.register()
            } catch (_: Exception) { false }.also { if (!it) observer.close() }
        } catch (_: Exception) { return false }
        finally { Binder.restoreCallingIdentity(calling) }
    }

    override fun readScope(virtualDisplayId: Int): Int {
        if (virtualDisplayId <= 0 || !owner(Binder.getCallingUid())) return SCOPE_UNKNOWN
        val observer = synchronized(this) { observation } ?: return SCOPE_UNKNOWN
        val calling = Binder.clearCallingIdentity()
        return try { observer.read(virtualDisplayId) } catch (_: Exception) { SCOPE_UNKNOWN }
        finally { observer.close(); Binder.restoreCallingIdentity(calling) }
    }

    override fun destroy() {
        val uid = Binder.getCallingUid()
        if (uid == 0 || uid == 2000 || owner(uid)) {
            synchronized(this) { observation }?.close()
            exitProcess(0)
        }
    }
}

private class ProjectionObservation(private val ownerUid: Int, token: IBinder, private val context: Context) : AutoCloseable {
    private val managerType = Class.forName(PROJECTION_NS + "IMediaProjectionManager")
    private val projectionType = Class.forName(PROJECTION_NS + "IMediaProjection")
    private val watcherType = Class.forName(PROJECTION_NS + "IMediaProjectionWatcherCallback")
    private val infoType = Class.forName(PROJECTION_NS + "MediaProjectionInfo")
    private val recordingType = Class.forName("android.view.ContentRecordingSession")
    private val managerBinder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
        .invoke(null, Context.MEDIA_PROJECTION_SERVICE) as IBinder
    private fun interfaceFor(type: Class<*>, binder: IBinder): Any =
        Class.forName(type.name + "\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
    private val manager = interfaceFor(managerType, managerBinder)
    private val projection = interfaceFor(projectionType, token)
    private val recordingCode = Class.forName(watcherType.name + "\$Stub").getDeclaredField("TRANSACTION_onRecordingSessionSet")
        .apply { isAccessible = true }.getInt(null)
    private val records = HashMap<Int, Int>()
    private val lock = Object()
    private var closed = false
    private var registered = false
    private val readInfo = infoType.getField("CREATOR").get(null) as Parcelable.Creator<*>
    private val readRecording = recordingType.getField("CREATOR").get(null) as Parcelable.Creator<*>
    private val current = managerType.getMethod("isCurrentProjection", projectionType)
    private val active = managerType.getMethod("getActiveProjectionInfo")
    private val launchCookie = projectionType.getMethod("getLaunchCookie")
    private val recordDisplay = recordingType.getField("RECORD_CONTENT_DISPLAY").getInt(null)
    private val recordTask = recordingType.getField("RECORD_CONTENT_TASK").getInt(null)
    private val fullUid = recordingType.getField("TARGET_UID_FULL_SCREEN").getInt(null)
    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) { reply?.writeString(watcherType.name); return true }
            if (Binder.getCallingUid() != Process.SYSTEM_UID || code != recordingCode) return true
            runCatching {
                data.enforceInterface(watcherType.name)
                val info = data.readTypedObject(readInfo) ?: return true
                if (!matchesOwner(info) || !isCurrent()) return true
                val record = data.readTypedObject(readRecording) ?: return true
                val display = recordingType.getMethod("getVirtualDisplayId").invoke(record) as Int
                val kind = recordingType.getMethod("getContentToRecord").invoke(record) as Int
                val uid = recordingType.getMethod("getTargetUid").invoke(record) as Int
                val cookie = launchCookie.invoke(projection)
                val scoped = when {
                    kind == recordDisplay && uid == fullUid && cookie == null -> SCOPE_WHOLE
                    kind == recordTask && cookie != null && uid >= 0 && Process.isApplicationUid(uid) &&
                        UserHandle.getUserHandleForUid(uid) == UserHandle.getUserHandleForUid(ownerUid) &&
                        context.packageManager.getPackagesForUid(uid)?.size == 1 -> uid
                    else -> SCOPE_UNKNOWN
                }
                synchronized(lock) {
                    if (!closed && display > 0 && records.size < 2) { records[display] = scoped; lock.notifyAll() }
                }
            }
            return true
        }
    }
    private val watcher = Proxy.newProxyInstance(watcherType.classLoader, arrayOf(watcherType)) { stub, method, args ->
        when (method.name) {
            "asBinder" -> callback
            "equals" -> stub === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(stub)
            else -> null
        }
    }

    private fun matchesOwner(info: Any): Boolean = infoType.getMethod("getPackageName").invoke(info) == OWNER &&
        infoType.getMethod("getUserHandle").invoke(info) == UserHandle.getUserHandleForUid(ownerUid)
    private fun isCurrent() = current.invoke(manager, projection) == true

    fun register(): Boolean = synchronized(lock) {
        if (closed || !isCurrent() || active.invoke(manager)?.let(::matchesOwner) != true) return false
        registered = true
        managerType.getMethod("addCallback", watcherType).invoke(manager, watcher)
        true
    }

    fun read(display: Int): Int {
        val deadline = SystemClock.elapsedRealtime() + 2_500
        val found = synchronized(lock) {
            while (!closed && display !in records) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) return SCOPE_UNKNOWN
                lock.wait(remaining)
            }
            if (closed) return SCOPE_UNKNOWN
            records[display] ?: return SCOPE_UNKNOWN
        }
        return if (isCurrent() && active.invoke(manager)?.let(::matchesOwner) == true) found else SCOPE_UNKNOWN
    }

    override fun close() {
        val remove = synchronized(lock) {
            if (closed) return
            closed = true
            records.clear()
            lock.notifyAll()
            registered
        }
        if (remove) runCatching { managerType.getMethod("removeCallback", watcherType).invoke(manager, watcher) }
    }
}
