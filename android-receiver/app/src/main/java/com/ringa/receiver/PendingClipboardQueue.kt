package com.ringa.receiver

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

data class ClipboardDeliveryResult(
    val queuedUntilUnlock: Boolean,
    val isImage: Boolean,
    val size: Int,
)

object PendingClipboardQueue {
    private const val PREFS_NAME = "ringa_pending_clipboard"
    private const val KEY_KIND = "kind"
    private const val KEY_TEXT = "text"
    private const val KEY_IMAGE_FILENAME = "image_filename"
    private const val KEY_IMAGE_MIME = "image_mime"

    private const val KIND_TEXT = "text"
    private const val KIND_IMAGE = "image"

    private val lock = Any()

    fun receiveText(context: Context, text: String): ClipboardDeliveryResult = synchronized(lock) {
        replacePending(context, KIND_TEXT, text, null, null, text.length)
    }

    fun receiveImage(
        context: Context,
        mimeType: String,
        encodedData: String,
    ): ClipboardDeliveryResult = synchronized(lock) {
        val storedImage = ImageClipboardProvider.storeImage(context, mimeType, encodedData)
        replacePending(context, KIND_IMAGE, null, storedImage.filename, mimeType, storedImage.size)
    }

    fun applyPendingIfUnlocked(context: Context): ClipboardDeliveryResult? = synchronized(lock) {
        if (isLocked(context)) return null

        val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val kind = preferences.getString(KEY_KIND, null) ?: return null
        val imageFilename = preferences.getString(KEY_IMAGE_FILENAME, null)
        val result = when (kind) {
            KIND_TEXT -> {
                val text = preferences.getString(KEY_TEXT, null) ?: return null
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                    ?: throw IllegalStateException("ClipboardManager unavailable")
                clipboard.setPrimaryClip(ClipData.newPlainText("ringa", text))
                ClipboardDeliveryResult(queuedUntilUnlock = false, isImage = false, size = text.length)
            }

            KIND_IMAGE -> {
                val mimeType = preferences.getString(KEY_IMAGE_MIME, null)
                    ?: throw IllegalStateException("queued image is missing its MIME type")
                val filename = imageFilename
                    ?: throw IllegalStateException("queued image is missing its filename")
                val size = ImageClipboardProvider.setStoredImageOnClipboard(context, mimeType, filename)
                ClipboardDeliveryResult(queuedUntilUnlock = false, isImage = true, size = size)
            }

            else -> throw IllegalStateException("unknown queued clipboard request")
        }

        preferences.edit().clear().commit()
        result
    }

    fun hasPending(context: Context): Boolean = synchronized(lock) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).contains(KEY_KIND)
    }

    private fun replacePending(
        context: Context,
        kind: String,
        text: String?,
        imageFilename: String?,
        imageMimeType: String?,
        size: Int,
    ): ClipboardDeliveryResult {
        val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = preferences.edit()
            .clear()
            .putString(KEY_KIND, kind)

        if (kind == KIND_TEXT) {
            editor.putString(KEY_TEXT, text)
        } else {
            editor.putString(KEY_IMAGE_FILENAME, imageFilename)
                .putString(KEY_IMAGE_MIME, imageMimeType)
        }

        if (!editor.commit()) {
            ImageClipboardProvider.deleteStoredImage(context, imageFilename)
            throw IllegalStateException("could not save pending clipboard request")
        }

        return applyPendingIfUnlocked(context)
            ?: ClipboardDeliveryResult(
                queuedUntilUnlock = true,
                isImage = kind == KIND_IMAGE,
                size = size,
            )
    }

    private fun isLocked(context: Context): Boolean {
        val keyguardManager = context.getSystemService(KeyguardManager::class.java)
        return keyguardManager?.isKeyguardLocked == true
    }
}
