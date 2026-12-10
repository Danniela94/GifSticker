package com.danny.gifsticker

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

class LinkResolver(
    providedClient: OkHttpClient? = null
) {
    private val client: OkHttpClient by lazy { providedClient ?: createDefaultClient() }

    suspend fun resolveAndDownload(context: Context, url: String): Result<File> =
        withContext(Dispatchers.IO) {
            try {
                val httpUrl = url.trim().toHttpUrlOrNull()
                    ?: return@withContext Result.failure(
                        IllegalArgumentException("El enlace proporcionado no es una URL válida.")
                    )

                if (isTwitterOrXHost(httpUrl.host)) {
                    return@withContext resolveTwitterOrX(context, httpUrl)
                }

                resolveGeneralUrl(context, httpUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(mapException(e))
            }
        }

    private suspend fun resolveGeneralUrl(context: Context, httpUrl: HttpUrl): Result<File> {
        executeCancellable(buildMobileRequest(httpUrl)).use { response ->
            if (!response.isSuccessful) {
                return Result.failure(
                    IOException("No se pudo acceder al enlace (error HTTP ${response.code}).")
                )
            }

            val finalUrl = response.request.url
            if (isTwitterOrXHost(finalUrl.host)) {
                response.close()
                return resolveTwitterOrX(context, finalUrl)
            }

            val contentType = extractMimeType(response)

            if (isSupportedDirectMedia(contentType, finalUrl)) {
                val extension = extensionFor(contentType, finalUrl)
                return downloadResponseBody(context, response, extension)
            }

            if (isHtmlContentType(contentType)) {
                val html = readHtmlSafely(response)
                response.close()
                return resolveFromHtmlMetaTags(context, html, finalUrl)
            }

            return Result.failure(
                IllegalStateException("Este link no contiene un video o GIF.")
            )
        }
    }

    private suspend fun resolveFromHtmlMetaTags(
        context: Context,
        html: String,
        baseUrl: HttpUrl
    ): Result<File> {
        val candidates = extractOgCandidatesInOrder(html, baseUrl)
        if (candidates.isEmpty()) {
            return Result.failure(
                IllegalStateException("Este link no contiene un video o GIF.")
            )
        }

        for (candidateUrl in candidates) {
            currentCoroutineContext().ensureActive()

            if (hasUnsupportedStaticExtension(candidateUrl)) {
                continue
            }

            try {
                executeCancellable(buildMobileRequest(candidateUrl)).use { response ->
                    if (!response.isSuccessful) {
                        return@use
                    }

                    val contentType = extractMimeType(response)
                    if (isSupportedOgMedia(contentType, response.request.url)) {
                        val extension = extensionFor(contentType, response.request.url)
                        val downloadResult = downloadResponseBody(context, response, extension)
                        if (downloadResult.isSuccess) {
                            return downloadResult
                        }
                        val failure = downloadResult.exceptionOrNull()
                        if (failure is SizeLimitExceededException) {
                            return downloadResult
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                // Intentar con la siguiente metaetiqueta candidata
            }
        }

        return Result.failure(
            IllegalStateException("Este link no contiene un video o GIF.")
        )
    }

    private suspend fun resolveTwitterOrX(context: Context, httpUrl: HttpUrl): Result<File> {
        val tweetId = TWEET_ID_REGEX.find(httpUrl.encodedPath)?.groupValues?.getOrNull(1)
            ?: return Result.failure(
                IllegalArgumentException("No se pudo extraer el ID del tweet desde el enlace.")
            )

        val apiUrl = "https://api.fxtwitter.com/status/$tweetId".toHttpUrlOrNull()
            ?: return Result.failure(IllegalArgumentException("No se pudo consultar la API del tweet."))

        val apiRequest = Request.Builder()
            .url(apiUrl)
            .header("User-Agent", MOBILE_USER_AGENT)
            .header("Accept", "application/json")
            .build()

        val jsonBody = executeCancellable(apiRequest).use { response ->
            if (!response.isSuccessful) {
                return Result.failure(
                    IOException("No se pudo obtener la información del tweet (HTTP ${response.code}).")
                )
            }
            response.body.string()
        }

        val mediaUrl = extractTwitterMediaUrl(jsonBody)
            ?: return Result.failure(
                IllegalStateException("Este link no contiene un video o GIF.")
            )

        val mediaHttpUrl = mediaUrl.toHttpUrlOrNull()
            ?: return Result.failure(
                IllegalStateException("Este link no contiene un video o GIF.")
            )

        executeCancellable(buildMobileRequest(mediaHttpUrl)).use { mediaResponse ->
            if (!mediaResponse.isSuccessful) {
                return Result.failure(
                    IOException("No se pudo descargar el multimedia del tweet (HTTP ${mediaResponse.code}).")
                )
            }

            val contentType = extractMimeType(mediaResponse)
            if (!isSupportedDirectMedia(contentType, mediaResponse.request.url)) {
                return Result.failure(
                    IllegalStateException("Este link no contiene un video o GIF.")
                )
            }

            val extension = extensionFor(contentType, mediaResponse.request.url)
            return downloadResponseBody(context, mediaResponse, extension)
        }
    }

    private suspend fun downloadResponseBody(
        context: Context,
        response: Response,
        extension: String
    ): Result<File> {
        val body = response.body
        val contentLength = body.contentLength()
        if (contentLength > MAX_DOWNLOAD_BYTES) {
            return Result.failure(
                SizeLimitExceededException("El archivo supera el límite permitido de 50 MB.")
            )
        }

        val targetFile = createTempDownloadFile(context, extension)
        var completed = false

        try {
            body.byteStream().use { inputStream ->
                FileOutputStream(targetFile).use { outputStream ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var totalBytes = 0L

                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val bytesRead = inputStream.read(buffer)
                        if (bytesRead == -1) break

                        totalBytes += bytesRead
                        if (totalBytes > MAX_DOWNLOAD_BYTES) {
                            throw SizeLimitExceededException("El archivo supera el límite permitido de 50 MB.")
                        }

                        outputStream.write(buffer, 0, bytesRead)
                    }

                    if (totalBytes <= 0L) {
                        throw IOException("El archivo descargado está vacío.")
                    }
                    outputStream.flush()
                }
            }

            completed = true
            return Result.success(targetFile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(mapException(e))
        } finally {
            if (!completed && targetFile.exists()) {
                targetFile.delete()
            }
        }
    }

    private suspend fun executeCancellable(request: Request): Response {
        val call = client.newCall(request)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                call.cancel()
            }
        }
        return try {
            call.execute()
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun buildMobileRequest(url: HttpUrl): Request {
        return Request.Builder()
            .url(url)
            .header("User-Agent", MOBILE_USER_AGENT)
            .header("Accept", "*/*")
            .build()
    }

    private fun readHtmlSafely(response: Response): String {
        val body = response.body
        val contentLength = body.contentLength()
        if (contentLength > MAX_HTML_BYTES) {
            throw IOException("La página HTML es demasiado grande para analizar.")
        }

        body.byteStream().use { inputStream ->
            val buffer = ByteArray(8192)
            val accumulated = ArrayList<ByteArray>()
            var totalBytes = 0

            while (true) {
                val read = inputStream.read(buffer)
                if (read == -1) break
                totalBytes += read
                if (totalBytes > MAX_HTML_BYTES) {
                    break
                }
                accumulated.add(buffer.copyOf(read))
            }

            val result = ByteArray(totalBytes.coerceAtMost(MAX_HTML_BYTES))
            var offset = 0
            for (chunk in accumulated) {
                val toCopy = minOf(chunk.size, result.size - offset)
                if (toCopy <= 0) break
                System.arraycopy(chunk, 0, result, offset, toCopy)
                offset += toCopy
            }

            val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
            return String(result, 0, offset, charset)
        }
    }

    private fun extractOgCandidatesInOrder(html: String, baseUrl: HttpUrl): List<HttpUrl> {
        val byProperty = linkedMapOf<String, MutableList<HttpUrl>>(
            "og:video" to mutableListOf(),
            "og:video:secure_url" to mutableListOf(),
            "og:image" to mutableListOf()
        )

        for (metaMatch in META_TAG_REGEX.findAll(html)) {
            val tag = metaMatch.value
            val property = (extractMetaAttribute(tag, "property")
                ?: extractMetaAttribute(tag, "name"))
                ?.lowercase(Locale.US)
                ?.trim()
                ?: continue

            if (property !in byProperty.keys) continue

            val rawContent = extractMetaAttribute(tag, "content")
                ?.replace("&amp;", "&")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: continue

            val resolved = baseUrl.resolve(rawContent) ?: continue
            if (resolved.scheme.equals("http", ignoreCase = true) ||
                resolved.scheme.equals("https", ignoreCase = true)
            ) {
                byProperty[property]?.add(resolved)
            }
        }

        val ordered = LinkedHashSet<HttpUrl>()
        byProperty["og:video"]?.let { ordered.addAll(it) }
        byProperty["og:video:secure_url"]?.let { ordered.addAll(it) }
        byProperty["og:image"]?.let { ordered.addAll(it) }
        return ordered.toList()
    }

    private fun extractMetaAttribute(tag: String, attrName: String): String? {
        val pattern = Regex(
            """\b$attrName\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))""",
            RegexOption.IGNORE_CASE
        )
        val match = pattern.find(tag) ?: return null
        return match.groupValues[1].ifEmpty {
            match.groupValues[2].ifEmpty { match.groupValues[3] }
        }.takeIf { it.isNotEmpty() }
    }

    private fun extractTwitterMediaUrl(jsonString: String): String? {
        return try {
            val root = JSONObject(jsonString)
            val tweet = root.optJSONObject("tweet") ?: return null
            val media = tweet.optJSONObject("media") ?: return null

            extractMediaUrlFromArray(media.optJSONArray("videos"), filterVideoOrGif = false)
                ?: extractMediaUrlFromArray(media.optJSONArray("all"), filterVideoOrGif = true)
        } catch (_: Exception) {
            null
        }
    }

    private fun extractMediaUrlFromArray(array: JSONArray?, filterVideoOrGif: Boolean): String? {
        if (array == null) return null

        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val type = item.optString("type").lowercase(Locale.US)
            if (filterVideoOrGif && type !in TWITTER_MEDIA_TYPES) {
                continue
            }

            val directUrl = item.optString("url").trim()
            if (directUrl.isNotEmpty()) {
                return directUrl
            }

            val variants = item.optJSONArray("variants")
            if (variants != null) {
                for (j in 0 until variants.length()) {
                    val variant = variants.optJSONObject(j) ?: continue
                    val variantUrl = variant.optString("url").trim()
                    if (variantUrl.isNotEmpty()) {
                        return variantUrl
                    }
                }
            }
        }
        return null
    }

    private fun extractMimeType(response: Response): String? {
        val header = response.header("Content-Type")
            ?: response.body.contentType()?.toString()
        return header?.substringBefore(';')?.trim()?.lowercase(Locale.US)
    }

    private fun isSupportedDirectMedia(contentType: String?, url: HttpUrl): Boolean {
        if (contentType == "image/gif" || contentType == "image/webp") return true
        if (contentType?.startsWith("video/") == true) return true
        if (contentType == null || contentType == "application/octet-stream") {
            val path = url.encodedPath.lowercase(Locale.US)
            return path.endsWith(".gif") ||
                path.endsWith(".webp") ||
                path.endsWith(".mp4") ||
                path.endsWith(".webm")
        }
        return false
    }

    private fun isSupportedOgMedia(contentType: String?, url: HttpUrl): Boolean {
        if (contentType == "image/gif" || contentType == "image/webp") return true
        if (contentType == "video/mp4" || contentType?.startsWith("video/") == true) return true
        if (contentType == null || contentType == "application/octet-stream") {
            val path = url.encodedPath.lowercase(Locale.US)
            return path.endsWith(".gif") || path.endsWith(".mp4") || path.endsWith(".webp")
        }
        return false
    }

    private fun isHtmlContentType(contentType: String?): Boolean {
        return contentType == "text/html" || contentType == "application/xhtml+xml"
    }

    private fun hasUnsupportedStaticExtension(url: HttpUrl): Boolean {
        val path = url.encodedPath.lowercase(Locale.US)
        return path.endsWith(".jpg") ||
            path.endsWith(".jpeg") ||
            path.endsWith(".png") ||
            path.endsWith(".svg") ||
            path.endsWith(".ico")
    }

    private fun extensionFor(contentType: String?, url: HttpUrl): String {
        return when {
            contentType == "image/gif" -> ".gif"
            contentType == "image/webp" -> ".webp"
            contentType == "video/mp4" -> ".mp4"
            contentType == "video/webm" -> ".webm"
            contentType == "video/quicktime" -> ".mov"
            contentType?.startsWith("video/") == true -> ".mp4"
            else -> {
                val path = url.encodedPath.lowercase(Locale.US)
                when {
                    path.endsWith(".gif") -> ".gif"
                    path.endsWith(".webp") -> ".webp"
                    path.endsWith(".webm") -> ".webm"
                    else -> ".mp4"
                }
            }
        }
    }

    private fun isTwitterOrXHost(host: String): Boolean {
        val normalized = host.lowercase(Locale.US)
        return normalized == "twitter.com" ||
            normalized.endsWith(".twitter.com") ||
            normalized == "x.com" ||
            normalized.endsWith(".x.com")
    }

    private fun mapException(e: Exception): Exception {
        return when (e) {
            is SizeLimitExceededException -> e
            is UnknownHostException,
            is ConnectException,
            is NoRouteToHostException -> IOException("Sin conexión. Verifica tu acceso a internet e intenta nuevamente.", e)
            is SocketTimeoutException -> IOException("Sin conexión o tiempo de espera agotado al descargar el enlace.", e)
            is IllegalArgumentException,
            is IllegalStateException -> e
            is IOException -> {
                if (e.message?.contains("error HTTP", ignoreCase = true) == true ||
                    e.message?.contains("No se pudo", ignoreCase = true) == true
                ) {
                    e
                } else {
                    IOException("Error de red al descargar el archivo: ${e.message ?: "sin conexión"}", e)
                }
            }
            else -> IllegalStateException("No se pudo procesar el enlace: ${e.message ?: "error desconocido"}", e)
        }
    }

    private class SizeLimitExceededException(message: String) : IOException(message)

    companion object {
        private const val DOWNLOADS_DIR_NAME = "downloads"
        private const val MAX_DOWNLOAD_BYTES = 50L * 1024L * 1024L // 50 MB
        private const val MAX_HTML_BYTES = 2 * 1024 * 1024 // 2 MB para análisis de metaetiquetas
        private const val MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private val META_TAG_REGEX = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val TWEET_ID_REGEX = Regex("""/status(?:es)?/(\d+)""", RegexOption.IGNORE_CASE)
        private val TWITTER_MEDIA_TYPES = setOf("video", "gif", "animated_gif")

        private fun createDefaultClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .followRedirects(true)
                .followSslRedirects(true)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .build()
        }

        fun getDownloadsDir(context: Context): File {
            return File(context.cacheDir, DOWNLOADS_DIR_NAME).apply {
                if (!exists()) {
                    mkdirs()
                }
            }
        }

        fun createTempDownloadFile(context: Context, extension: String): File {
            val normalizedExt = if (extension.startsWith('.')) extension else ".$extension"
            val dir = getDownloadsDir(context)
            return File(dir, "dl_${System.currentTimeMillis()}_${UUID.randomUUID()}$normalizedExt")
        }

        fun cleanDownloadsCache(context: Context) {
            try {
                val dir = File(context.cacheDir, DOWNLOADS_DIR_NAME)
                if (dir.exists()) {
                    dir.listFiles()?.forEach { child ->
                        child.deleteRecursively()
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }
}
