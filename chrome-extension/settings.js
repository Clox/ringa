const settingsStatus = document.getElementById("settingsStatus");
const contextMenuSettingIds = [
  "dialContextMenu",
  "clipboardContextMenu",
  "imageContextMenu"
];

function setSettingsStatus(message, ok) {
  settingsStatus.textContent = message;
  settingsStatus.className = ok ? "settings-status ok" : "settings-status err";
}

async function loadSettings() {
  try {
    const defaults = Object.fromEntries(contextMenuSettingIds.map(id => [id, true]));
    const settings = await chrome.storage.local.get(defaults);
    for (const id of contextMenuSettingIds) {
      const input = document.getElementById(id);
      input.checked = settings[id] !== false;
      input.disabled = false;
    }
  } catch (error) {
    setSettingsStatus(`Could not load settings: ${error.message}`, false);
  }
}

async function saveSetting(event) {
  const input = event.currentTarget;
  const enabled = input.checked;
  input.disabled = true;

  try {
    await chrome.storage.local.set({ [input.id]: enabled });
    const state = enabled ? "shown" : "hidden";
    setSettingsStatus(`Menu action ${state}.`, true);
  } catch (error) {
    input.checked = !enabled;
    setSettingsStatus(`Could not save setting: ${error.message}`, false);
  } finally {
    input.disabled = false;
  }
}

for (const id of contextMenuSettingIds) {
  document.getElementById(id).addEventListener("change", saveSetting);
}

loadSettings();
