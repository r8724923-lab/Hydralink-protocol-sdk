import Foundation
import CryptoKit
#if canImport(UIKit)
import UIKit
#endif

public enum TrafficClass: String {
    case realtimeVoiceVideo = "REALTIME_VOICE_VIDEO"
    case criticalTransaction = "CRITICAL_TRANSACTION"
    case bulkStreamDownload = "BULK_STREAM_DOWNLOAD"
    case backgroundSync = "BACKGROUND_SYNC"
}

public final class HydraLinkUndergroundSDK {
    private let apiKey: String
    private let hmacSecret: String
    private let relayUrl: String
    private let appPackageId: String
    private let deviceFingerprint: String
    private let session: URLSession

    public init(apiKey: String, hmacSecret: String, relayUrl: String) {
        self.apiKey = apiKey
        self.hmacSecret = hmacSecret
        self.relayUrl = relayUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        self.appPackageId = Bundle.main.bundleIdentifier ?? "io.hydralink.ios.client"

        #if canImport(UIKit)
        let deviceId = UIDevice.current.identifierForVendor?.uuidString ?? UUID().uuidString
        #else
        let deviceId = UUID().uuidString
        #endif
        let rawId = "\(deviceId):\(self.appPackageId)"
        let digest = SHA256.hash(data: Data(rawId.utf8))
        self.deviceFingerprint = String(digest.map { String(format: "%02x", $0) }.joined().prefix(24))

        let config = URLSessionConfiguration.default
        config.timeoutIntervalForRequest = 2.5
        config.waitsForConnectivity = true
        self.session = URLSession(configuration: config)
    }

    public func sendProtectedPayload(
        sector: String,
        payload: String,
        txValueAmount: Double,
        trafficClass: TrafficClass = .criticalTransaction,
        completion: @escaping (Result<String, Error>) -> Void
    ) {
        guard let url = URL(string: "\(relayUrl)/v1/bond/ingest") else {
            completion(.failure(NSError(
                domain: "HydraLinkUndergroundSDK",
                code: 1,
                userInfo: [NSLocalizedDescriptionKey: "The relay URL is invalid."]
            )))
            return
        }
        let txUuid = "HL-\(UUID().uuidString)"
        let idempotencyKey = "IDEMP-\(txUuid)"
        let rawBytes = Data(payload.utf8)
        let chunkSize = 1150
        let chunks = stride(from: 0, to: rawBytes.count, by: chunkSize).map {
            rawBytes.subdata(in: $0..<min($0 + chunkSize, rawBytes.count))
        }

        let group = DispatchGroup()
        var lastError: Error?

        for (idx, shard) in chunks.enumerated() {
            group.enter()
            let ts = String(Int64(Date().timeIntervalSince1970 * 1000))
            let nonce = UUID().uuidString
            let shardHash = SHA256.hash(data: shard).map { String(format: "%02x", $0) }.joined()

            let bodyDict: [String: Any] = [
                "tx_uuid": txUuid,
                "idempotency_key": idempotencyKey,
                "sector": sector,
                "traffic_class": trafficClass.rawValue,
                "chunk_index": idx + 1,
                "total_chunks": chunks.count,
                "chunk_byte_length": shard.count,
                "chunk_sha256": shardHash,
                "chunk_data_b64": shard.base64EncodedString(),
                "tx_value_ngn": txValueAmount,
                "iface_used": "IOS_MULTIPATH_QUIC",
                "carrier_type": "IOS_CELLULAR_WIFI"
            ]

            guard let bodyData = try? JSONSerialization.data(withJSONObject: bodyDict) else {
                group.leave()
                continue
            }

            var req = URLRequest(url: url)
            req.httpMethod = "POST"
            req.httpBody = bodyData
            req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
            req.setValue(idempotencyKey, forHTTPHeaderField: "Idempotency-Key")
            req.setValue(apiKey, forHTTPHeaderField: "x-hydralink-key")
            req.setValue(appPackageId, forHTTPHeaderField: "x-hl-app-id")
            req.setValue(deviceFingerprint, forHTTPHeaderField: "x-hl-device-fp")
            req.setValue(ts, forHTTPHeaderField: "x-hl-timestamp")
            req.setValue(nonce, forHTTPHeaderField: "x-hl-nonce")
            req.setValue(signRawBody(ts: ts, nonce: nonce, body: bodyData), forHTTPHeaderField: "x-hl-hmac")

            session.dataTask(with: req) { _, _, err in
                if let err = err { lastError = err }
                group.leave()
            }.resume()
        }

        group.notify(queue: .main) {
            if let err = lastError { completion(.failure(err)) }
            else { completion(.success(txUuid)) }
        }
    }

    public func checkUrlSafety(targetUrl: String, completion: @escaping (Bool) -> Void) {
        guard let url = URL(string: "\(relayUrl)/api/sentinel/check-link"),
              let body = try? JSONSerialization.data(withJSONObject: ["url": targetUrl]) else {
            completion(true)
            return
        }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.httpBody = body
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue(apiKey, forHTTPHeaderField: "x-hydralink-key")

        session.dataTask(with: req) { data, _, _ in
            guard let data = data,
                  let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
                completion(true)
                return
            }
            completion((json["safe"] as? Bool) ?? true)
        }.resume()
    }

    private func signRawBody(ts: String, nonce: String, body: Data) -> String {
        let key = SymmetricKey(data: Data(hmacSecret.utf8))
        var hmac = HMAC<SHA256>(key: key)
        hmac.update(data: Data("\(ts):\(nonce):".utf8))
        hmac.update(data: body)
        return Data(hmac.finalize()).map { String(format: "%02x", $0) }.joined()
    }
}
