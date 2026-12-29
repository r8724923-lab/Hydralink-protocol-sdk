import type { LoginInput } from "./preload";

declare global {
  interface Window {
    hydralink: {
      login: (input: LoginInput) => Promise<void>;
      getInterfaces: () => Promise<Array<{ name: string; addresses: string[] }>>;
      start: () => Promise<void>;
      stop: () => Promise<void>;
      signOutOtherDevices: () => Promise<void>;
      onStatus: (callback: (message: string) => void) => () => void;
      onInterfaces: (
        callback: (items: Array<{ name: string; addresses: string[] }>) => void
      ) => () => void;
    };
  }
}

export {};
