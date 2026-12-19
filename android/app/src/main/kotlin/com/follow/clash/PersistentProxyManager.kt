package com.follow.clash

import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import com.follow.clash.common.GlobalState
import com.follow.clash.common.PersistentConfigStore
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

data class PersistentStatus(
    val ok: Boolean,
    val enabled: Boolean,
    val coreAlive: Boolean,
    val controllerOk: Boolean,
    val corePid: Int?,
    val rulesActive: Boolean,
    val activeUids: List<Int>,
    val error: String? = null,
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "ok" to ok,
        "enabled" to enabled,
        "coreAlive" to coreAlive,
        "controllerOk" to controllerOk,
        "corePid" to corePid,
        "rulesActive" to rulesActive,
        "activeUids" to activeUids,
        "error" to error,
    )
}

object PersistentProxyManager {
    private val mutex = Mutex()
    private val gson = Gson()

    private fun nativeBin(context: Context, name: String): File =
        File(context.applicationInfo.nativeLibraryDir, name)

    private fun resolveUids(context: Context, packages: Set<String>): List<Int> {
        val pm = context.packageManager
        return packages.mapNotNull { pkg ->
            runCatching { pm.getPackageUid(pkg, 0) }
                .recoverCatching {
                    @Suppress("DEPRECATION")
                    pm.getApplicationInfo(pkg, 0).uid
                }
                .getOrNull()
        }.distinct().sorted()
    }

    private fun quoteArg(arg: String): String =
        "'" + arg.replace("'", "'\"'\"'") + "'"

    private fun execSu(command: String, timeoutSec: Long = 10): Result<String> = runCatching {
        val process = ProcessBuilder("su", "-c", command)
            .redirectErrorStream(true)
            .start()
        val finished = process.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            error("su command timed out")
        }
        val out = process.inputStream.bufferedReader().readText().trim()
        if (process.exitValue() != 0) {
            error(out.ifEmpty { "su exited with code ${process.exitValue()}" })
        }
        out
    }

    private fun execHelper(context: Context, vararg args: String): Result<com.google.gson.JsonObject> {
        val helper = nativeBin(context, "libroot_helper.so")
        if (!helper.exists()) {
            return Result.failure(IllegalStateException("libroot_helper.so not found in ${helper.parent}"))
        }
        val cmd = (listOf(helper.absolutePath) + args.toList()).joinToString(" ") { quoteArg(it) }
        return execSu(cmd).mapCatching { output ->
            val lastLine = output.lines().lastOrNull { it.trim().startsWith("{") }
                ?: error("Invalid helper output: $output")
            val obj = JsonParser.parseString(lastLine).asJsonObject
            if (obj.get("ok")?.asBoolean != true) {
                error(obj.get("error")?.asString ?: "Helper returned error: $lastLine")
            }
            obj
        }
    }

    private fun writeConfigAtomic(context: Context, yaml: String) {
        val target = File(PersistentConfigStore.configFilePath(context))
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(yaml)
        if (!tmp.renameTo(target)) {
            target.writeText(yaml)
            tmp.delete()
        }
    }

    private fun fixHomeOwnership(context: Context) {
        val uid = Process.myUid()
        val dir = context.filesDir.absolutePath
        execSu(
            "chown $uid:$uid ${quoteArg("$dir/config.yaml")} ${quoteArg("$dir/cache.db")} 2>/dev/null || true",
        )
    }

    suspend fun checkRootAvailable(): Boolean = withContext(Dispatchers.IO) {
        execSu("id").map { it.contains("uid=0") }.getOrDefault(false)
    }

    suspend fun status(context: Context = GlobalState.application): PersistentStatus =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                statusLocked(context)
            }
        }

    private fun statusLocked(context: Context): PersistentStatus {
        val pidFile = PersistentConfigStore.pidFilePath(context)
        val secret = PersistentConfigStore.secret
        val res = execHelper(
            context,
            "status",
            "--pidfile",
            pidFile,
            "--marker",
            "libconcord_daemon.so",
            "--controller",
            PersistentConfigStore.CONTROLLER_ADDR,
            "--secret",
            secret,
        )
        return res.fold(
            onSuccess = { obj ->
                val activeUids = obj.getAsJsonArray("active_uids")
                    ?.mapNotNull { runCatching { it.asInt }.getOrNull() }
                    ?: emptyList()
                PersistentStatus(
                    ok = true,
                    enabled = PersistentConfigStore.enabled,
                    coreAlive = obj.get("core_alive")?.asBoolean == true,
                    controllerOk = obj.get("controller_ok")?.asBoolean == true,
                    corePid = obj.get("core_pid")?.takeUnless { it.isJsonNull }?.asInt,
                    rulesActive = obj.get("rules_active")?.asBoolean == true,
                    activeUids = activeUids,
                )
            },
            onFailure = { err ->
                PersistentStatus(
                    ok = false,
                    enabled = PersistentConfigStore.enabled,
                    coreAlive = false,
                    controllerOk = false,
                    corePid = null,
                    rulesActive = false,
                    activeUids = emptyList(),
                    error = err.message,
                )
            },
        )
    }

    private fun awaitControllerReady(context: Context, timeoutMs: Long = 3000): PersistentStatus {
        val deadline = System.currentTimeMillis() + timeoutMs
        var st = statusLocked(context)
        while (st.coreAlive && !st.controllerOk && System.currentTimeMillis() < deadline) {
            Thread.sleep(150)
            st = statusLocked(context)
        }
        return st
    }

    private fun startCoreLocked(context: Context): Result<com.google.gson.JsonObject> {
        val coreBin = nativeBin(context, "libconcord_daemon.so")
        return execHelper(
            context,
            "start-core",
            "--bin",
            coreBin.absolutePath,
            "--config",
            PersistentConfigStore.configFilePath(context),
            "--home",
            PersistentConfigStore.homeDirPath(context),
            "--pidfile",
            PersistentConfigStore.pidFilePath(context),
            "--log",
            PersistentConfigStore.logFilePath(context),
            "--tun-socket",
            PersistentConfigStore.tunSocketPath(context),
            "--tun-uid",
            Process.myUid().toString(),
        )
    }

    private fun stopCoreLocked(context: Context) {
        execHelper(
            context,
            "stop-core",
            "--pidfile",
            PersistentConfigStore.pidFilePath(context),
            "--marker",
            "libconcord_daemon.so",
        )
    }

    suspend fun enable(
        configYaml: String,
        packages: List<String>,
        blockQuic: Boolean,
        blockIpv6: Boolean,
        secret: String,
        context: Context = GlobalState.application,
    ): PersistentStatus = withContext(Dispatchers.IO) {
        mutex.withLock {
            writeConfigAtomic(context, configYaml)
            PersistentConfigStore.enabled = true
            PersistentConfigStore.packages = packages.toSet()
            PersistentConfigStore.blockQuic = blockQuic
            PersistentConfigStore.blockIpv6 = blockIpv6
            PersistentConfigStore.secret = secret

            val startRes = startCoreLocked(context)
            if (startRes.isFailure) {
                PersistentConfigStore.enabled = false
                return@withLock PersistentStatus(
                    ok = false,
                    enabled = false,
                    coreAlive = false,
                    controllerOk = false,
                    corePid = null,
                    rulesActive = false,
                    activeUids = emptyList(),
                    error = startRes.exceptionOrNull()?.message,
                )
            }

            val applyRes = applyLocked(context, packages.toSet(), blockQuic, blockIpv6)
            fixHomeOwnership(context)
            if (applyRes.isFailure) {
                execHelper(context, "clean")
                PersistentConfigStore.enabled = false
                return@withLock PersistentStatus(
                    ok = false,
                    enabled = false,
                    coreAlive = true,
                    controllerOk = false,
                    corePid = null,
                    rulesActive = false,
                    activeUids = emptyList(),
                    error = applyRes.exceptionOrNull()?.message,
                )
            }
            awaitControllerReady(context)
        }
    }

    suspend fun reloadPackages(
        packages: List<String>,
        blockQuic: Boolean,
        blockIpv6: Boolean,
        context: Context = GlobalState.application,
    ): PersistentStatus = withContext(Dispatchers.IO) {
        mutex.withLock {
            PersistentConfigStore.packages = packages.toSet()
            PersistentConfigStore.blockQuic = blockQuic
            PersistentConfigStore.blockIpv6 = blockIpv6
            if (PersistentConfigStore.enabled) {
                applyLocked(context, packages.toSet(), blockQuic, blockIpv6)
                    .onFailure { GlobalState.log("Persistent reload failed: ${it.message}") }
            }
            statusLocked(context)
        }
    }

    suspend fun disable(context: Context = GlobalState.application): PersistentStatus =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                PersistentConfigStore.enabled = false
                // Always clean iptables first so traffic never blackholes.
                execHelper(context, "clean")
                val vpnRunning = ServiceState.runState.value != RunState.STOPPED
                if (!vpnRunning) {
                    execHelper(
                        context,
                        "stop-core",
                        "--pidfile",
                        PersistentConfigStore.pidFilePath(context),
                        "--marker",
                        "libconcord_daemon.so",
                    )
                    fixHomeOwnership(context)
                }
                statusLocked(context)
            }
        }

    suspend fun forceClean(context: Context = GlobalState.application): PersistentStatus =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                PersistentConfigStore.enabled = false
                execHelper(context, "clean")
                execHelper(
                    context,
                    "stop-core",
                    "--pidfile",
                    PersistentConfigStore.pidFilePath(context),
                    "--marker",
                    "libconcord_daemon.so",
                )
                statusLocked(context)
            }
        }

    suspend fun reconcile(
        configYaml: String?,
        context: Context = GlobalState.application,
    ): PersistentStatus = withContext(Dispatchers.IO) {
        mutex.withLock {
            val st = statusLocked(context)
            if (!st.ok) return@withLock st

            val desiredOn = PersistentConfigStore.enabled
            val desiredPackages = PersistentConfigStore.packages
            val blockQuic = PersistentConfigStore.blockQuic
            val blockIpv6 = PersistentConfigStore.blockIpv6
            val desiredUids = resolveUids(context, desiredPackages)

            when {
                !st.coreAlive && st.rulesActive -> {
                    // Dangerous blackhole state: clean immediately.
                    execHelper(context, "clean")
                    if (desiredOn && configYaml != null) {
                        writeConfigAtomic(context, configYaml)
                        val coreBin = nativeBin(context, "libconcord_daemon.so")
                        if (execHelper(
                                context,
                                "start-core",
                                "--bin",
                                coreBin.absolutePath,
                                "--config",
                                PersistentConfigStore.configFilePath(context),
                                "--home",
                                PersistentConfigStore.homeDirPath(context),
                                "--pidfile",
                                PersistentConfigStore.pidFilePath(context),
                                "--log",
                                PersistentConfigStore.logFilePath(context),
                                "--tun-socket",
                                PersistentConfigStore.tunSocketPath(context),
                                "--tun-uid",
                                Process.myUid().toString(),
                            ).isSuccess
                        ) {
                            applyLocked(context, desiredPackages, blockQuic, blockIpv6)
                        }
                    }
                }

                st.coreAlive && st.rulesActive -> {
                    if (!desiredOn) {
                        execHelper(context, "clean")
                        if (ServiceState.runState.value == RunState.STOPPED) {
                            stopCoreLocked(context)
                        }
                    } else if (!st.controllerOk && configYaml != null) {
                        val cfgFile = File(PersistentConfigStore.configFilePath(context))
                        val hasCurrentAddr = cfgFile.exists() &&
                            runCatching { cfgFile.readText() }.getOrDefault("")
                                .contains(PersistentConfigStore.CONTROLLER_ADDR)
                        if (!hasCurrentAddr) {
                            stopCoreLocked(context)
                            writeConfigAtomic(context, configYaml)
                            if (startCoreLocked(context).isSuccess) {
                                applyLocked(context, desiredPackages, blockQuic, blockIpv6)
                                fixHomeOwnership(context)
                                return@withLock awaitControllerReady(context)
                            }
                        }
                    } else if (st.activeUids.toSet() != desiredUids.toSet()) {
                        applyLocked(context, desiredPackages, blockQuic, blockIpv6)
                    }
                }

                st.coreAlive && !st.rulesActive -> {
                    if (desiredOn) {
                        applyLocked(context, desiredPackages, blockQuic, blockIpv6)
                    }
                }

                !st.coreAlive && !st.rulesActive -> {
                    if (desiredOn && configYaml != null && File(PersistentConfigStore.configFilePath(context)).exists()) {
                        writeConfigAtomic(context, configYaml)
                        if (startCoreLocked(context).isSuccess) {
                            applyLocked(context, desiredPackages, blockQuic, blockIpv6)
                            fixHomeOwnership(context)
                            return@withLock awaitControllerReady(context)
                        }
                    }
                }
            }
            statusLocked(context)
        }
    }

    private fun applyLocked(
        context: Context,
        packages: Set<String>,
        blockQuic: Boolean,
        blockIpv6: Boolean,
    ): Result<com.google.gson.JsonObject> {
        val uids = resolveUids(context, packages)
        val args = buildList {
            add("apply")
            add("--uids")
            add(uids.joinToString(","))
            if (blockQuic) add("--block-quic")
            if (blockIpv6) add("--block-ipv6")
        }
        return execHelper(context, *args.toTypedArray())
    }
}
