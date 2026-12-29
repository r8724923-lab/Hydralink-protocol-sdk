const loginForm = document.querySelector<HTMLFormElement>("#login-form")!;
const serverUrl = document.querySelector<HTMLInputElement>("#server-url")!;
const organizationKey = document.querySelector<HTMLInputElement>("#organization-key")!;
const passcode = document.querySelector<HTMLInputElement>("#passcode")!;
const trustDevice = document.querySelector<HTMLInputElement>("#trust-device")!;
const loginStatus = document.querySelector<HTMLParagraphElement>("#login-status")!;
const sessionPanel = document.querySelector<HTMLElement>("#session-panel")!;
const loginPanel = document.querySelector<HTMLElement>("#login-panel")!;
const interfaceList = document.querySelector<HTMLUListElement>("#interfaces")!;
const bridgeStatus = document.querySelector<HTMLParagraphElement>("#bridge-status")!;
const startButton = document.querySelector<HTMLButtonElement>("#start")!;
const stopButton = document.querySelector<HTMLButtonElement>("#stop")!;
const signOutOthersButton = document.querySelector<HTMLButtonElement>("#sign-out-others")!;

function showError(target: HTMLElement, error: unknown): void {
  target.textContent = error instanceof Error ? error.message : "Request failed.";
}

function renderInterfaces(interfaces: Array<{ name: string; addresses: string[] }>): void {
  interfaceList.replaceChildren(...interfaces.map(({ name, addresses }) => {
    const item = document.createElement("li");
    item.textContent = `${name} (${addresses.length} local address${addresses.length === 1 ? "" : "es"})`;
    return item;
  }));
  if (!interfaces.length) {
    const item = document.createElement("li");
    item.textContent = "No active interfaces detected.";
    interfaceList.append(item);
  }
}

loginForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  loginStatus.textContent = "Signing in…";
  const enteredPasscode = passcode.value;
  passcode.value = "";
  try {
    await window.hydralink.login({
      serverUrl: serverUrl.value.trim(),
      organizationKey: organizationKey.value.trim(),
      passcode: enteredPasscode,
      trustDevice: trustDevice.checked
    });
    loginPanel.hidden = true;
    sessionPanel.hidden = false;
    loginStatus.textContent = "";
    renderInterfaces(await window.hydralink.getInterfaces());
  } catch (error) {
    showError(loginStatus, error);
  }
});

startButton.addEventListener("click", async () => {
  try {
    await window.hydralink.start();
    startButton.disabled = true;
    stopButton.disabled = false;
  } catch (error) {
    showError(bridgeStatus, error);
  }
});

stopButton.addEventListener("click", async () => {
  await window.hydralink.stop();
  sessionPanel.hidden = true;
  loginPanel.hidden = false;
  startButton.disabled = false;
  stopButton.disabled = true;
  bridgeStatus.textContent = "Stopped and signed out.";
});

signOutOthersButton.addEventListener("click", async () => {
  signOutOthersButton.disabled = true;
  try {
    await window.hydralink.signOutOtherDevices();
    bridgeStatus.textContent = "Other sessions signed out.";
  } catch (error) {
    showError(bridgeStatus, error);
  } finally {
    signOutOthersButton.disabled = false;
  }
});

window.hydralink.onStatus((message) => {
  bridgeStatus.textContent = message;
});

window.hydralink.onInterfaces(renderInterfaces);
