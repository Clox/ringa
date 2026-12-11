importScripts("image-payload.js");

const ENDPOINT = "http://127.0.0.1:8765/message";
const DIAL_MENU_ID = "ringa-dial-selection";
const CLIPBOARD_MENU_ID = "ringa-clipboard-selection";
const IMAGE_MENU_ID = "ringa-clipboard-image";
const DIAL_MENU_TITLE = "Dial via Ringa";
const CLIPBOARD_MENU_TITLE = "Send selection to phone clipboard";
const IMAGE_MENU_TITLE = "Send image to phone clipboard";

function normalizeDialNumber(selectionText) {
  if (!selectionText) {
    return null;
  }

  let text = String(selectionText).trim();
  if (!text) {
    return null;
  }

  text = text.replace(/^tel:\s*/i, "");

  const compact = text.replace(/[\s\u00A0\-‐‑‒–—―().,/\\]/g, "");
  if (!compact) {
    return null;
  }

  if (!/^\+?\d+$/.test(compact)) {
    return null;
  }

  const digitsOnly = compact.replace(/\D/g, "");
  if (digitsOnly.length < 3) {
    return null;
  }

  return compact;
}

function buildDialPayload(dialNumber, info, tab) {
  return {
    source: "chrome-extension",
    sent_at: new Date().toISOString(),
    request_type: "dial",
    dial_number: dialNumber,
    trigger: "selection_context_menu",
    selection_raw: info.selectionText || "",
    page_url: info.pageUrl || tab?.url || null
  };
}

function buildClipboardPayload(selectionText, info, tab) {
  return {
    source: "chrome-extension",
    sent_at: new Date().toISOString(),
    request_type: "clipboard",
    clipboard_text: selectionText,
    trigger: "selection_context_menu",
    page_url: info.pageUrl || tab?.url || null
  };
}

async function buildImagePayload(info, tab) {
  if (!info.srcUrl) {
    throw new Error("The image has no source URL.");
  }

  const imageUrl = new URL(info.srcUrl);
  if (imageUrl.protocol === "http:" || imageUrl.protocol === "https:") {
    const imageHostPattern = `${imageUrl.protocol}//${imageUrl.hostname}/*`;
    const granted = await chrome.permissions.request({ origins: [imageHostPattern] });
    if (!granted) {
      throw new Error("Permission to read the image was not granted.");
    }
  } else if (imageUrl.protocol === "file:") {
    const granted = await chrome.permissions.request({ origins: ["file:///*"] });
    if (!granted) {
      throw new Error("Permission to read local images was not granted.");
    }
    if (!await chrome.extension.isAllowedFileSchemeAccess()) {
      throw new Error("Enable 'Allow access to file URLs' in Ringa's Chrome extension details, then try again.");
    }
  } else if (imageUrl.protocol !== "data:") {
    throw new Error("This image source is not supported. Use an HTTP, HTTPS, file, or data image.");
  }

  let response;
  try {
    response = await fetch(info.srcUrl, { credentials: "include" });
  } catch (error) {
    throw new Error(`Could not read the image from ${imageUrl.protocol}//${imageUrl.host || "local source"}. The site may block direct downloads. Try copying the image and use 'Send computer clipboard' in Ringa.`);
  }
  if (!response.ok) {
    throw new Error(`Could not read image: HTTP ${response.status}`);
  }

  const reportedLength = Number(response.headers.get("Content-Length"));
  if (reportedLength > MAX_IMAGE_BYTES) {
    throw new Error("Image exceeds the 4 MB limit.");
  }

  const reader = response.body.getReader();
  const chunks = [];
  let length = 0;
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    length += value.length;
    if (length > MAX_IMAGE_BYTES) {
      await reader.cancel();
      throw new Error("Image exceeds the 4 MB limit.");
    }
    chunks.push(value);
  }
  const blob = new Blob(chunks, { type: response.headers.get("Content-Type") || "" });
  return imagePayloadFromBlob(blob, "image_context_menu", info.pageUrl || tab?.url || null);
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

async function ensureContextMenu() {
  let settings;
  try {
    settings = await chrome.storage.local.get({
      dialContextMenu: true,
      clipboardContextMenu: true,
      imageContextMenu: true
    });
  } catch (error) {
    console.error("Failed to load context menu settings:", error);
    return;
  }

  try {
    await chrome.contextMenus.removeAll();
    if (settings.dialContextMenu !== false) {
      await createContextMenu(DIAL_MENU_ID, DIAL_MENU_TITLE);
    }
    if (settings.clipboardContextMenu !== false) {
      await createContextMenu(CLIPBOARD_MENU_ID, CLIPBOARD_MENU_TITLE);
    }
    if (settings.imageContextMenu !== false) {
      await createContextMenu(IMAGE_MENU_ID, IMAGE_MENU_TITLE, "image");
    }
  } catch (error) {
    console.error("Failed to update context menu:", error);
  }
}

function createContextMenu(id, title, context = "selection") {
  return new Promise((resolve, reject) => {
    chrome.contextMenus.create({ id, title, contexts: [context] }, () => {
      if (chrome.runtime.lastError) {
        reject(new Error(chrome.runtime.lastError.message));
      } else {
        resolve();
      }
    });
  });
}

async function postPayload(payload) {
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
}

async function reportImageResult(ok, message) {
  try {
    await chrome.storage.local.set({ lastImageTransfer: { ok, message } });
    await chrome.action.setBadgeBackgroundColor({ color: ok ? "#278540" : "#c53929" });
    await chrome.action.setBadgeText({ text: ok ? "✓" : "!" });
  } catch (error) {
    console.warn("Could not update Ringa's image transfer status:", error);
  }
}

async function showClipboardTransferToast(tab, isImage, ok, detail = "") {
  if (!tab?.id) return;

  const contentType = isImage ? "Image" : "Text";
  const title = ok ? "Sent to phone" : "Could not send to phone";
  const message = ok
    ? `Ringa received your ${contentType.toLowerCase()}. If your phone is locked, it will be copied after you unlock it.`
    : `${contentType} could not be sent: ${detail}`;
  try {
    await new Promise((resolve, reject) => {
      chrome.scripting.executeScript({
        target: { tabId: tab.id, frameIds: [0] },
        func: (toastTitle, toastMessage, success) => {
          const existing = document.getElementById("__ringa_extension_transfer_toast__");
          existing?.remove();

          const host = document.createElement("div");
          host.id = "__ringa_extension_transfer_toast__";
          host.setAttribute("role", success ? "status" : "alert");
          host.setAttribute("aria-live", success ? "polite" : "assertive");
          host.style.position = "fixed";
          host.style.top = "16px";
          host.style.right = "16px";
          host.style.zIndex = "2147483647";
          host.style.maxWidth = "min(380px, calc(100vw - 32px))";
          host.style.fontFamily = "system-ui, sans-serif";
          host.style.color = "#17202a";

          const shadow = host.attachShadow({ mode: "closed" });
          const style = document.createElement("style");
          style.textContent = `
          .toast {
            display: flex;
            align-items: flex-start;
            gap: 12px;
            box-sizing: border-box;
            width: max-content;
            max-width: 100%;
            padding: 14px 16px;
            border: 1px solid rgba(0, 0, 0, .12);
            border-radius: 12px;
            background: #fff;
            box-shadow: 0 8px 28px rgba(0, 0, 0, .22);
            opacity: 0;
            transform: translateY(-6px);
            transition: opacity .18s ease, transform .18s ease;
          }
          .toast.show { opacity: 1; transform: translateY(0); }
          .icon {
            display: grid;
            flex: 0 0 22px;
            width: 22px;
            height: 22px;
            place-items: center;
            border-radius: 50%;
            color: #fff;
            font-size: 15px;
            font-weight: 700;
          }
          .success { background: #278540; }
          .failure { background: #c53929; }
          .copy { min-width: 0; }
          .title { margin: 0 0 3px; font-size: 14px; font-weight: 650; line-height: 1.3; }
          .message { margin: 0; overflow-wrap: anywhere; font-size: 13px; line-height: 1.4; }
          @media (prefers-reduced-motion: reduce) {
            .toast { transition: none; }
          }
          `;

          const toast = document.createElement("div");
          toast.className = "toast";
          const icon = document.createElement("span");
          icon.className = `icon ${success ? "success" : "failure"}`;
          icon.setAttribute("aria-hidden", "true");
          icon.textContent = success ? "✓" : "!";
          const copy = document.createElement("div");
          copy.className = "copy";
          const title = document.createElement("p");
          title.className = "title";
          title.textContent = toastTitle;
          const message = document.createElement("p");
          message.className = "message";
          message.textContent = toastMessage.slice(0, 240);
          copy.append(title, message);
          toast.append(icon, copy);
          shadow.append(style, toast);
          document.documentElement.append(host);
          requestAnimationFrame(() => toast.classList.add("show"));

          window.setTimeout(() => {
            toast.classList.remove("show");
            window.setTimeout(() => host.remove(), 220);
          }, 4200);
        },
        args: [title, message, ok]
      }, () => {
        if (chrome.runtime.lastError) {
          reject(new Error(chrome.runtime.lastError.message));
        } else {
          resolve();
        }
      });
    });
  } catch (error) {
    console.warn("Could not show Ringa transfer toast in this tab:", error);
  }
}

let contextMenuUpdate = Promise.resolve();

function queueContextMenuUpdate() {
  contextMenuUpdate = contextMenuUpdate.then(ensureContextMenu);
}

chrome.runtime.onInstalled.addListener(queueContextMenuUpdate);

chrome.storage.onChanged.addListener((changes, areaName) => {
  if (areaName !== "local") return;
  if (changes.dialContextMenu || changes.clipboardContextMenu || changes.imageContextMenu) {
    queueContextMenuUpdate();
  }
});

if (chrome.contextMenus && chrome.contextMenus.onClicked && typeof chrome.contextMenus.onClicked.addListener === "function") {
  chrome.contextMenus.onClicked.addListener(async (info, tab) => {
    let payload;
    if (info.menuItemId === DIAL_MENU_ID) {
      const dialNumber = normalizeDialNumber(info.selectionText);
      if (!dialNumber) return;
      payload = buildDialPayload(dialNumber, info, tab);
    } else if (info.menuItemId === CLIPBOARD_MENU_ID) {
      if (!info.selectionText?.trim()) return;
      payload = buildClipboardPayload(info.selectionText, info, tab);
    } else if (info.menuItemId === IMAGE_MENU_ID) {
      try {
        payload = await buildImagePayload(info, tab);
      } catch (error) {
        console.error("Failed to read image for Ringa:", error);
        const detail = error instanceof Error ? error.message : String(error);
        await reportImageResult(false, detail);
        await showClipboardTransferToast(tab, true, false, detail);
        return;
      }
    } else {
      return;
    }
    try {
      await postPayload(payload);
      if (info.menuItemId === IMAGE_MENU_ID) {
        await reportImageResult(true, "Image sent to phone clipboard.");
      }
      if (info.menuItemId === CLIPBOARD_MENU_ID || info.menuItemId === IMAGE_MENU_ID) {
        await showClipboardTransferToast(tab, info.menuItemId === IMAGE_MENU_ID, true);
      }
    } catch (error) {
      const detail = describeSendError(error);
      console.error("Failed to send Ringa request from context menu:", detail);
      if (info.menuItemId === IMAGE_MENU_ID) {
        await reportImageResult(false, detail);
      }
      if (info.menuItemId === CLIPBOARD_MENU_ID || info.menuItemId === IMAGE_MENU_ID) {
        await showClipboardTransferToast(tab, info.menuItemId === IMAGE_MENU_ID, false, detail);
      }
    }
  });
}
