package io.hydralink.flutter

import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.hydralink.sdk.HydraLinkUndergroundSDK
import io.hydralink.sdk.TrafficClass
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class HydraLinkFlutterPlugin : FlutterPlugin, MethodChannel.MethodCallHandler {
    private lateinit var channel: MethodChannel
    private var sdk: HydraLinkUndergroundSDK? = null
    private val scope = CoroutineScope(Dispatchers.Main)
    private var appContext: android.content.Context? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel = MethodChannel(binding.binaryMessenger, "io.hydralink.sdk")
        channel.setMethodCallHandler(this)
        appContext = binding.applicationContext
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
        sdk = null
        appContext = null
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "init" -> {
                val apiKey = call.argument<String>("apiKey")
                val hmacSecret = call.argument<String>("hmacSecret")
                val relayUrl = call.argument<String>("relayUrl")
                if (apiKey.isNullOrBlank() || hmacSecret.isNullOrBlank() || relayUrl.isNullOrBlank()) {
                    result.error("invalid_config", "API key, HMAC secret, and relay URL are required.", null)
                    return
                }
                val context = appContext
                if (context == null) {
                    result.error("plugin_detached", "The Flutter plugin is not attached.", null)
                    return
                }
                sdk = HydraLinkUndergroundSDK(context, apiKey, hmacSecret, relayUrl).also {
                    it.startEngine()
                }
                result.success(null)
            }
            "sendProtectedPayload" -> {
                val instance = sdk
                if (instance == null) {
                    result.error("not_initialized", "Call init before sending a payload.", null)
                    return
                }
                val sector = call.argument<String>("sector")
                val payload = call.argument<String>("payload")
                val amount = call.argument<Number>("txValueAmount")?.toDouble()
                val fallbackDirectUrl = call.argument<String>("fallbackDirectUrl")
                if (sector == null || payload == null || amount == null || fallbackDirectUrl.isNullOrBlank()) {
                    result.error("invalid_payload", "Sector, payload, transaction value, and fallback URL are required.", null)
                    return
                }
                val requestedTrafficClass =
                    call.argument<String>("trafficClass") ?: TrafficClass.CRITICAL_TRANSACTION.name
                val trafficClass = TrafficClass.values().firstOrNull { it.name == requestedTrafficClass }
                if (trafficClass == null) {
                    result.error("invalid_traffic_class", "Unsupported traffic class: $requestedTrafficClass", null)
                    return
                }
                instance.sendProtectedPayload(
                    sector,
                    payload,
                    amount,
                    fallbackDirectUrl,
                    trafficClass
                )
                result.success(null)
            }
            "checkUrlSafety" -> {
                val instance = sdk
                val url = call.argument<String>("targetUrl")
                if (instance == null || url == null) {
                    result.error("not_initialized", "Initialize the SDK and provide a URL first.", null)
                    return
                }
                scope.launch {
                    result.success(instance.checkUrlSafety(url))
                }
            }
            else -> result.notImplemented()
        }
    }
}
