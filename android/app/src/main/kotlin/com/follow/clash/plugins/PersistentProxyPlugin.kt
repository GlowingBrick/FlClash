package com.follow.clash.plugins

import com.follow.clash.PersistentProxyManager
import com.follow.clash.common.Components
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class PersistentProxyPlugin : FlutterPlugin, MethodChannel.MethodCallHandler {
    private lateinit var channel: MethodChannel
    private lateinit var scope: CoroutineScope

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        channel = MethodChannel(binding.binaryMessenger, "${Components.PACKAGE_NAME}/persistent")
        channel.setMethodCallHandler(this)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
        scope.cancel()
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "checkRoot" -> scope.launch {
                result.success(PersistentProxyManager.checkRootAvailable())
            }

            "status" -> scope.launch {
                result.success(PersistentProxyManager.status().toMap())
            }

            "enable" -> {
                val configYaml = call.argument<String>("configYaml").orEmpty()
                val packages = call.argument<List<String>>("packages").orEmpty()
                val blockQuic = call.argument<Boolean>("blockQuic") ?: false
                val blockIpv6 = call.argument<Boolean>("blockIpv6") ?: true
                val secret = call.argument<String>("secret").orEmpty()
                scope.launch {
                    result.success(
                        PersistentProxyManager.enable(
                            configYaml = configYaml,
                            packages = packages,
                            blockQuic = blockQuic,
                            blockIpv6 = blockIpv6,
                            secret = secret,
                        ).toMap(),
                    )
                }
            }

            "reloadPackages" -> {
                val packages = call.argument<List<String>>("packages").orEmpty()
                val blockQuic = call.argument<Boolean>("blockQuic") ?: false
                val blockIpv6 = call.argument<Boolean>("blockIpv6") ?: true
                scope.launch {
                    result.success(
                        PersistentProxyManager.reloadPackages(
                            packages = packages,
                            blockQuic = blockQuic,
                            blockIpv6 = blockIpv6,
                        ).toMap(),
                    )
                }
            }

            "disable" -> scope.launch {
                result.success(PersistentProxyManager.disable().toMap())
            }

            "forceClean" -> scope.launch {
                result.success(PersistentProxyManager.forceClean().toMap())
            }

            "reconcile" -> {
                val configYaml = call.argument<String>("configYaml")
                scope.launch {
                    result.success(PersistentProxyManager.reconcile(configYaml).toMap())
                }
            }

            else -> result.notImplemented()
        }
    }
}
