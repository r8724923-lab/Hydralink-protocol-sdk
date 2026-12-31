import Flutter
import UIKit

public class HydraLinkFlutterPlugin: NSObject, FlutterPlugin {
    private var sdk: HydraLinkUndergroundSDK?

    public static func register(with registrar: FlutterPluginRegistrar) {
        let channel = FlutterMethodChannel(name: "io.hydralink.sdk", binaryMessenger: registrar.messenger())
        let instance = HydraLinkFlutterPlugin()
        registrar.addMethodCallDelegate(instance, channel: channel)
    }

    public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
        let arguments = call.arguments as? [String: Any] ?? [:]
        switch call.method {
        case "init":
            guard let apiKey = arguments["apiKey"] as? String,
                  let hmacSecret = arguments["hmacSecret"] as? String,
                  let relayUrl = arguments["relayUrl"] as? String,
                  !apiKey.isEmpty, !hmacSecret.isEmpty, !relayUrl.isEmpty else {
                result(FlutterError(code: "invalid_config", message: "API key, HMAC secret, and relay URL are required.", details: nil))
                return
            }
            sdk = HydraLinkUndergroundSDK(apiKey: apiKey, hmacSecret: hmacSecret, relayUrl: relayUrl)
            result(nil)
        case "sendProtectedPayload":
            guard let sdk = sdk else {
                result(FlutterError(code: "not_initialized", message: "Call init before sending a payload.", details: nil))
                return
            }
            guard let sector = arguments["sector"] as? String,
                  let payload = arguments["payload"] as? String,
                  let amount = arguments["txValueAmount"] as? Double else {
                result(FlutterError(code: "invalid_payload", message: "Sector, payload, and transaction value are required.", details: nil))
                return
            }
            let requestedTrafficClass = arguments["trafficClass"] as? String ?? TrafficClass.criticalTransaction.rawValue
            guard let trafficClass = TrafficClass(rawValue: requestedTrafficClass) else {
                result(FlutterError(code: "invalid_traffic_class", message: "Unsupported traffic class: \(requestedTrafficClass)", details: nil))
                return
            }
            sdk.sendProtectedPayload(
                sector: sector,
                payload: payload,
                txValueAmount: amount,
                trafficClass: trafficClass
            ) { response in
                switch response {
                case .success:
                    result(nil)
                case .failure(let error):
                    result(FlutterError(code: "transaction_failed", message: error.localizedDescription, details: nil))
                }
            }
        case "checkUrlSafety":
            guard let sdk = sdk,
                  let targetUrl = arguments["targetUrl"] as? String else {
                result(FlutterError(code: "not_initialized", message: "Initialize the SDK and provide a URL first.", details: nil))
                return
            }
            sdk.checkUrlSafety(targetUrl: targetUrl) { result($0) }
        default:
            result(FlutterMethodNotImplemented)
        }
    }
}
