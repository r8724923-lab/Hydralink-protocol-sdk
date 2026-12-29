import { app, BrowserWindow, ipcMain } from "electron";
import { networkInterfaces } from "node:os";
import path from "node:path";
import { HydraLinkSessionClient } from "./hydralink-client";
import type { LoginInput } from "./preload";

let window: BrowserWindow | undefined;
let client: HydraLinkSessionClient | undefined;
let heartbeat: NodeJS.Timeout | undefined;
let signedIn = false;

function activeInterfaces(): Array<{ name: string; addresses: string[] }> {
  return Object.entries(networkInterfaces()).flatMap(([name, records]) => {
    const addresses = (records ?? []).filter((record) => !record.internal).map((record) => record.address);
    return addresses.length ? [{ name, addresses }] : [];
  });
}

function stopHeartbeats(): void {
  if (heartbeat) clearInterval(heartbeat);
  heartbeat = undefined;
}

function sendStatus(message: string): void {
  if (window && !window.isDestroyed()) window.webContents.send("status", message);
}

async function createWindow(): Promise<void> {
  window = new BrowserWindow({
    width: 540,
    height: 700,
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true
    }
  });
  window.webContents.setWindowOpenHandler(() => ({ action: "deny" }));
  await window.loadFile(path.join(__dirname, "index.html"));
  window.on("closed", () => {
    stopHeartbeats();
    client?.signOut();
    client = undefined;
    signedIn = false;
    window = undefined;
  });
}

ipcMain.handle("login", async (_event, input: LoginInput) => {
  if (client) throw new Error("Sign out before starting another session.");
  const next = new HydraLinkSessionClient(input.serverUrl);
  await next.login(input.organizationKey, input.passcode, input.trustDevice);
  client = next;
  signedIn = true;
});

ipcMain.handle("get-interfaces", () => activeInterfaces());

ipcMain.handle("start", async () => {
  if (!client || !signedIn) throw new Error("Sign in before starting the bridge.");
  stopHeartbeats();
  const sync = async () => {
    const interfaces = activeInterfaces();
    const count = interfaces.length;
    if (window && !window.isDestroyed()) window.webContents.send("interfaces", interfaces);
    sendStatus(`Bridge active - ${count} active network interfaces (details stay on this device).`);
    try {
      await client?.sendHeartbeat(count);
    } catch (error) {
      sendStatus(`Bridge active - ${count} interfaces - Sync failed: ${errorMessage(error)}`);
    }
  };
  await sync();
  heartbeat = setInterval(() => void sync(), 5000);
});

ipcMain.handle("stop", () => {
  stopHeartbeats();
  client?.signOut();
  client = undefined;
  signedIn = false;
});

ipcMain.handle("sign-out-other-devices", async () => {
  if (!client || !signedIn) throw new Error("Sign in before signing out other devices.");
  await client.signOutOtherDevices();
});

function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : "request failed";
}

app.whenReady().then(createWindow);
app.on("window-all-closed", () => {
  stopHeartbeats();
  client?.signOut();
  client = undefined;
  signedIn = false;
  if (process.platform !== "darwin") app.quit();
});
