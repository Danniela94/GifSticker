package com.danny.gifsticker

import android.content.Context
import android.content.Intent
import android.app.Activity
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder
import com.danny.gifsticker.ui.theme.GifStickerTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

sealed interface UiState {
    object Idle : UiState
    data class Downloading(val url: String) : UiState
    data class Processing(val fileName: String, val detectedUrl: String? = null) : UiState
    data class Success(val stickerFile: File, val trayFile: File?, val sizeKb: Long) : UiState
    data class Error(val message: String, val detectedUrl: String? = null) : UiState
}

sealed interface ShareInput {
    data class LocalFile(
        val file: File,
        val requestId: String = UUID.randomUUID().toString(),
    ) : ShareInput

    data class RemoteUrl(
        val url: String,
        val requestId: String = UUID.randomUUID().toString(),
    ) : ShareInput
}

private val HTTP_URL_REGEX = Regex("""https?://[^\s<>"{}|\\^`\[\]]+""", RegexOption.IGNORE_CASE)

private fun extractFirstHttpUrl(text: String?): String? {
    if (text.isNullOrBlank()) return null
    val match = HTTP_URL_REGEX.find(text) ?: return null
    var url = match.value.trimEnd('.', ',', ';', ':', '!', '?')
    while (url.endsWith(')') && (url.count { it == '(' } < url.count { it == ')' })) {
        url = url.dropLast(1).trimEnd('.', ',', ';', ':', '!', '?')
    }
    return url
}

class MainActivity : ComponentActivity() {

    private var pendingInputState by mutableStateOf<ShareInput?>(null)
    private var startupCleanupJob: Job? = null
    private var copyJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        startupCleanupJob = lifecycleScope.launch(Dispatchers.IO) {
            LinkResolver.cleanDownloadsCache(this@MainActivity)
            cleanLegacySharedTempFiles(this@MainActivity)
            StickerConverter.cleanOldStickersCache(this@MainActivity)
        }

        handleIntent(intent)

        setContent {
            GifStickerTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    MainScreen(
                        pendingInput = pendingInputState,
                        startupCleanupJob = startupCleanupJob,
                        onFileSelected = { file ->
                            pendingInputState = ShareInput.LocalFile(file)
                        },
                        onLinkSubmitted = { url ->
                            pendingInputState = ShareInput.RemoteUrl(url)
                        },
                        onClearInput = {
                            pendingInputState = null
                        },
                        modifier = Modifier.padding(innerPadding),
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            if (intent.type?.startsWith("text/plain") == true) {
                copyJob?.cancel()
                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                val extractedUrl = extractFirstHttpUrl(sharedText)
                if (extractedUrl != null) {
                    pendingInputState = ShareInput.RemoteUrl(extractedUrl)
                } else {
                    Toast.makeText(
                        this,
                        "No se encontró ninguna URL http/https en el texto compartido.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } else {
                val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                if (uri != null) {
                    copyJob?.cancel()
                    copyJob = lifecycleScope.launch {
                        startupCleanupJob?.join()
                        val file = copyUriToCache(this@MainActivity, uri)
                        if (file != null) {
                            pendingInputState = ShareInput.LocalFile(file)
                        } else {
                            Toast.makeText(
                                this@MainActivity,
                                "No se pudo leer el archivo compartido.",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        }
    }
}

private fun cleanLegacySharedTempFiles(context: Context) {
    try {
        context.cacheDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith("shared_media")) {
                file.delete()
            }
        }
    } catch (e: Exception) {
        e.printStackTrace()
    }
}

private suspend fun copyUriToCache(context: Context, uri: Uri): File? = withContext(Dispatchers.IO) {
    var tempFile: File? = null
    var completed = false
    try {
        val contentResolver = context.contentResolver
        var displayName: String? = null

        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex != -1) {
                    displayName = cursor.getString(nameIndex)
                }
            }
        }

        val mimeType = contentResolver.getType(uri)
        val extension = when {
            mimeType == "image/gif" -> ".gif"
            mimeType == "image/webp" -> ".webp"
            mimeType?.startsWith("video/") == true -> {
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
                if (ext != null) ".$ext" else ".mp4"
            }
            else -> {
                val path = uri.path.orEmpty()
                when {
                    path.endsWith(".gif", ignoreCase = true) -> ".gif"
                    path.endsWith(".webp", ignoreCase = true) -> ".webp"
                    path.endsWith(".mp4", ignoreCase = true) -> ".mp4"
                    path.endsWith(".webm", ignoreCase = true) -> ".webm"
                    else -> ".tmp"
                }
            }
        }

        val prefix = displayName
            ?.substringBeforeLast('.')
            ?.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            ?.takeIf { it.isNotBlank() }
            ?: "shared_media"

        val downloadsDir = LinkResolver.getDownloadsDir(context)
        val createdFile = File.createTempFile(prefix, extension, downloadsDir)
        tempFile = createdFile

        val inputStream = contentResolver.openInputStream(uri) ?: return@withContext null
        inputStream.use { input ->
            FileOutputStream(createdFile).use { output ->
                input.copyTo(output)
                output.flush()
            }
        }

        if (createdFile.length() <= 0L) {
            return@withContext null
        }

        completed = true
        createdFile
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e.printStackTrace()
        null
    } finally {
        if (!completed) {
            tempFile?.let { file ->
                if (file.exists()) {
                    file.delete()
                }
            }
        }
    }
}

private suspend fun convertTemporaryFileToSticker(
    context: Context,
    sourceFile: File,
    detectedUrl: String? = null
): UiState {
    return try {
        val stickerResult = StickerConverter.convertToWebpSticker(context, sourceFile)
        if (stickerResult.isSuccess) {
            val stickerFile = stickerResult.getOrThrow()
            val sizeKb = stickerFile.length() / 1024
            val trayFile = StickerConverter.generateTrayIcon(context, sourceFile).getOrNull()
            UiState.Success(stickerFile, trayFile, sizeKb)
        } else {
            val error = stickerResult.exceptionOrNull()?.message
                ?: "Ocurrió un error desconocido durante la conversión."
            UiState.Error(error, detectedUrl = detectedUrl)
        }
    } finally {
        if (sourceFile.exists()) {
            sourceFile.delete()
        }
    }
}

@Composable
fun MainScreen(
    pendingInput: ShareInput?,
    startupCleanupJob: Job?,
    onFileSelected: (File) -> Unit,
    onLinkSubmitted: (String) -> Unit,
    onClearInput: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val linkResolver = remember { LinkResolver() }
    var uiState by remember { mutableStateOf<UiState>(UiState.Idle) }
    var linkText by remember { mutableStateOf("") }

    val addPackLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val validationError = result.data?.getStringExtra("validation_error")
        when {
            !validationError.isNullOrBlank() -> Toast.makeText(
                context,
                "WhatsApp rechazó el paquete: $validationError",
                Toast.LENGTH_LONG
            ).show()
            result.resultCode == Activity.RESULT_OK -> Toast.makeText(
                context,
                "Paquete agregado. Ya puedes usarlo desde el panel de stickers.",
                Toast.LENGTH_LONG
            ).show()
            else -> Toast.makeText(
                context,
                "WhatsApp cerró la confirmación sin agregar el paquete. Revisa su aviso e inténtalo otra vez.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    val imageLoader = remember(context) {
        ImageLoader.Builder(context)
            .components {
                if (Build.VERSION.SDK_INT >= 28) {
                    add(ImageDecoderDecoder.Factory())
                } else {
                    add(GifDecoder.Factory())
                }
            }
            .build()
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch {
                startupCleanupJob?.join()
                val file = copyUriToCache(context, uri)
                if (file != null) {
                    onFileSelected(file)
                } else {
                    Toast.makeText(
                        context,
                        "No se pudo copiar el archivo seleccionado.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    LaunchedEffect(pendingInput) {
        when (pendingInput) {
            null -> {
                uiState = UiState.Idle
            }

            is ShareInput.LocalFile -> {
                val sourceFile = pendingInput.file
                if (!sourceFile.exists()) {
                    return@LaunchedEffect
                }
                uiState = UiState.Processing(sourceFile.name)
                uiState = convertTemporaryFileToSticker(context, sourceFile)
            }

            is ShareInput.RemoteUrl -> {
                uiState = UiState.Downloading(pendingInput.url)
                startupCleanupJob?.join()

                val downloadResult = linkResolver.resolveAndDownload(context, pendingInput.url)
                if (downloadResult.isSuccess) {
                    val downloadedFile = downloadResult.getOrThrow()
                    uiState = UiState.Processing(
                        fileName = downloadedFile.name,
                        detectedUrl = pendingInput.url
                    )
                    uiState = convertTemporaryFileToSticker(
                        context = context,
                        sourceFile = downloadedFile,
                        detectedUrl = pendingInput.url
                    )
                } else {
                    val errorMessage = downloadResult.exceptionOrNull()?.message
                        ?: "No se pudo descargar el archivo desde el enlace."
                    uiState = UiState.Error(
                        message = errorMessage,
                        detectedUrl = pendingInput.url
                    )
                }
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "GifSticker",
            style = MaterialTheme.typography.headlineLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary
        )

        Spacer(modifier = Modifier.height(32.dp))

        when (val state = uiState) {
            is UiState.Idle -> {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "Convierte tus GIFs y videos cortos en stickers animados para WhatsApp",
                            style = MaterialTheme.typography.bodyLarge,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Puedes seleccionar un archivo desde la app o compartir un GIF, video o enlace directamente desde otra app eligiendo 'Compartir' -> GifSticker.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                Spacer(modifier = Modifier.height(32.dp))

                Button(
                    onClick = {
                        photoPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(text = "Elegir GIF o video")
                }

                Spacer(modifier = Modifier.height(16.dp))

                OutlinedTextField(
                    value = linkText,
                    onValueChange = { linkText = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Enlace a un GIF o video") },
                    placeholder = { Text("https://x.com/...") },
                    singleLine = true,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = KeyboardType.Uri
                    ),
                )

                Spacer(modifier = Modifier.height(8.dp))

                OutlinedButton(
                    onClick = {
                        val url = extractFirstHttpUrl(linkText)
                        if (url != null) {
                            onLinkSubmitted(url)
                        } else {
                            Toast.makeText(
                                context,
                                "Pega un enlace http o https válido.",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = linkText.isNotBlank(),
                ) {
                    Text("Convertir enlace")
                }
            }

            is UiState.Downloading -> {
                CircularProgressIndicator(modifier = Modifier.size(56.dp))
                Spacer(modifier = Modifier.height(24.dp))
                Text(
                    text = "Descargando multimedia del enlace...",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(12.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "URL detectada",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = state.url,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
                TextButton(
                    onClick = {
                        onClearInput()
                    }
                ) {
                    Text(text = "Cancelar")
                }
            }

            is UiState.Processing -> {
                CircularProgressIndicator(modifier = Modifier.size(56.dp))
                Spacer(modifier = Modifier.height(24.dp))
                Text(
                    text = "Convirtiendo a sticker de WhatsApp...",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = state.detectedUrl ?: state.fileName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "Optimizando tamaño (<500 KB) y dimensiones (512x512)...",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                    textAlign = TextAlign.Center
                )
            }

            is UiState.Success -> {
                Text(
                    text = "¡Sticker listo!",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )

                Spacer(modifier = Modifier.height(20.dp))

                Box(
                    modifier = Modifier
                        .size(240.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .border(
                            width = 2.dp,
                            color = MaterialTheme.colorScheme.outlineVariant,
                            shape = RoundedCornerShape(16.dp)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    AsyncImage(
                        model = state.stickerFile,
                        contentDescription = "Vista previa del sticker WebP",
                        imageLoader = imageLoader,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = "Tamaño: ${state.sizeKb} KB",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = "El sticker se guarda en tu paquete puente. Después de agregarlo a WhatsApp Business, podrás enviar los stickers recientes desde su panel.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(28.dp))

                Button(
                    onClick = {
                        StickerConverter.sendStickerToWhatsApp(
                            context,
                            state.stickerFile,
                            state.trayFile,
                            addPackLauncher,
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(text = "Actualizar paquete en WhatsApp Business")
                }

                Spacer(modifier = Modifier.height(12.dp))

                TextButton(
                    onClick = {
                        onClearInput()
                    }
                ) {
                    Text(text = "Elegir otro archivo")
                }
            }

            is UiState.Error -> {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "No se pudo procesar",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = state.message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            textAlign = TextAlign.Center
                        )
                        if (!state.detectedUrl.isNullOrBlank()) {
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = "URL detectada: ${state.detectedUrl}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))

                Button(
                    onClick = {
                        onClearInput()
                        photoPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(text = "Intentar con otro archivo")
                }

                Spacer(modifier = Modifier.height(12.dp))

                TextButton(
                    onClick = {
                        onClearInput()
                    }
                ) {
                    Text(text = "Volver")
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
fun MainScreenPreview() {
    GifStickerTheme {
        MainScreen(
            pendingInput = null,
            startupCleanupJob = null,
            onFileSelected = {},
            onLinkSubmitted = {},
            onClearInput = {}
        )
    }
}
