export type TrafficClass =
  | "REALTIME_VOICE_VIDEO"
  | "CRITICAL_TRANSACTION"
  | "BULK_STREAM_DOWNLOAD"
  | "BACKGROUND_SYNC";

export interface HydraLinkConfig {
  apiKey: string;
  hmacSecret: string;
  relayUrl: string;
  appPackageId?: string;
}

export class HydraLinkSessionClient {
  private readonly relayUrl: string;
  private sessionToken: string | undefined;

  constructor(relayUrl: string) {
    const parsed = new URL(relayUrl);
    if (parsed.protocol !== "https:" &&
      !(parsed.protocol === "http:" && ["localhost", "127.0.0.1"].includes(parsed.hostname))) {
      throw new Error("Server URL must use HTTPS.");
    }
    this.relayUrl = parsed.toString().replace(/\/+$/, "");
  }

  public async login(organizationKey: string, passcode: string, trustDevice: boolean): Promise<void> {
    const response = await fetch(`${this.relayUrl}/api/portal/login`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        organization_key: organizationKey,
        passcode,
        trust_device: trustDevice
      })
    });
    if (!response.ok) throw new Error(`Sign-in failed with status ${response.status}`);
    const result: unknown = await response.json();
    if (!result || typeof result !== "object" || !("session_token" in result) ||
      typeof result.session_token !== "string" || !result.session_token) {
      throw new Error("Sign-in response did not contain a session token.");
    }
    this.sessionToken = result.session_token;
  }

  public async sendHeartbeat(activeTransportCount: number): Promise<void> {
    if (!this.sessionToken) throw new Error("No active session.");
    const response = await fetch(`${this.relayUrl}/v1/bond/heartbeat`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${this.sessionToken}`
      },
      body: JSON.stringify({
        session_token: this.sessionToken,
        active_transport_count: activeTransportCount
      })
    });
    if (!response.ok) throw new Error(`Heartbeat failed with status ${response.status}`);
  }

  public async signOutOtherDevices(): Promise<void> {
    if (!this.sessionToken) throw new Error("No active session.");
    const response = await fetch(`${this.relayUrl}/api/portal/logout-others`, {
      method: "POST",
      headers: { Authorization: `Bearer ${this.sessionToken}` }
    });
    if (!response.ok) throw new Error(`Sign-out request failed with status ${response.status}`);
  }

  public signOut(): void {
    this.sessionToken = undefined;
  }
}

export class HydraLinkUndergroundSDK {
  private readonly apiKey: string;
  private readonly hmacSecret: string;
  private readonly relayUrl: string;
  private readonly appPackageId: string;

  constructor(config: HydraLinkConfig) {
    this.apiKey = config.apiKey;
    this.hmacSecret = config.hmacSecret;
    this.relayUrl = config.relayUrl.replace(/\/+$/, "");
    this.appPackageId = config.appPackageId || "io.hydralink.windows.client";
  }

  private async sha256Hex(data: Uint8Array): Promise<string> {
    const bytes = new Uint8Array(data.byteLength);
    bytes.set(data);
    const hashBuffer = await crypto.subtle.digest("SHA-256", bytes);
    return Array.from(new Uint8Array(hashBuffer))
      .map((b) => b.toString(16).padStart(2, "0"))
      .join("");
  }

  private async signRawBody(ts: string, nonce: string, rawBody: Uint8Array): Promise<string> {
    const enc = new TextEncoder();
    const key = await crypto.subtle.importKey(
      "raw",
      enc.encode(this.hmacSecret),
      { name: "HMAC", hash: "SHA-256" },
      false,
      ["sign"]
    );
    const prefix = enc.encode(`${ts}:${nonce}:`);
    const combined = new Uint8Array(prefix.length + rawBody.length);
    combined.set(prefix);
    combined.set(rawBody, prefix.length);
    const sig = await crypto.subtle.sign("HMAC", key, combined);
    return Array.from(new Uint8Array(sig))
      .map((b) => b.toString(16).padStart(2, "0"))
      .join("");
  }

  private toBase64(bytes: Uint8Array): string {
    if (typeof Buffer !== "undefined") {
      return Buffer.from(bytes).toString("base64");
    }
    let binary = "";
    for (let i = 0; i < bytes.byteLength; i++) binary += String.fromCharCode(bytes[i]);
    return btoa(binary);
  }

  public async sendProtectedPayload(
    sector: string,
    payload: string,
    txValueAmount: number,
    trafficClass: TrafficClass = "CRITICAL_TRANSACTION"
  ): Promise<string> {
    const enc = new TextEncoder();
    const rawBytes = enc.encode(payload);
    const txUuid = `HL-${crypto.randomUUID()}`;
    const idempotencyKey = `IDEMP-${txUuid}`;
    const deviceFp = (await this.sha256Hex(enc.encode(`${this.appPackageId}:WIN_WEB`))).slice(0, 24);

    const chunkSize = 1150;
    const chunks: Uint8Array[] = [];
    for (let i = 0; i < rawBytes.length; i += chunkSize) {
      chunks.push(rawBytes.slice(i, i + chunkSize));
    }
    if (chunks.length === 0) chunks.push(new Uint8Array(0));

    await Promise.all(
      chunks.map(async (shard, idx) => {
        const ts = Date.now().toString();
        const nonce = crypto.randomUUID();
        const rawJson = JSON.stringify({
          tx_uuid: txUuid,
          idempotency_key: idempotencyKey,
          sector,
          traffic_class: trafficClass,
          chunk_index: idx + 1,
          total_chunks: chunks.length,
          chunk_byte_length: shard.byteLength,
          chunk_sha256: await this.sha256Hex(shard),
          chunk_data_b64: this.toBase64(shard),
          tx_value_ngn: txValueAmount,
          iface_used: "WIN_WEB_MULTIPATH",
          carrier_type: "DESKTOP_BROADBAND"
        });

        const rawBodyBytes = enc.encode(rawJson);
        const hmac = await this.signRawBody(ts, nonce, rawBodyBytes);

        const res = await fetch(`${this.relayUrl}/v1/bond/ingest`, {
          method: "POST",
          headers: {
            "Content-Type": "application/json; charset=utf-8",
            "Idempotency-Key": idempotencyKey,
            "x-hydralink-key": this.apiKey,
            "x-hl-app-id": this.appPackageId,
            "x-hl-device-fp": deviceFp,
            "x-hl-timestamp": ts,
            "x-hl-nonce": nonce,
            "x-hl-hmac": hmac
          },
          body: rawBodyBytes
        });

        if (!res.ok) throw new Error(`HydraLink ingest failed with status ${res.status}`);
      })
    );

    return txUuid;
  }

  public async checkUrlSafety(targetUrl: string): Promise<boolean> {
    try {
      const res = await fetch(`${this.relayUrl}/api/sentinel/check-link`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-hydralink-key": this.apiKey
        },
        body: JSON.stringify({ url: targetUrl })
      });
      const json = await res.json();
      return json.safe !== false;
    } catch {
      return true;
    }
  }
}
