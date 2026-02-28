package app.marlboroadvance.mpvex.ui.preferences

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Error
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.marlboroadvance.mpvex.preferences.SttPreferences
import app.marlboroadvance.mpvex.preferences.preference.collectAsState
import app.marlboroadvance.mpvex.presentation.Screen
import app.marlboroadvance.mpvex.stt.SttDownloadManager
import app.marlboroadvance.mpvex.stt.SttModel
import app.marlboroadvance.mpvex.stt.SttModels
import app.marlboroadvance.mpvex.ui.utils.LocalBackStack
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import org.koin.compose.koinInject

@Serializable
object SttPreferencesScreen : Screen {
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Content() {
        val backstack = LocalBackStack.current
        val preferences = koinInject<SttPreferences>()
        val downloadManager = koinInject<SttDownloadManager>()
        val scope = rememberCoroutineScope()

        val selectedModelId by preferences.selectedModelId.collectAsState()
        val downloadedModelsPref by preferences.downloadedModels.collectAsState()
        val isDownloading by downloadManager.isDownloading.collectAsState()
        val downloadProgress by downloadManager.downloadProgress.collectAsState()
        val downloadErrors by downloadManager.downloadErrors.collectAsState()
        
        // Check which models actually have files (not just preferences)
        val actuallyDownloadedModels = remember(downloadedModelsPref) {
            downloadedModelsPref.filter { downloadManager.isModelDownloaded(it) }.toSet()
        }
        
        // Clean up preferences that don't have actual files
        LaunchedEffect(actuallyDownloadedModels) {
            if (actuallyDownloadedModels != downloadedModelsPref) {
                preferences.downloadedModels.set(actuallyDownloadedModels)
                // If selected model was removed, reset it
                if (selectedModelId.isNotBlank() && !actuallyDownloadedModels.contains(selectedModelId)) {
                    preferences.selectedModelId.set("")
                }
            }
        }
        
        // Snackbar for showing errors
        val snackbarHostState = remember { SnackbarHostState() }

        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = "STT Model Management",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = backstack::removeLastOrNull) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = null)
                        }
                    }
                )
            }
        ) { padding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Show error if any
                val currentError = downloadErrors.values.firstOrNull()
                if (currentError != null) {
                    item {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Default.Error,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Download failed: $currentError",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                        }
                    }
                }

                // Downloaded Models Section
                val downloadedList = SttModels.ALL.filter { actuallyDownloadedModels.contains(it.id) }
                if (downloadedList.isNotEmpty()) {
                    item {
                        SectionHeader("Downloaded Models (${downloadedList.size})")
                    }
                    items(downloadedList) { model ->
                        SttModelCard(
                            model = model,
                            isActive = selectedModelId == model.id,
                            isDownloaded = true,
                            isDownloading = false,
                            progress = 0f,
                            error = null,
                            onSelect = { preferences.selectedModelId.set(model.id) },
                            onDelete = { downloadManager.deleteModel(model.id) },
                            onDownload = {}
                        )
                    }
                }

                // Available to Download Section
                val availableList = SttModels.ALL.filter { !actuallyDownloadedModels.contains(it.id) }
                if (availableList.isNotEmpty()) {
                    item {
                        SectionHeader("Available to Download (${availableList.size})")
                    }
                    items(availableList) { model ->
                        val downloading = isDownloading.contains(model.id)
                        val progress = downloadProgress[model.id] ?: 0f
                        val error = downloadErrors[model.id]
                        
                        SttModelCard(
                            model = model,
                            isActive = false,
                            isDownloaded = false,
                            isDownloading = downloading,
                            progress = progress,
                            error = error,
                            onSelect = {},
                            onDelete = {},
                            onDownload = {
                                scope.launch {
                                    val result = downloadManager.downloadModel(model)
                                    if (result.isFailure) {
                                        snackbarHostState.showSnackbar(
                                            message = "Download failed: ${result.exceptionOrNull()?.message}",
                                            duration = SnackbarDuration.Long
                                        )
                                    } else {
                                        snackbarHostState.showSnackbar(
                                            message = "${model.name} downloaded successfully!",
                                            duration = SnackbarDuration.Short
                                        )
                                    }
                                }
                            }
                        )
                    }
                }
                
                // Info section
                item {
                    Spacer(modifier = Modifier.height(16.dp))
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = "About STT Models",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Speech-to-Text models are used to automatically generate subtitles from video audio. " +
                                       "Download a model to enable automatic subtitle generation. " +
                                       "The Zipformer model is recommended for English content and works offline.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                }
                
                item { Spacer(modifier = Modifier.height(32.dp)) }
            }
        }
    }

    @Composable
    private fun SectionHeader(title: String) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 8.dp)
        )
    }

    @Composable
    private fun SttModelCard(
        model: SttModel,
        isActive: Boolean,
        isDownloaded: Boolean,
        isDownloading: Boolean,
        progress: Float,
        error: String?,
        onSelect: () -> Unit,
        onDelete: () -> Unit,
        onDownload: () -> Unit
    ) {
        val cardColor = if (isActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f) 
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        val borderColor = if (isActive) MaterialTheme.colorScheme.primary else Color.Transparent

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .clickable(enabled = isDownloaded) { onSelect() },
            color = cardColor,
            shape = RoundedCornerShape(16.dp),
            border = if (isActive) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null
        ) {
            Box(modifier = Modifier.padding(16.dp)) {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = model.name,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold
                            )
                            if (isActive) {
                                Spacer(modifier = Modifier.width(8.dp))
                                SuggestionChip(
                                    onClick = {},
                                    label = { Text("Active") },
                                    icon = { Icon(Icons.Default.CheckCircle, null, Modifier.size(16.dp)) },
                                    colors = SuggestionChipDefaults.suggestionChipColors(
                                        containerColor = MaterialTheme.colorScheme.primary,
                                        labelColor = MaterialTheme.colorScheme.onPrimary,
                                        iconContentColor = MaterialTheme.colorScheme.onPrimary
                                    )
                                )
                            }
                        }
                        
                        // Action Icons
                        if (isDownloaded) {
                            IconButton(onClick = onDelete) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete", tint = MaterialTheme.colorScheme.error)
                            }
                        } else if (!isDownloading) {
                            IconButton(onClick = onDownload) {
                                Icon(Icons.Default.Download, contentDescription = "Download", tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }

                    Text(
                        text = model.description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    
                    // Show error if present
                    if (error != null) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Error: $error",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    
                    Spacer(modifier = Modifier.height(12.dp))
                    
                    // Metrics Row (Accuracy & Speed)
                    Row(modifier = Modifier.fillMaxWidth()) {
                        MetricIndicator(label = "Accuracy", value = model.accuracy, modifier = Modifier.weight(1f))
                        Spacer(modifier = Modifier.width(16.dp))
                        MetricIndicator(label = "Speed", value = model.speed, modifier = Modifier.weight(1f))
                    }
                    
                    Spacer(modifier = Modifier.height(12.dp))
                    
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Language, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.outline)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (model.languages.size > 2) "Multi-language" else model.languages.joinToString(", ").uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        Text(
                            text = "${model.sizeMb} MB",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (isDownloading) {
                        Spacer(modifier = Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth(),
                            trackColor = MaterialTheme.colorScheme.surface,
                        )
                        Text(
                            text = "${(progress * 100).toInt()}%",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.align(Alignment.End)
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun MetricIndicator(label: String, value: Float, modifier: Modifier = Modifier) {
        Column(modifier = modifier) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline
            )
            Spacer(modifier = Modifier.height(2.dp))
            LinearProgressIndicator(
                progress = { value },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp)),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surface,
            )
            Text(
                text = "${(value * 100).toInt()}%",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold
            )
        }
    }
}
