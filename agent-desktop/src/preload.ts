import { contextBridge, ipcRenderer } from "electron";

export interface LoginInput {
  serverUrl: string;
  organizationKey: string;
  passcode: string;
  trustDevice: boolean;
}

contextBridge.exposeInMainWorld("hydralink", {
  login: (input: LoginInput) => ipcRenderer.invoke("login", input),
  getInterfaces: () => ipcRenderer.invoke("get-interfaces"),
  start: () => ipcRenderer.invoke("start"),
  stop: () => ipcRenderer.invoke("stop"),
  signOutOtherDevices: () => ipcRenderer.invoke("sign-out-other-devices"),
  onStatus: (callback: (message: string) => void) => {
    const listener = (_event: Electron.IpcRendererEvent, message: string) => callback(message);
    ipcRenderer.on("status", listener);
    return () => ipcRenderer.removeListener("status", listener);
  },
  onInterfaces: (callback: (items: Array<{ name: string; addresses: string[] }>) => void) => {
    const listener = (
      _event: Electron.IpcRendererEvent,
      items: Array<{ name: string; addresses: string[] }>
    ) => callback(items);
    ipcRenderer.on("interfaces", listener);
    return () => ipcRenderer.removeListener("interfaces", listener);
  }
});
