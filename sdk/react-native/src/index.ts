import { NativeModules, Platform } from "react-native";

export interface HydraLinkConfig {
  apiKey: string;
  hmacSecret: string;
  relayUrl: string;
}

export interface ProtectedPayload {
  sector: string;
  payload: string;
  txValueAmount: number;
  fallbackDirectUrl: string;
  trafficClass?:
    | "REALTIME_VOICE_VIDEO"
    | "CRITICAL_TRANSACTION"
    | "BULK_STREAM_DOWNLOAD"
    | "BACKGROUND_SYNC";
}

interface HydraLinkNativeModule {
  init(config: HydraLinkConfig): Promise<void>;
  sendProtectedPayload(payload: ProtectedPayload): Promise<string>;
  checkUrlSafety(targetUrl: string): Promise<boolean>;
}

const nativeModule = NativeModules.HydraLinkModule as
  | HydraLinkNativeModule
  | undefined;

function getNativeModule(): HydraLinkNativeModule {
  if (!nativeModule) {
    throw new Error(
      `HydraLinkModule is not linked for ${Platform.OS}. Install and configure the native HydraLink SDK.`
    );
  }
  return nativeModule;
}

export const HydraLinkModule = {
  init(config: HydraLinkConfig): Promise<void> {
    return getNativeModule().init(config);
  },

  sendProtectedPayload(payload: ProtectedPayload): Promise<string> {
    return getNativeModule().sendProtectedPayload(payload);
  },

  checkUrlSafety(targetUrl: string): Promise<boolean> {
    return getNativeModule().checkUrlSafety(targetUrl);
  },
};
