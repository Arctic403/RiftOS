package com.riftos.app

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors

/** Shell-process only. Android owns committed bytes and sends authoritative status.
 * Never auto-replay a commit, silently approve a package, or abandon another installer.
 */
internal object RiftApkInstallSessions {
    private const val TAG = "RiftApkSession"
    private const val PREFS = "rift_apk_sessions_v2"
    private const val ACTION = "com.riftos.app.APK_SESSION_RESULT"
    private const val LIMIT = 256L * 1024 * 1024
    private val worker = Executors.newSingleThreadExecutor()
    private var activityRef = WeakReference<Activity>(null)
    private var confirmation: Intent? = null
    private var confirmationId = ""
    private var preparing = false

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    @Synchronized private fun read(c: Context): JSONObject =
        JSONObject(prefs(c).getString("receipt", "{}") ?: "{}")
    @Synchronized private fun save(c: Context, r: JSONObject): JSONObject {
        r.put("schema", "riftos.apk-install-receipt/2")
            .put("updatedAt", System.currentTimeMillis())
        check(prefs(c).edit().putString("receipt", r.toString()).commit()) {
            "Cannot persist APK session receipt"
        }
        Log.i(TAG, "request=" + r.optString("requestId") + " session=" +
            r.optInt("sessionId", -1) + " state=" + r.optString("state"))
        return r
    }
    private fun terminal(r: JSONObject) = r.optString("state") in
        setOf("success", "failed", "cancelled", "unknown")
    @Synchronized fun busy(c: Context): Boolean {
        val r = read(c)
        return preparing || (r.has("requestId") && !terminal(r))
    }
    // Hosted 0.2.8 rollback: only retire a session created by our own
    // experimental Hosted flow, on an explicit, validated legacy install.
    // Do not mark an interrupted install successful or touch other installers.
    @Synchronized fun prepareLegacyInstall(c: Context) {
        check(!preparing) { "Previous APK staging is still running" }
        val r = read(c)
        if (!r.has("requestId") || terminal(r)) return
        check(r.optString("owner") == "riftbuild-hosted") {
            "Another managed installer owns the pending session"
        }
        val sid = r.optInt("sessionId", -1)
        val installer = c.packageManager.packageInstaller
        if (sid >= 0 && installer.getSessionInfo(sid) != null) {
            check(installer.mySessions.any { it.sessionId == sid }) {
                "Previous session ownership could not be verified"
            }
            val abandoned = runCatching { installer.abandonSession(sid) }
            check(abandoned.isSuccess || installer.getSessionInfo(sid) == null) {
                "Previous experimental installation is still active; retry after Android finishes"
            }
            check(installer.getSessionInfo(sid) == null) {
                "Previous experimental installation is settling; retry installation"
            }
        }
        confirmation = null
        confirmationId = ""
        save(c, r.put("state", "unknown")
            .put("message", "Experimental installer retired; final result not asserted"))
        cancelCallback(c, r)
    }

    private fun focused(a: Activity) = !a.isFinishing && !a.isDestroyed && a.hasWindowFocus()
    private fun current(c: Context, id: String): JSONObject? =
        read(c).takeIf { it.optString("requestId") == id && !terminal(it) }

    @Synchronized fun request(a: Activity, owner: String, operation: String, text: String): JSONObject {
        check(Looper.myLooper() == Looper.getMainLooper())
        require(owner.matches(Regex("^[A-Za-z0-9][A-Za-z0-9._-]{1,63}$")))
        val req = JSONObject(text)
        val id = req.getString("requestId")
        require(id.matches(Regex("^[A-Za-z0-9_-]{1,100}$")))
        activityRef = WeakReference(a)
        val c = a.applicationContext
        val r = read(c)
        if (operation == "openVerified") {
            require(focused(a)) { "Installer requires focused Shell" }
            if (r.optString("requestId") == id && r.optString("owner") == owner) {
                require(r.optString("path") == RiftVolumePaths.normalizeDisplay(req.getString("path")) &&
                    r.optString("sha256") == req.getString("sha256") && r.optLong("bytes") == req.getLong("bytes"))
                return publicReceipt(r)
            }
            require(!busy(c)) { "Another Android install session is active" }
            require(!c.getSharedPreferences("rift_apk_install_lifecycle_v1", Context.MODE_PRIVATE)
                .getBoolean("pending", false)) { "Legacy installer is still pending" }
            require(c.packageManager.canRequestPackageInstalls()) { "Allow RiftOS to install unknown apps first" }
            val path = RiftVolumePaths.normalizeDisplay(req.getString("path"))
            val hash = req.getString("sha256")
            val size = req.getLong("bytes")
            require(path.startsWith("/D:/Builds/") && path.endsWith(".apk", true))
            require(hash.matches(Regex("^[0-9a-f]{64}$")) && size in 1L..LIMIT)
            val initial = JSONObject().put("owner", owner).put("requestId", id)
                .put("path", path).put("sha256", hash).put("bytes", size)
                .put("sessionId", -1).put("nonce", UUID.randomUUID().toString())
                .put("state", "staging").put("startedAt", System.currentTimeMillis())
            save(c, initial)
            preparing = true
            worker.execute { stage(c, id, path, hash, size) }
            return publicReceipt(initial)
        }
        require(r.optString("owner") == owner && r.optString("requestId") == id) {
            "No matching install receipt"
        }
        when (operation) {
            "status" -> reconcile(c, r)
            "confirm" -> {
                require(focused(a)) { "Return to focused RiftOS to confirm" }
                require(r.optString("state") == "awaiting-confirmation" &&
                    confirmationId == id && confirmation != null) { "Confirmation unavailable; check status or cancel session" }
                launchConfirmation(a, c, id)
            }
            "cancel" -> {
                require(focused(a)) { "Return to focused RiftOS to cancel" }
                require(!preparing) { "APK staging is still running" }
                if (!terminal(r)) {
                    require(r.optString("state") != "installing") {
                        "Use Android's installer to cancel an in-progress installation"
                    }
                    val sid = r.optInt("sessionId", -1)
                    if (sid >= 0) {
                        c.packageManager.packageInstaller.abandonSession(sid)
                        save(c, r.put("state", "cancel-requested").put("message", "Abandon requested; awaiting Android result"))
                    } else {
                        save(c, r.put("state", "cancelled").put("message", "No Android session was created"))
                    }
                    confirmation = null
                    confirmationId = ""
                }
            }
            else -> error("Unknown APK session operation")
        }
        return publicReceipt(read(c))
    }

    private fun publicReceipt(r: JSONObject): JSONObject =
        JSONObject(r.toString()).apply { remove("nonce") }

    private fun stage(c: Context, id: String, path: String, expected: String, size: Long) {
        val installer = c.packageManager.packageInstaller
        var sid = -1
        var snapshot: File? = null
        try {
            val root = File(c.filesDir, "riftfs").canonicalFile
            val builds = File(root, "documents/builds").canonicalFile
            val source = File(root, RiftVolumePaths.resolveRelative(path)).canonicalFile
            require(source.path.startsWith(builds.path + File.separator) &&
                source.isFile && source.length() == size) { "Verified source changed or escaped builds" }
            val privateDir = File(c.filesDir, "rift-install-snapshots").apply { mkdirs() }
            require(privateDir.isDirectory)
            // Single Shell worker and durable busy guard: only stale private snapshots
            // from an earlier, settled or interrupted attempt can be present here.
            privateDir.listFiles()?.filter { it.isFile && it.name.matches(Regex("^apk-[0-9]+\\.apk$")) }
                ?.forEach { it.delete() }
            val file = File.createTempFile("apk-", ".apk", privateDir)
            snapshot = file
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            source.inputStream().buffered().use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        require(total <= size) { "APK grew during snapshot" }
                        digest.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                    output.fd.sync()
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            require(total == size && actual == expected) { "Verified APK SHA-256 mismatch" }
            @Suppress("DEPRECATION")
            val info = requireNotNull(c.packageManager.getPackageArchiveInfo(file.path, 0)) {
                "Invalid APK archive"
            }
            require(info.packageName != c.packageName) { "RiftOS host replacement is not supported" }
            @Suppress("DEPRECATION")
            val version = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(info.packageName)
            params.setSize(size)
            if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            sid = installer.createSession(params)
            val receipt = synchronized(this) {
                val r = requireNotNull(current(c, id))
                save(c, r.put("sessionId", sid).put("package", info.packageName).put("version", version))
            }
            installer.openSession(sid).use { session ->
                session.openWrite("base.apk", 0L, size).use { output ->
                    file.inputStream().buffered().use { input -> input.copyTo(output, 128 * 1024) }
                    session.fsync(output)
                }
                val callback = callback(c, receipt, PendingIntent.FLAG_UPDATE_CURRENT)
                    ?: error("Could not create installer callback")
                synchronized(this) {
                    save(c, requireNotNull(current(c, id)).put("state", "committing"))
                }
                session.commit(callback.intentSender)
            }
        } catch (failure: Throwable) {
            val abandoned = sid < 0 || runCatching { installer.abandonSession(sid); true }.getOrDefault(false)
            synchronized(this) {
                current(c, id)?.let {
                    save(c, it.put("state", if (abandoned) "failed" else "cancel-requested").put("message",
                        (failure.message ?: failure.javaClass.simpleName).take(512)))
                    if (abandoned) cancelCallback(c, it)
                }
            }
        } finally {
            snapshot?.delete()
            synchronized(this) { preparing = false }
        }
    }

    private fun callback(c: Context, r: JSONObject, flags: Int): PendingIntent? {
        val intent = Intent(c, RiftApkSessionReceiver::class.java).setAction(ACTION)
            .setData(android.net.Uri.parse("riftos-install:" + r.getString("nonce")))
            .putExtra("riftRequest", r.getString("requestId"))
        return PendingIntent.getBroadcast(c, r.optInt("sessionId", -1), intent,
            flags or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0))
    }
    private fun cancelCallback(c: Context, r: JSONObject) {
        runCatching { callback(c, r, PendingIntent.FLAG_NO_CREATE)?.cancel() }
    }

    @Synchronized fun receive(c: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val id = intent.getStringExtra("riftRequest") ?: return
        val r = current(c, id) ?: return
        if (intent.dataString != "riftos-install:" + r.optString("nonce") ||
            intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != r.optInt("sessionId", -2) ||
            !intent.hasExtra(PackageInstaller.EXTRA_STATUS)) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val next = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            if (next == null) {
                save(c, r.put("state", "awaiting-confirmation").put("message", "Android confirmation intent unavailable"))
                return
            }
            confirmation = next
            confirmationId = id
            save(c, r.put("state", "awaiting-confirmation"))
            val a = activityRef.get()
            if (a != null && focused(a)) launchConfirmation(a, c, id)
        } else {
            confirmation = null
            confirmationId = ""
            val state = when (status) {
                PackageInstaller.STATUS_SUCCESS -> "success"
                PackageInstaller.STATUS_FAILURE_ABORTED -> "cancelled"
                else -> "failed"
            }
            save(c, r.put("state", state).put("androidStatus", status).put("message",
                intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty().take(512)))
            cancelCallback(c, r)
            activityRef.get()?.let { a ->
                if (!a.isDestroyed) android.widget.Toast.makeText(a,
                    "APK installation: " + state, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun launchConfirmation(a: Activity, c: Context, id: String) {
        val next = confirmation ?: return
        val r = current(c, id) ?: return
        try {
            a.startActivity(next)
            confirmation = null
            confirmationId = ""
            save(c, r.put("state", "installing"))
        } catch (failure: Exception) {
            save(c, r.put("state", "awaiting-confirmation").put("message",
                (failure.message ?: "Confirmation launch failed").take(512)))
        }
    }

    // Only reconcile orphaned sessions when explicitly queried. Focus changes
    // alone are never proof of completion. Do not report a lost callback as success.
    private fun reconcile(c: Context, r: JSONObject) {
        if (terminal(r) || preparing) return
        val sid = r.optInt("sessionId", -1)
        val installer = c.packageManager.packageInstaller
        val info = if (sid >= 0) installer.getSessionInfo(sid) else null
        if (info == null && System.currentTimeMillis() - r.optLong("updatedAt") > 5000L) {
            save(c, r.put("state", "unknown").put("message", "Session absent; final Android callback unavailable"))
            cancelCallback(c, r)
        }
    }
}

/** Explicit, non-exported PendingIntent target in the same Shell process. */
class RiftApkSessionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        RiftApkInstallSessions.receive(context.applicationContext, intent)
    }
}
