const ENDPOINT = "http://127.0.0.1:8765/message";

const phoneInput = document.getElementById("phoneNumber");
const clipboardInput = document.getElementById("clipboardText");
const statusEl = document.getElementById("status");
const sendDialBtn = document.getElementById("sendDialBtn");
const sendClipboardBtn = document.getElementById("sendClipboardBtn");
const sendComputerClipboardBtn = document.getElementById("sendComputerClipboardBtn");
const fetchPhoneClipboardBtn = document.getElementById("fetchPhoneClipboardBtn");
const settingsBtn = document.getElementById("settingsBtn");
const CLIPBOARD_DRAFT_KEY = "ringa.clipboardDraft";

try {
  clipboardInput.value = localStorage.getItem(CLIPBOARD_DRAFT_KEY) || "";
} catch (error) {
  console.warn("Could not restore clipboard draft:", error);
}

clipboardInput.addEventListener("input", () => {
  try {
    localStorage.setItem(CLIPBOARD_DRAFT_KEY, clipboardInput.value);
  } catch (error) {
    setStatus(`Could not save text draft: ${error.message}`, false);
  }
});

function setStatus(text, ok) {
  statusEl.textContent = text;
  statusEl.className = ok ? "ok" : "err";
}

function setButtonsDisabled(disabled) {
  sendDialBtn.disabled = disabled;
  sendClipboardBtn.disabled = disabled;
  sendComputerClipboardBtn.disabled = disabled;
  fetchPhoneClipboardBtn.disabled = disabled;
}

function describeSendError(error) {
  const detail = error instanceof Error ? error.message : String(error);
  if (detail.includes("auto-discovery failed") || detail.includes("rediscovery failed") || detail.includes("ADB fallback:")) {
    console.error("Ringa could not reach the phone:", detail);
    return "Mobilen hittades inte. Kontrollera att den är ansluten till samma nätverk som datorn (eller via USB/ADB) och att Ringa körs på mobilen.";
  }
  if (
    detail === "Failed to fetch" ||
    detail.includes("NetworkError") ||
    detail.includes("TypeError")
  ) {
    return `Ringa host is not running on this computer. Start the local host with ./install.sh, or make sure the service on ${ENDPOINT} is running.`;
  }
  return detail;
}

function basePayload() {
  return {
    source: "chrome-extension",
    sent_at: new Date().toISOString()
  };
}

async function postPayload(payload, successText) {
  setButtonsDisabled(true);
  setStatus("Sending...", true);

  try {
    const response = await fetch(ENDPOINT, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload)
    });

    if (!response.ok) {
      throw new Error(`HTTP ${response.status}`);
    }

    if (payload.request_type === "clipboard" || payload.request_type === "clipboard_image") {
      const result = await response.json();
      if (result.forwarded !== true) {
        throw new Error(result.forward_detail || "The phone did not receive the request.");
      }
    }

    setStatus(successText, true);
  } catch (error) {
    const detail = describeSendError(error);
    setStatus(detail.startsWith("Mobilen hittades inte.") ? detail : `Failed to send: ${detail}`, false);
  } finally {
    setButtonsDisabled(false);
  }
}

async function sendDialRequest() {
  const dialNumber = phoneInput.value.trim();
  if (!dialNumber) {
    setStatus("Enter a phone number first.", false);
    return;
  }

  const payload = {
    ...basePayload(),
    request_type: "dial",
    dial_number: dialNumber
  };

  await postPayload(payload, "Dial request sent.");
}

async function sendClipboardRequest() {
  const clipboardText = clipboardInput.value;
  if (!clipboardText.trim()) {
    setStatus("Paste text into the clipboard field first.", false);
    return;
  }

  await postPayload({
    ...basePayload(),
    request_type: "clipboard",
    clipboard_text: clipboardText,
    trigger: "extension_popup"
  }, "Text sent to phone clipboard.");
}

async function sendComputerClipboardRequest() {
  let items;
  try {
    items = await navigator.clipboard.read();
  } catch (error) {
    setStatus(`Could not read computer clipboard: ${error.message}`, false);
    return;
  }

  const imageItem = items.find(item => item.types.some(type => IMAGE_MIME_TYPES.has(type)));
  if (imageItem) {
    const mimeType = imageItem.types.find(type => IMAGE_MIME_TYPES.has(type));
    try {
      const blob = await imageItem.getType(mimeType);
      const payload = await imagePayloadFromBlob(blob, "computer_clipboard");
      await postPayload(payload, "Image sent to phone clipboard.");
    } catch (error) {
      setStatus(`Could not send image: ${error.message}`, false);
    }
    return;
  }

  const textItem = items.find(item => item.types.includes("text/plain"));
  if (!textItem) {
    setStatus("Computer clipboard has no supported image or text.", false);
    return;
  }
  let text;
  try {
    text = await (await textItem.getType("text/plain")).text();
  } catch (error) {
    setStatus(`Could not read clipboard text: ${error.message}`, false);
    return;
  }
  if (!text.trim()) {
    setStatus("Computer clipboard has no text to send.", false);
    return;
  }
  await postPayload({
    ...basePayload(),
    request_type: "clipboard",
    clipboard_text: text,
    trigger: "computer_clipboard"
  }, "Text sent to phone clipboard.");
}

function decodeClipboardText(encodedText) {
  const binary = atob(encodedText);
  const bytes = Uint8Array.from(binary, character => character.charCodeAt(0));
  return new TextDecoder("utf-8", { fatal: true }).decode(bytes);
}

async function fetchPhoneClipboardRequest() {
  setButtonsDisabled(true);
  setStatus("Fetching phone clipboard...", true);

  try {
    const response = await fetch(ENDPOINT, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        ...basePayload(),
        request_type: "clipboard_fetch",
        trigger: "extension_popup"
      })
    });

    const result = await response.json();
    if (!response.ok || result.ok !== true) {
      throw new Error(result.error || `HTTP ${response.status}`);
    }
    if (typeof result.clipboard_text_b64 !== "string") {
      throw new Error("Phone response did not include clipboard text.");
    }

    const clipboardText = decodeClipboardText(result.clipboard_text_b64);
    await navigator.clipboard.writeText(clipboardText);
    setStatus("Phone clipboard copied to computer.", true);
  } catch (error) {
    const detail = describeSendError(error);
    setStatus(detail.startsWith("Mobilen hittades inte.") ? detail : `Failed to fetch phone clipboard: ${detail}`, false);
  } finally {
    setButtonsDisabled(false);
  }
}

async function loadPopupState() {
  try {
    const state = await chrome.storage.local.get({ lastImageTransfer: null });
    if (state.lastImageTransfer) {
      setStatus(state.lastImageTransfer.message, state.lastImageTransfer.ok);
      await chrome.action.setBadgeText({ text: "" });
      await chrome.storage.local.remove("lastImageTransfer");
    }
  } catch (error) {
    setStatus(`Could not load extension state: ${error.message}`, false);
  }
}

async function openSettings() {
  try {
    await chrome.runtime.openOptionsPage();
  } catch (error) {
    setStatus(`Could not open settings: ${error.message}`, false);
  }
}

sendDialBtn.addEventListener("click", sendDialRequest);
sendClipboardBtn.addEventListener("click", sendClipboardRequest);
sendComputerClipboardBtn.addEventListener("click", sendComputerClipboardRequest);
fetchPhoneClipboardBtn.addEventListener("click", fetchPhoneClipboardRequest);
settingsBtn.addEventListener("click", openSettings);
loadPopupState();

phoneInput.addEventListener("keydown", (event) => {
  if (event.key === "Enter") {
    event.preventDefault();
    sendDialRequest();
  }
});
