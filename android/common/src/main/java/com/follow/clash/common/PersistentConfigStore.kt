package com.follow.clash.common

import android.content.Context
import java.io.File

/**
 * Persists root-persistent proxy settings in SharedPreferences so both `:app` and `:service`
 * (including boot restore and VpnService) can read them without starting Flutter.
 */
object PersistentConfigStore {
    const val CONTROLLER_ADDR = "127.0.0.1:19090"

    private const val PREFS_NAME = "flclash_persistent_proxy"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PACKAGES = "packages"
    private const val KEY_BLOCK_QUIC = "block_quic"
    private const val KEY_BLOCK_IPV6 = "block_ipv6"
    private const val KEY_SECRET = "controller_secret"

    private fun prefs(context: Context = GlobalState.application) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs().getBoolean(KEY_ENABLED, false)
        set(value) {
            prefs().edit().putBoolean(KEY_ENABLED, value).apply()
        }

    var packages: Set<String>
        get() = prefs().getStringSet(KEY_PACKAGES, emptySet())?.toSet() ?: emptySet()
        set(value) {
            prefs().edit().putStringSet(KEY_PACKAGES, value.toSet()).apply()
        }

    var blockQuic: Boolean
        get() = prefs().getBoolean(KEY_BLOCK_QUIC, false)
        set(value) {
            prefs().edit().putBoolean(KEY_BLOCK_QUIC, value).apply()
        }

    var blockIpv6: Boolean
        get() = prefs().getBoolean(KEY_BLOCK_IPV6, true)
        set(value) {
            prefs().edit().putBoolean(KEY_BLOCK_IPV6, value).apply()
        }

    var secret: String
        get() = prefs().getString(KEY_SECRET, "") ?: ""
        set(value) {
            prefs().edit().putString(KEY_SECRET, value).apply()
        }

    fun tunSocketPath(context: Context = GlobalState.application): String =
        File(context.filesDir, "persistent/concord_tun.sock").absolutePath

    fun pidFilePath(context: Context = GlobalState.application): String =
        File(context.filesDir, "persistent/concord.pid").absolutePath

    fun homeDirPath(context: Context = GlobalState.application): String =
        context.filesDir.absolutePath

    fun configFilePath(context: Context = GlobalState.application): String =
        File(context.filesDir, "persistent/persistent_config.yaml").absolutePath

    fun logFilePath(context: Context = GlobalState.application): String =
        File(context.filesDir, "persistent/concord.log").absolutePath

    fun isPersistentTunSocketReady(context: Context = GlobalState.application): Boolean =
        enabled && File(tunSocketPath(context)).exists()
}
