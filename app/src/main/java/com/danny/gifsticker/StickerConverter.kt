package com.danny.gifsticker

import android.content.Context
import android.content.ContentResolver
import android.content.ActivityNotFoundException
import android.content.Intent
import android.util.Log
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Parcelable
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.core.content.FileProvider
import io.microshow.rxffmpeg.RxFFmpegInvoke
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

object StickerConverter {

    private const val MAX_FILE_SIZE_BYTES = 500_000 // Límite del intent SEND_STICKER de WhatsApp
    private const val MAX_TRAY_SIZE_BYTES = 50 * 1024  // 50 KB
    private const val STICKERS_DIR_NAME = "stickers"
    private const val FRAMES_DIR_PREFIX = "frames_"
    private const val STICKER_SIZE_PX = 512
    private const val EXTRACT_FPS = 15
    private const val MAX_DURATION_SECONDS = 10.0
    private const val CACHE_EXPIRATION_MS = 24 * 60 * 60 * 1000L // 24 horas
    private val ffmpegMutex = Mutex()

    private class EncodedWebpFrame(
        val payloadBytes: ByteArray,
        val hasAlpha: Boolean,
    )

    /**
     * Obtiene y asegura la creación del directorio cacheDir/stickers/.
     */
    fun getStickersDir(context: Context): File {
        return File(context.cacheDir, STICKERS_DIR_NAME).apply {
            if (!exists()) {
                mkdirs()
            }
        }
    }

    /**
     * Genera un archivo con nombre único dentro del directorio cacheDir/stickers/.
     */
    fun createUniqueStickerFile(context: Context, extension: String = ".webp"): File {
        val dir = getStickersDir(context)
        val fileName = "sticker_${System.currentTimeMillis()}_${UUID.randomUUID()}$extension"
        return File(dir, fileName)
    }

    /**
     * Elimina archivos de stickers con más de 24 horas de antigüedad y carpetas temporales huérfanas de frames.
     */
    suspend fun cleanOldStickersCache(context: Context) = withContext(Dispatchers.IO) {
        try {
            val dir = getStickersDir(context)
            val files = dir.listFiles() ?: emptyArray()
            val now = System.currentTimeMillis()

            for (file in files) {
                if (file.isFile && (now - file.lastModified() > CACHE_EXPIRATION_MS)) {
                    file.delete()
                }
            }

            context.cacheDir.listFiles()?.forEach { child ->
                if (child.isDirectory && child.name.startsWith(FRAMES_DIR_PREFIX)) {
                    child.deleteRecursively()
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * Convierte un archivo GIF, WebP o Video a un WebP animado optimizado (< 500 KB, 512x512) para sticker de WhatsApp.
     * Usa RxFFmpeg para decodificar y escalar los fotogramas, y el codificador WebP nativo de Android
     * junto con un multiplexor RIFF/WEBP animado (porque RxFFmpeg 4.9.0 no incluye el encoder libwebp).
     */
    suspend fun convertToWebpSticker(
        context: Context,
        inputFile: File,
        outputFile: File = createUniqueStickerFile(context, ".webp"),
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!inputFile.exists()) {
            return@withContext Result.failure(
                IllegalArgumentException("El archivo de entrada no existe: ${inputFile.absolutePath}")
            )
        }

        val framesDir = File(context.cacheDir, "$FRAMES_DIR_PREFIX${UUID.randomUUID()}")
        if (!framesDir.mkdirs() && !framesDir.exists()) {
            return@withContext Result.failure(
                IllegalStateException("No se pudo crear la carpeta temporal de fotogramas.")
            )
        }

        try {
            val durationStr = String.format(Locale.US, "%.1f", MAX_DURATION_SECONDS)
            val filterGraph =
                "fps=$EXTRACT_FPS,scale=$STICKER_SIZE_PX:$STICKER_SIZE_PX:force_original_aspect_ratio=decrease," +
                    "pad=$STICKER_SIZE_PX:$STICKER_SIZE_PX:($STICKER_SIZE_PX-iw)/2:($STICKER_SIZE_PX-ih)/2:color=0x00000000," +
                    "format=rgba"

            val extractCmd = arrayOf(
                "ffmpeg",
                "-y",
                "-i", inputFile.absolutePath,
                "-t", durationStr,
                "-vf", filterGraph,
                "${framesDir.absolutePath}/frame_%04d.png"
            )

            val exitCode = ffmpegMutex.withLock {
                RxFFmpegInvoke.getInstance().runFFmpegCmd(extractCmd)
            }
            currentCoroutineContext().ensureActive()

            val frameFiles = framesDir
                .listFiles { file -> file.isFile && file.name.endsWith(".png", ignoreCase = true) }
                ?.sortedBy { it.name }
                .orEmpty()

            if (exitCode != 0 || frameFiles.isEmpty()) {
                return@withContext Result.failure(
                    IllegalStateException("No se pudieron decodificar los fotogramas del archivo (FFmpeg exitCode=$exitCode).")
                )
            }

            if (frameFiles.size == 1) {
                return@withContext encodeSingleFrameWebp(frameFiles.first(), outputFile)
            }

            val durationList = listOf(10.0, 8.0, 6.0, 4.0, 3.0, 2.0)
            val fpsList = listOf(15, 12, 10, 8, 6)
            val qualityList = listOf(75, 55, 35, 20, 10)

            val frameCache = HashMap<Pair<Int, Int>, EncodedWebpFrame>()

            for (duration in durationList) {
                val maxSourceFrames = (duration * EXTRACT_FPS)
                    .roundToInt()
                    .coerceIn(1, frameFiles.size)

                for (targetFps in fpsList) {
                    val selectedIndices = selectFrameIndices(maxSourceFrames, targetFps)
                    if (selectedIndices.isEmpty()) continue
                    var frameDurationMs = (1000 / targetFps).coerceAtLeast(16)
                    // WhatsApp exige duración total entre ~500 ms y 10000 ms para stickers animados
                    if (selectedIndices.size * frameDurationMs < 500) {
                        frameDurationMs = (500 / selectedIndices.size).coerceAtLeast(16)
                    }
                    if (selectedIndices.size * frameDurationMs > 10_000) {
                        frameDurationMs = (10_000 / selectedIndices.size).coerceAtLeast(8)
                    }

                    for (quality in qualityList) {
                        currentCoroutineContext().ensureActive()

                        val encodedFrames = ArrayList<EncodedWebpFrame>(selectedIndices.size)
                        var estimatedSize = 12L + 18L + 14L // RIFF header + VP8X + ANIM
                        var abortedEarly = false

                        for (frameIndex in selectedIndices) {
                            currentCoroutineContext().ensureActive()

                            val key = frameIndex to quality
                            val encoded = frameCache[key] ?: encodePngFrameToWebpPayload(
                                frameFiles[frameIndex],
                                quality
                            )?.also { frameCache[key] = it }
                                ?: return@withContext Result.failure(
                                    IllegalStateException("No se pudo codificar el fotograma en formato WebP.")
                                )

                            encodedFrames.add(encoded)
                            estimatedSize += 8L + 16L + encoded.payloadBytes.size.toLong()
                            if (estimatedSize > MAX_FILE_SIZE_BYTES) {
                                abortedEarly = true
                                break
                            }
                        }

                        if (!abortedEarly) {
                            if (outputFile.exists()) {
                                outputFile.delete()
                            }
                            writeAnimatedWebp(
                                outputFile = outputFile,
                                frameDurationMs = frameDurationMs,
                                frames = encodedFrames,
                            )
                            if (outputFile.exists() && outputFile.length() in 1..MAX_FILE_SIZE_BYTES) {
                                return@withContext Result.success(outputFile)
                            }
                        }
                    }
                }
            }

            if (outputFile.exists()) {
                outputFile.delete()
            }
            Result.failure(IllegalStateException("No se pudo reducir el tamaño del sticker por debajo de 500 KB."))
        } catch (e: CancellationException) {
            if (outputFile.exists()) {
                outputFile.delete()
            }
            throw e
        } catch (e: Exception) {
            if (outputFile.exists()) {
                outputFile.delete()
            }
            Result.failure(IllegalStateException("Error al convertir el sticker: ${e.message ?: "error desconocido"}", e))
        } finally {
            framesDir.deleteRecursively()
        }
    }

    private fun selectFrameIndices(totalSourceFrames: Int, targetFps: Int): List<Int> {
        if (totalSourceFrames <= 0) return emptyList()
        if (targetFps >= EXTRACT_FPS) {
            return (0 until totalSourceFrames).toList()
        }

        val targetCount = ((totalSourceFrames.toDouble() * targetFps) / EXTRACT_FPS)
            .roundToInt()
            .coerceAtLeast(1)

        if (targetCount == 1) return listOf(0)

        val indices = ArrayList<Int>(targetCount)
        var lastIndex = -1
        for (i in 0 until targetCount) {
            val mapped = ((i.toDouble() * totalSourceFrames) / targetCount)
                .toInt()
                .coerceIn(0, totalSourceFrames - 1)
            if (mapped != lastIndex) {
                indices.add(mapped)
                lastIndex = mapped
            }
        }
        return indices
    }

    private fun encodeSingleFrameWebp(pngFile: File, outputFile: File): Result<File> {
        val bitmap = BitmapFactory.decodeFile(pngFile.absolutePath)
            ?: return Result.failure(IllegalStateException("No se pudo decodificar la imagen generada."))
        try {
            val qualityList = listOf(85, 70, 55, 40, 25, 10)
            for (quality in qualityList) {
                if (outputFile.exists()) {
                    outputFile.delete()
                }
                FileOutputStream(outputFile).use { out ->
                    bitmap.compress(webpLossyFormat(), quality, out)
                    out.flush()
                }
                if (outputFile.exists() && outputFile.length() in 1..MAX_FILE_SIZE_BYTES) {
                    return Result.success(outputFile)
                }
            }
            if (outputFile.exists()) {
                outputFile.delete()
            }
            return Result.failure(IllegalStateException("No se pudo reducir el tamaño del sticker por debajo de 500 KB."))
        } finally {
            bitmap.recycle()
        }
    }

    private fun encodePngFrameToWebpPayload(pngFile: File, quality: Int): EncodedWebpFrame? {
        val bitmap = BitmapFactory.decodeFile(pngFile.absolutePath) ?: return null
        return try {
            val baos = ByteArrayOutputStream()
            val compressed = bitmap.compress(webpLossyFormat(), quality, baos)
            if (!compressed) return null
            extractWebpPayloadChunks(baos.toByteArray())
        } finally {
            bitmap.recycle()
        }
    }

    private fun webpLossyFormat(): Bitmap.CompressFormat {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
    }

    private fun extractWebpPayloadChunks(singleFrameWebp: ByteArray): EncodedWebpFrame? {
        if (singleFrameWebp.size < 12) return null
        if (String(singleFrameWebp, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(singleFrameWebp, 8, 4, Charsets.US_ASCII) != "WEBP"
        ) {
            return null
        }

        val payloadOut = ByteArrayOutputStream()
        var hasAlpha = false
        var offset = 12

        while (offset + 8 <= singleFrameWebp.size) {
            val fourCc = String(singleFrameWebp, offset, 4, Charsets.US_ASCII)
            val chunkSize = readUInt32LE(singleFrameWebp, offset + 4)
            if (chunkSize < 0) break

            val chunkDataEnd = offset + 8 + chunkSize
            if (chunkDataEnd > singleFrameWebp.size) break

            val hasPadInInput = (chunkSize and 1) == 1 && chunkDataEnd < singleFrameWebp.size
            val nextOffset = chunkDataEnd + if (hasPadInInput) 1 else 0

            if (fourCc == "ALPH" || fourCc == "VP8 " || fourCc == "VP8L") {
                if (fourCc == "ALPH" || fourCc == "VP8L") {
                    hasAlpha = true
                }
                payloadOut.write(singleFrameWebp, offset, chunkDataEnd - offset)
                if ((chunkSize and 1) == 1) {
                    payloadOut.write(0)
                }
            }

            offset = nextOffset
        }

        val payload = payloadOut.toByteArray()
        if (payload.isEmpty()) return null
        return EncodedWebpFrame(payloadBytes = payload, hasAlpha = hasAlpha)
    }

    private fun writeAnimatedWebp(
        outputFile: File,
        frameDurationMs: Int,
        frames: List<EncodedWebpFrame>,
    ) {
        val anyAlpha = frames.any { it.hasAlpha }
        val vp8xFlags = if (anyAlpha) 0x12 else 0x02 // Alpha (0x10) + Animation (0x02)

        var totalRiffPayloadSize = 4 + 18 + 14 // "WEBP" + VP8X + ANIM
        for (frame in frames) {
            totalRiffPayloadSize += 8 + 16 + frame.payloadBytes.size
        }

        FileOutputStream(outputFile).use { out ->
            // RIFF header
            out.writeAscii("RIFF")
            out.writeUInt32LE(totalRiffPayloadSize)
            out.writeAscii("WEBP")

            // VP8X chunk (10 bytes payload)
            out.writeAscii("VP8X")
            out.writeUInt32LE(10)
            out.writeUInt32LE(vp8xFlags)
            out.writeUInt24LE(STICKER_SIZE_PX - 1)
            out.writeUInt24LE(STICKER_SIZE_PX - 1)

            // ANIM chunk (6 bytes payload)
            out.writeAscii("ANIM")
            out.writeUInt32LE(6)
            out.writeUInt32LE(0x00000000) // Fondo transparente BGRA
            out.writeUInt16LE(0) // Bucle infinito

            // ANMF chunks
            for (frame in frames) {
                val anmfSize = 16 + frame.payloadBytes.size
                out.writeAscii("ANMF")
                out.writeUInt32LE(anmfSize)
                out.writeUInt24LE(0) // Frame X / 2
                out.writeUInt24LE(0) // Frame Y / 2
                out.writeUInt24LE(STICKER_SIZE_PX - 1)
                out.writeUInt24LE(STICKER_SIZE_PX - 1)
                out.writeUInt24LE(frameDurationMs)
                out.write(0x01) // Dispose to background; replace the full frame without blending.
                out.write(frame.payloadBytes)
            }
            out.flush()
        }
    }

    private fun readUInt32LE(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun OutputStream.writeAscii(text: String) {
        write(text.toByteArray(Charsets.US_ASCII))
    }

    private fun OutputStream.writeUInt16LE(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
    }

    private fun OutputStream.writeUInt24LE(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
        write((value ushr 16) and 0xFF)
    }

    private fun OutputStream.writeUInt32LE(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
        write((value ushr 16) and 0xFF)
        write((value ushr 24) and 0xFF)
    }

    /**
     * Genera un ícono de bandeja PNG de 96x96 px (máx 50 KB) a partir del primer frame del sticker.
     * Por defecto se guarda dentro de cacheDir/stickers/.
     */
    suspend fun generateTrayIcon(
        context: Context,
        inputFile: File,
        outputFile: File = createUniqueStickerFile(context, "_tray.png"),
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!inputFile.exists()) {
            return@withContext Result.failure(
                IllegalArgumentException("El archivo de entrada no existe: ${inputFile.absolutePath}")
            )
        }

        if (outputFile.exists()) {
            outputFile.delete()
        }

        val filterGraph = "scale=96:96:force_original_aspect_ratio=decrease,pad=96:96:(96-iw)/2:(96-ih)/2:color=0x00000000"

        val cmd = arrayOf(
            "ffmpeg",
            "-y",
            "-ss", "0",
            "-i", inputFile.absolutePath,
            "-vframes", "1",
            "-filter:v", filterGraph,
            outputFile.absolutePath
        )

        val exitCode = ffmpegMutex.withLock {
            RxFFmpegInvoke.getInstance().runFFmpegCmd(cmd)
        }

        if (exitCode == 0 && outputFile.exists()) {
            val fileSize = outputFile.length()
            if (fileSize in 1..MAX_TRAY_SIZE_BYTES) {
                return@withContext Result.success(outputFile)
            } else {
                return@withContext Result.failure(
                    IllegalStateException("El ícono de bandeja supera los 50 KB ($fileSize bytes).")
                )
            }
        }

        Result.failure(IllegalStateException("Error al generar el ícono de bandeja con FFmpeg (exitCode=$exitCode)."))
    }

    /**
     * Comprueba si un archivo WebP contiene animación (chunk ANIM).
     */
    fun isAnimatedWebp(file: File): Boolean {
        return try {
            val bytes = file.inputStream().use { input ->
                val buf = ByteArray(128)
                val read = input.read(buf)
                if (read <= 0) return false
                buf.copyOf(read)
            }
            val header = String(bytes, Charsets.US_ASCII)
            header.contains("ANIM")
        } catch (_: Exception) {
            false
        }
    }

    /** Actualiza el paquete puente en WhatsApp Business para enviar stickers desde su panel. */
    fun sendStickerToWhatsApp(
        context: Context,
        file: File,
        trayIconFile: File? = null,
        addPackLauncher: ActivityResultLauncher<Intent>,
    ) {
        try {
            if (!file.exists()) {
                Toast.makeText(context, "El archivo del sticker ya no existe. Vuelve a convertirlo.", Toast.LENGTH_LONG).show()
                return
            }

            val whatsappBusinessPackage = "com.whatsapp.w4b"
            @Suppress("DEPRECATION")
            val businessInstalled = try {
                context.packageManager.getPackageInfo(whatsappBusinessPackage, 0)
                true
            } catch (_: Exception) {
                false
            }
            if (!businessInstalled) {
                Toast.makeText(
                    context,
                    "No se encontró WhatsApp Business. Instálalo para usar el paquete de stickers.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            val isAnimated = isAnimatedWebp(file)
            val (packId, packName) = StickerPackContentProvider.prepareStickerPack(
                context = context,
                stickerFile = file,
                trayIconFile = trayIconFile,
                isAnimated = isAnimated,
            )
            val authority = StickerPackContentProvider.getAuthority(context)

            val intent = Intent("com.whatsapp.intent.action.ENABLE_STICKER_PACK").apply {
                putExtra("sticker_pack_id", packId)
                putExtra("sticker_pack_authority", authority)
                putExtra("sticker_pack_name", packName)
            }

            val inWhatsAppBusiness = isStickerPackWhitelisted(context, whatsappBusinessPackage, authority, packId)

            if (inWhatsAppBusiness == true) {
                Toast.makeText(
                    context,
                    "Paquete actualizado en WhatsApp Business. Abre su panel de stickers para enviar el más reciente.",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                launchPackInTarget(context, intent, whatsappBusinessPackage, addPackLauncher)
            }
        } catch (e: ActivityNotFoundException) {
            Log.e(TAG, "No se encontró WhatsApp para agregar el paquete", e)
            Toast.makeText(
                context,
                "Instala o actualiza WhatsApp o WhatsApp Business para agregar el paquete.",
                Toast.LENGTH_LONG
            ).show()
        } catch (e: SecurityException) {
            Log.e(TAG, "WhatsApp no tiene acceso al proveedor de stickers", e)
            Toast.makeText(
                context,
                "WhatsApp no pudo leer el paquete. Reinstala GifSticker y vuelve a intentar.",
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Log.e(TAG, "Error al abrir el paquete de stickers", e)
            Toast.makeText(
                context,
                "No se pudo preparar el paquete de stickers: ${e.localizedMessage ?: "error desconocido"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun launchPackInTarget(
        context: Context,
        intent: Intent,
        packageName: String,
        addPackLauncher: ActivityResultLauncher<Intent>,
    ) {
        Log.i(TAG, "Abriendo el flujo oficial para agregar el paquete en $packageName")
        Toast.makeText(context, "Abriendo ${if (packageName == "com.whatsapp.w4b") "WhatsApp Business" else "WhatsApp"}…", Toast.LENGTH_LONG).show()
        intent.setPackage(packageName)
        addPackLauncher.launch(intent)
    }

    private fun isStickerPackWhitelisted(
        context: Context,
        whatsappPackage: String,
        authority: String,
        packId: String,
    ): Boolean? {
        val whitelistUri = Uri.Builder()
            .scheme(ContentResolver.SCHEME_CONTENT)
            .authority("$whatsappPackage.provider.sticker_whitelist_check")
            .appendPath("is_whitelisted")
            .appendQueryParameter("authority", "'$authority'")
            .appendQueryParameter("identifier", "'$packId'")
            .build()

        return try {
            context.contentResolver.query(whitelistUri, null, null, null, null)?.use { cursor ->
                val resultColumn = cursor.getColumnIndex("result")
                if (cursor.moveToFirst() && resultColumn >= 0) cursor.getInt(resultColumn) == 1 else null
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo consultar si $whatsappPackage ya tiene el paquete", e)
            null
        }
    }

    /**
     * Comparte el sticker WebP usando el selector del sistema (Intent chooser).
     */
    fun shareStickerGeneric(context: Context, file: File) {
        val authority = "${context.packageName}.fileprovider"
        val contentUri: Uri = try {
            FileProvider.getUriForFile(context, authority, file)
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(context, "Error al obtener URI del archivo.", Toast.LENGTH_SHORT).show()
            return
        }

        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/webp"
            putExtra(Intent.EXTRA_STREAM, contentUri as Parcelable)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        val chooserIntent = Intent.createChooser(intent, "Compartir sticker")
        context.startActivity(chooserIntent)
    }

    private const val TAG = "GifSticker"
}
