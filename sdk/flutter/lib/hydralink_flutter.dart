import 'package:flutter/services.dart';

/// Flutter facade for the native HydraLink Underground SDK.
class HydraLinkFlutter {
  static const MethodChannel _channel = MethodChannel('io.hydralink.sdk');

  /// Initializes the native SDK with its API credentials and relay endpoint.
  static Future<void> init({
    required String apiKey,
    required String hmacSecret,
    required String relayUrl,
  }) {
    return _channel.invokeMethod<void>('init', {
      'apiKey': apiKey,
      'hmacSecret': hmacSecret,
      'relayUrl': relayUrl,
    });
  }

  /// Sends a protected transaction through the native SDK.
  static Future<void> sendProtectedPayload({
    required String sector,
    required String payload,
    required double txValueAmount,
    required String fallbackDirectUrl,
    String trafficClass = 'CRITICAL_TRANSACTION',
  }) {
    return _channel.invokeMethod<void>('sendProtectedPayload', {
      'sector': sector,
      'payload': payload,
      'txValueAmount': txValueAmount,
      'fallbackDirectUrl': fallbackDirectUrl,
      'trafficClass': trafficClass,
    });
  }

  /// Returns whether the native SDK considers [targetUrl] safe.
  static Future<bool> checkUrlSafety(String targetUrl) async {
    final safe = await _channel.invokeMethod<bool>(
      'checkUrlSafety',
      {'targetUrl': targetUrl},
    );
    if (safe == null) {
      throw PlatformException(
        code: 'empty_safety_result',
        message: 'The native HydraLink SDK returned no URL safety result.',
      );
    }
    return safe;
  }
}
