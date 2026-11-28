const MAX_IMAGE_BYTES = 4 * 1024 * 1024;
const IMAGE_MIME_TYPES = new Set(["image/png", "image/jpeg", "image/gif", "image/webp"]);

async function imagePayloadFromBlob(blob, trigger, pageUrl = null) {
  if (!blob.size) {
    throw new Error("The image is empty.");
  }
  if (blob.size > MAX_IMAGE_BYTES) {
    throw new Error("Image exceeds the 4 MB limit.");
  }

  const bytes = new Uint8Array(await blob.arrayBuffer());
  const header = bytes.subarray(0, 12);
  let mimeType = blob.type.split(";")[0].trim().toLowerCase();
  if (header.length >= 8 && [137, 80, 78, 71, 13, 10, 26, 10].every((value, i) => header[i] === value)) {
    mimeType = "image/png";
  } else if (header.length >= 3 && header[0] === 255 && header[1] === 216 && header[2] === 255) {
    mimeType = "image/jpeg";
  } else if (header.length >= 6 && String.fromCharCode(...header.subarray(0, 6)).match(/^GIF8[79]a$/)) {
    mimeType = "image/gif";
  } else if (header.length >= 12 && String.fromCharCode(...header.subarray(0, 4)) === "RIFF" && String.fromCharCode(...header.subarray(8, 12)) === "WEBP") {
    mimeType = "image/webp";
  }
  if (!IMAGE_MIME_TYPES.has(mimeType)) {
    throw new Error(`Unsupported image type: ${mimeType || "unknown"}`);
  }
  let binary = "";
  for (let i = 0; i < bytes.length; i += 0x8000) {
    binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  }
  return {
    source: "chrome-extension",
    sent_at: new Date().toISOString(),
    request_type: "clipboard_image",
    image_mime_type: mimeType,
    image_data_b64: btoa(binary),
    trigger,
    page_url: pageUrl
  };
}
