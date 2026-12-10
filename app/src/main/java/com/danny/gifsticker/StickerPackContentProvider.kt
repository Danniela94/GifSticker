package com.danny.gifsticker

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.UriMatcher
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.ParcelFileDescriptor
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.util.UUID

class StickerPackContentProvider : ContentProvider() {

    private lateinit var uriMatcher: UriMatcher
    private lateinit var authority: String

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        authority = getAuthority(ctx)
        uriMatcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(authority, METADATA, CODE_METADATA)
            addURI(authority, "$METADATA/*", CODE_METADATA_ITEM)
            addURI(authority, "$STICKERS/*", CODE_STICKERS)
            addURI(authority, "$STICKERS_ASSET/*/*", CODE_STICKERS_ASSET)
        }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val ctx = context ?: return null
        return when (uriMatcher.match(uri)) {
            CODE_METADATA -> buildPacksCursor(readAllPacks(ctx))
            CODE_METADATA_ITEM -> {
                val identifier = uri.lastPathSegment ?: return null
                val pack = readAllPacks(ctx).filter { it.identifier == identifier }
                buildPacksCursor(pack)
            }
            CODE_STICKERS -> {
                val identifier = uri.lastPathSegment ?: return null
                val pack = readAllPacks(ctx).firstOrNull { it.identifier == identifier } ?: return null
                buildStickersCursor(pack.stickers)
            }
            else -> throw IllegalArgumentException("URI desconocida en StickerPackContentProvider: $uri")
        }
    }

    override fun getType(uri: Uri): String? {
        return when (uriMatcher.match(uri)) {
            CODE_METADATA -> "vnd.android.cursor.dir/vnd.$authority.$METADATA"
            CODE_METADATA_ITEM -> "vnd.android.cursor.item/vnd.$authority.$METADATA"
            CODE_STICKERS -> "vnd.android.cursor.dir/vnd.$authority.$STICKERS"
            CODE_STICKERS_ASSET -> {
                val fileName = uri.lastPathSegment.orEmpty().lowercase()
                when {
                    fileName.endsWith(".webp") -> "image/webp"
                    fileName.endsWith(".png") -> "image/png"
                    else -> "application/octet-stream"
                }
            }
            else -> throw IllegalArgumentException("URI desconocida en getType: $uri")
        }
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? {
        val ctx = context ?: return null
        if (uriMatcher.match(uri) != CODE_STICKERS_ASSET) {
            throw FileNotFoundException("Asset no soportado: $uri")
        }

        val segments = uri.pathSegments
        if (segments.size < 3) {
            throw FileNotFoundException("Ruta de asset inválida: $uri")
        }

        val identifier = segments[segments.size - 2]
        val fileName = segments[segments.size - 1]

        val packDir = File(getPacksRootDir(ctx), identifier).canonicalFile
        val assetFile = File(packDir, fileName).canonicalFile
        if (!assetFile.path.startsWith(packDir.path + File.separator) || !assetFile.exists() || !assetFile.isFile) {
            throw FileNotFoundException("No se encontró el archivo de sticker: $fileName")
        }

        val pfd = ParcelFileDescriptor.open(assetFile, ParcelFileDescriptor.MODE_READ_ONLY)
        return AssetFileDescriptor(pfd, 0L, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    private fun buildPacksCursor(packs: List<PackMetadata>): Cursor {
        val cursor = MatrixCursor(
            arrayOf(
                "sticker_pack_identifier",
                "sticker_pack_name",
                "sticker_pack_publisher",
                "sticker_pack_icon",
                "android_play_store_link",
                "ios_app_download_link",
                "sticker_pack_publisher_email",
                "sticker_pack_publisher_website",
                "sticker_pack_privacy_policy_website",
                "sticker_pack_license_agreement_website",
                "image_data_version",
                "whatsapp_will_not_cache_stickers",
                "animated_sticker_pack",
            )
        )
        for (pack in packs) {
            cursor.addRow(
                arrayOf<Any>(
                    pack.identifier,
                    pack.name,
                    pack.publisher,
                    pack.trayImageFile,
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    pack.imageDataVersion,
                    1,
                    if (pack.animated) 1 else 0,
                )
            )
        }
        return cursor
    }

    private fun buildStickersCursor(stickers: List<String>): Cursor {
        val cursor = MatrixCursor(
            arrayOf(
                "sticker_file_name",
                "sticker_emoji",
            )
        )
        for (fileName in stickers) {
            cursor.addRow(arrayOf<Any>(fileName, "✨,😄"))
        }
        return cursor
    }

    private data class PackMetadata(
        val identifier: String,
        val name: String,
        val publisher: String,
        val trayImageFile: String,
        val imageDataVersion: String,
        val animated: Boolean,
        val stickers: List<String>,
    )

    private fun readAllPacks(context: Context): List<PackMetadata> {
        val root = getPacksRootDir(context)
        val packDirs = root.listFiles { file -> file.isDirectory } ?: return emptyList()
        val result = ArrayList<PackMetadata>()

        for (dir in packDirs) {
            val metaFile = File(dir, META_FILE_NAME)
            if (!metaFile.exists()) continue
            try {
                val json = JSONObject(metaFile.readText())
                val stickersArray = json.optJSONArray("stickers") ?: continue
                val stickers = ArrayList<String>(stickersArray.length())
                for (i in 0 until stickersArray.length()) {
                    val fileName = stickersArray.optString(i)
                    if (fileName.isNotBlank() && File(dir, fileName).exists()) {
                        stickers.add(fileName)
                    }
                }
                if (stickers.size < 3) continue

                val trayFile = json.optString("tray_image_file")
                if (trayFile.isBlank() || !File(dir, trayFile).exists()) continue

                result.add(
                    PackMetadata(
                        identifier = json.getString("identifier"),
                        name = json.getString("name"),
                        publisher = json.getString("publisher"),
                        trayImageFile = trayFile,
                        imageDataVersion = json.optString("image_data_version", "1"),
                        animated = json.optBoolean("animated_sticker_pack", true),
                        stickers = stickers,
                    )
                )
            } catch (_: Exception) {
                // Ignorar metadatos corruptos
            }
        }
        return result
    }

    companion object {
        private const val METADATA = "metadata"
        private const val STICKERS = "stickers"
        private const val STICKERS_ASSET = "stickers_asset"
        private const val CODE_METADATA = 1
        private const val CODE_METADATA_ITEM = 2
        private const val CODE_STICKERS = 3
        private const val CODE_STICKERS_ASSET = 4

        private const val PACKS_DIR_NAME = "whatsapp_packs"
        private const val META_FILE_NAME = "pack.json"
        private const val TRAY_FILE_NAME = "tray.png"

        fun getAuthority(context: Context): String {
            return "${context.packageName}.stickercontentprovider"
        }

        fun getPacksRootDir(context: Context): File {
            return File(context.cacheDir, PACKS_DIR_NAME).apply {
                if (!exists()) {
                    mkdirs()
                }
            }
        }

        /**
         * Prepara un paquete de tres stickers recientes para WhatsApp.
         * dentro de cacheDir/whatsapp_packs/ y devuelve el (packId, packName).
         */
        fun prepareStickerPack(
            context: Context,
            stickerFile: File,
            trayIconFile: File?,
            isAnimated: Boolean,
        ): Pair<String, String> {
            val packId = if (isAnimated) "gifsticker_animated" else "gifsticker_static"
            val packName = if (isAnimated) "GifSticker Animados" else "GifSticker"

            val packDir = File(getPacksRootDir(context), packId).apply {
                if (!exists()) {
                    mkdirs()
                }
            }

            // El paquete sirve como puente: conservar solo los dos stickers anteriores más recientes.
            val existingMeta = File(packDir, META_FILE_NAME)
            val realStickers = ArrayList<String>()
            if (existingMeta.exists()) {
                try {
                    val json = JSONObject(existingMeta.readText())
                    val arr = json.optJSONArray("stickers")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val name = arr.optString(i)
                            if (name.startsWith("sticker_") && File(packDir, name).exists()) {
                                realStickers.add(name)
                            }
                        }
                    }
                } catch (_: Exception) {
                    realStickers.clear()
                }
            }

            val recentStickers = realStickers.takeLast(2)

            val version = System.currentTimeMillis().toString()
            val newStickerName = "sticker_${version}_${UUID.randomUUID().toString().take(8)}.webp"
            stickerFile.copyTo(File(packDir, newStickerName), overwrite = true)
            val packStickers = ArrayList<String>(recentStickers).apply { add(newStickerName) }

            // WhatsApp exige mínimo 3. Mientras se juntan tres stickers distintos,
            // completar el paquete con copias del más reciente.
            var padIndex = 1
            while (packStickers.size < 3) {
                val padName = "pad_${version}_$padIndex.webp"
                stickerFile.copyTo(File(packDir, padName), overwrite = true)
                packStickers.add(padName)
                padIndex++
            }

            // Copiar o generar ícono de bandeja 96x96 PNG
            val targetTray = File(packDir, TRAY_FILE_NAME)
            if (trayIconFile != null && trayIconFile.exists()) {
                trayIconFile.copyTo(targetTray, overwrite = true)
            } else if (!targetTray.exists()) {
                createFallbackTrayIcon(targetTray)
            }

            val metaJson = JSONObject().apply {
                put("identifier", packId)
                put("name", packName)
                put("publisher", "GifSticker")
                put("tray_image_file", TRAY_FILE_NAME)
                put("image_data_version", version)
                put("animated_sticker_pack", isAnimated)
                put("stickers", JSONArray(packStickers))
            }
            File(packDir, META_FILE_NAME).writeText(metaJson.toString())

            // Quitar pruebas y stickers antiguos una vez que el nuevo manifiesto quedó escrito.
            val currentFiles = packStickers.toSet() + TRAY_FILE_NAME + META_FILE_NAME
            packDir.listFiles()?.forEach { oldFile ->
                if (oldFile.isFile && oldFile.name !in currentFiles) {
                    oldFile.delete()
                }
            }

            return packId to packName
        }

        private fun createFallbackTrayIcon(targetFile: File) {
            val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.drawARGB(255, 103, 80, 164)
                FileOutputStream(targetFile).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.flush()
                }
            } finally {
                bitmap.recycle()
            }
        }
    }
}
