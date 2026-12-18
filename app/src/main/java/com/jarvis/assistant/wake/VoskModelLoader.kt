package com.jarvis.assistant.wake

import android.content.Context
import android.content.res.AssetManager
import org.vosk.Model
import java.io.File
import java.io.IOException

/**
 * Unpacks the bundled Vosk small-en-us model from assets into filesDir once and loads it.
 */
object VoskModelLoader {

    private const val ASSET_MODEL_DIR = "model-en-us"
    private const val DEST_MODEL_DIR = "vosk-model-en-us"
    private const val MARKER_FILE = ".unpacked_v1"

    @Volatile
    private var cachedModel: Model? = null

    fun loadOrGet(context: Context): Model {
        cachedModel?.let { return it }
        synchronized(this) {
            cachedModel?.let { return it }
            val appContext = context.applicationContext
            val destDir = File(appContext.filesDir, DEST_MODEL_DIR)
            val marker = File(destDir, MARKER_FILE)

            if (!marker.exists()) {
                if (destDir.exists()) {
                    destDir.deleteRecursively()
                }
                copyAssetDir(appContext.assets, ASSET_MODEL_DIR, destDir)
                marker.createNewFile()
            }

            val model = Model(destDir.absolutePath)
            cachedModel = model
            return model
        }
    }

    @Throws(IOException::class)
    private fun copyAssetDir(assets: AssetManager, assetPath: String, destDir: File) {
        val entries = assets.list(assetPath) ?: return
        if (entries.isEmpty()) {
            destDir.parentFile?.mkdirs()
            assets.open(assetPath).use { input ->
                destDir.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            return
        }

        if (!destDir.exists()) {
            destDir.mkdirs()
        }
        for (name in entries) {
            val childAsset = "$assetPath/$name"
            val childDest = File(destDir, name)
            copyAssetDir(assets, childAsset, childDest)
        }
    }
}
