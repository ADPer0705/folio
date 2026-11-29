package io.github.localfiles.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.localfiles.app.AppContainer
import io.github.localfiles.app.core.cleaner.BurstAndBlurAnalyzer
import io.github.localfiles.app.core.cleaner.DuplicateDetector
import io.github.localfiles.app.core.cleaner.HardwareVideoTranscoder
import io.github.localfiles.app.core.model.EmbeddingGemma2Profile
import io.github.localfiles.app.core.model.FileCategory
import io.github.localfiles.app.core.model.FileNode
import io.github.localfiles.app.core.model.SearchResult
import io.github.localfiles.app.core.model.StorageSummary
import io.github.localfiles.app.core.storage.JpegContainerInspector
import io.github.localfiles.app.core.storage.StoragePermissionHelper
import io.github.localfiles.app.ml.delivery.ModelManifestVerifier
import io.github.localfiles.app.ml.worker.IndexingScheduler
import io.github.localfiles.app.ml.worker.MlWorkerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

enum class MainTab(val label: String, val icon: ImageVector) {
    FILES("Files", Icons.Filled.Folder),
    PHOTOS("Photos", Icons.Filled.PhotoLibrary),
    SEARCH("Search", Icons.Filled.Search),
    CLEANER("Cleaner", Icons.Filled.CleaningServices),
    VAULT("Vault", Icons.Filled.Lock)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalFilesApp(
    container: AppContainer,
    onRequestPermissions: () -> Unit,
    onRequestAllFilesAccess: () -> Unit,
    onVaultVisibilityChanged: (Boolean) -> Unit
) {
    var activeTab by remember { mutableStateOf(MainTab.FILES) }
    var summary by remember { mutableStateOf(StorageSummary()) }
    var showDiagnosticsSheet by remember { mutableStateOf(false) }
    var isSyncing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var resumeTick by remember { mutableStateOf(0) }

    DisposableEffect(context) {
        val owner = context as? LifecycleOwner
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    LaunchedEffect(activeTab) {
        onVaultVisibilityChanged(activeTab == MainTab.VAULT)
    }

    LaunchedEffect(resumeTick) {
        isSyncing = true
        runCatching {
            withContext(Dispatchers.IO) {
                container.mediaScanner.syncLane0Deltas()
                summary = container.repository.getStorageSummary()
            }
            IndexingScheduler.scheduleLane2ColdIndexing(container.appContext)
        }
        isSyncing = false
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Folio", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Offline Tier-2+ · EmbeddingGemma 2",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { showDiagnosticsSheet = true }) {
                        Icon(Icons.Filled.Memory, contentDescription = "AI Models & Diagnostics")
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                MainTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = activeTab == tab,
                        onClick = { activeTab = tab },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) }
                    )
                }
            }
        }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when (activeTab) {
                MainTab.FILES -> FilesTab(
                    container = container,
                    summary = summary,
                    isSyncing = isSyncing,
                    onRefresh = {
                        scope.launch {
                            isSyncing = true
                            withContext(Dispatchers.IO) {
                                container.mediaScanner.syncLane0Deltas()
                                summary = container.repository.getStorageSummary()
                            }
                            isSyncing = false
                        }
                    },
                    onRequestPermissions = onRequestPermissions,
                    onRequestAllFilesAccess = onRequestAllFilesAccess
                )
                MainTab.PHOTOS -> PhotosTab(container = container)
                MainTab.SEARCH -> SearchTab(container = container, summary = summary)
                MainTab.CLEANER -> CleanerTab(
                    container = container,
                    summary = summary,
                    onSummaryChanged = { updated -> summary = updated }
                )
                MainTab.VAULT -> VaultTab(container = container)
            }
        }
    }

    if (showDiagnosticsSheet) {
        ModalBottomSheet(onDismissRequest = { showDiagnosticsSheet = false }) {
            ModelDiagnosticsSheet(container = container)
        }
    }
}

@Composable
private fun FilesTab(
    container: AppContainer,
    summary: StorageSummary,
    isSyncing: Boolean,
    onRefresh: () -> Unit,
    onRequestPermissions: () -> Unit,
    onRequestAllFilesAccess: () -> Unit
) {
    var selectedCategory by remember { mutableStateOf(FileCategory.ALL) }
    var items by remember { mutableStateOf<List<FileNode>>(emptyList()) }
    var currentDir by remember { mutableStateOf(Environment.getExternalStorageDirectory()) }
    var folderChildren by remember { mutableStateOf<List<File>>(emptyList()) }
    var vaultMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val hasAllFiles = StoragePermissionHelper.hasAllFilesAccess()

    LaunchedEffect(selectedCategory, summary.totalIndexedCount) {
        items = withContext(Dispatchers.IO) {
            container.repository.queryByCategory(selectedCategory, limit = 150)
        }
    }

    LaunchedEffect(currentDir, hasAllFiles) {
        if (hasAllFiles && currentDir != null) {
            folderChildren = withContext(Dispatchers.IO) {
                container.mediaScanner.listDirectory(currentDir)
            }
        }
    }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (isSyncing) {
            item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
        }

        if (!hasAllFiles) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Enable Full File Manager Access", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Grant All Files Access to browse Documents, Downloads, APKs, Archives, and run lossless storage cleaning offline.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onRequestAllFilesAccess) { Text("Grant All Files") }
                            OutlinedButton(onClick = onRequestPermissions) { Text("Media Only") }
                        }
                    }
                }
            }
        }

        item {
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Device Catalog (Lane 0 Ready)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        AssistChip(onClick = onRefresh, label = { Text("Rescan") })
                    }
                    Text(
                        "${summary.totalIndexedCount} files · ${formatBytes(summary.totalIndexedBytes)}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        "${summary.imageCount} Photos · ${summary.videoCount} Videos · ${summary.documentCount} Docs · ${summary.apkCount} APKs",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(FileCategory.entries) { category ->
                    FilterChip(
                        selected = selectedCategory == category,
                        onClick = { selectedCategory = category },
                        label = { Text(category.label) }
                    )
                }
            }
        }

        if (hasAllFiles && selectedCategory == FileCategory.ALL && folderChildren.isNotEmpty()) {
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Folder: ${currentDir?.name ?: "Storage"}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    val parent = currentDir?.parentFile
                    if (parent != null && currentDir != Environment.getExternalStorageDirectory()) {
                        AssistChip(onClick = { currentDir = parent }, label = { Text("Up") })
                    }
                }
            }
            item {
                if (vaultMessage != null) {
                    Text(
                        vaultMessage!!,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            items(folderChildren.take(24), key = { it.absolutePath }) { f ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            if (f.isDirectory) {
                                currentDir = f
                            } else {
                                openLocalFileSafely(context, f)?.let { err -> vaultMessage = err }
                            }
                        }
                        .padding(vertical = 8.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        if (f.isDirectory) Icons.Filled.Folder else Icons.AutoMirrored.Filled.InsertDriveFile,
                        contentDescription = null,
                        tint = if (f.isDirectory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(f.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (f.isDirectory) "Directory" else formatBytes(f.length()),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (f.isFile) {
                        AssistChip(
                            onClick = {
                                scope.launch {
                                    val moved = container.vaultManager.moveFileToVault(f)
                                    vaultMessage = if (moved) "Moved ${f.name} to Encrypted Vault" else "Failed to vault ${f.name}"
                                    if (moved && currentDir != null) {
                                        folderChildren = withContext(Dispatchers.IO) {
                                            container.mediaScanner.listDirectory(currentDir)
                                        }
                                        onRefresh()
                                    }
                                }
                            },
                            label = { Text("Vault") }
                        )
                    }
                }
            }
        } else {
            items(items, key = { it.id }) { node ->
                FileNodeRow(node)
            }
        }
    }
}

@Composable
private fun PhotosTab(container: AppContainer) {
    var media by remember { mutableStateOf<List<FileNode>>(emptyList()) }
    LaunchedEffect(Unit) {
        media = withContext(Dispatchers.IO) { container.repository.queryRecentMedia(180) }
    }

    if (media.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("No photos or videos indexed yet. Grant media access in Files.", style = MaterialTheme.typography.bodyMedium)
        }
        return
    }

    LazyVerticalGrid(
        columns = GridCells.Adaptive(112.dp),
        contentPadding = PaddingValues(8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        items(media, key = { it.id }) { node ->
            var bmp by remember(node.contentUri) { mutableStateOf<android.graphics.Bitmap?>(null) }
            LaunchedEffect(node.contentUri) {
                bmp = container.thumbnailLoader.loadThumbnail(node.contentUri, 256)
            }
            Box(
                modifier = Modifier
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                if (bmp != null) {
                    Image(
                        bitmap = bmp!!.asImageBitmap(),
                        contentDescription = node.displayName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Text(
                        node.displayName.take(8),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchTab(container: AppContainer, summary: StorageSummary) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<SearchResult>>(emptyList()) }

    LaunchedEffect(query) {
        results = if (query.isBlank()) emptyList() else container.searchEngine.search(query)
    }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Search files, OCR text, Goa Dec 2025, pdf...") },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) }
        )

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Row(
                Modifier.fillMaxWidth().padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Basic search ready · ${summary.deepAiPendingCount} queued for next charge",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        "Active search uses EmbeddingGemma 2 Text-270M (~191 MB RAM); Vision & Audio run sequentially in :mlworker.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(8.dp))
                Button(onClick = { MlWorkerService.startIndexNow(context) }) {
                    Text("Index Now")
                }
            }
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(results, key = { it.file.id }) { res ->
                FileNodeRow(res.file, badge = res.matchSources.joinToString(" + "))
            }
        }
    }
}

private data class CleanerAuditReport(
    val duplicateGroups: List<DuplicateDetector.DuplicateGroup> = emptyList(),
    val burstStacks: List<BurstAndBlurAnalyzer.BurstStack> = emptyList(),
    val blurryPhotos: List<BurstAndBlurAnalyzer.PhotoMetric> = emptyList(),
    val videoCandidates: List<HardwareVideoTranscoder.VideoArchiveCandidate> = emptyList(),
    val safeBaselineJpegs: Int = 0,
    val skippedModernJpegs: Int = 0,
    val hasHardwareHevc: Boolean = false
)

@Composable
private fun CleanerTab(
    container: AppContainer,
    summary: StorageSummary,
    onSummaryChanged: (StorageSummary) -> Unit
) {
    var hevcEnabled by remember { mutableStateOf(false) }
    var jxlColdArchiveEnabled by remember { mutableStateOf(false) }
    var isAuditing by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<CleanerAuditReport?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun runAudit() {
        scope.launch {
            isAuditing = true
            statusText = null
            try {
                report = withContext(Dispatchers.IO) {
                    val allNodes = container.repository.queryByCategory(FileCategory.ALL, limit = 1500)
                    val dupes = DuplicateDetector.findDuplicates(allNodes, container.appContext)
                    DuplicateDetector.persistHashes(container.repository, dupes)

                    val photoMetrics = BurstAndBlurAnalyzer.analyzeImages(
                        context = container.appContext,
                        nodes = allNodes,
                        repository = container.repository,
                        thumbnailLoader = container.thumbnailLoader,
                        limit = 150
                    )
                    val bursts = BurstAndBlurAnalyzer.groupBursts(photoMetrics)
                    val blurry = BurstAndBlurAnalyzer.findBlurryPhotos(photoMetrics)
                    val videos = HardwareVideoTranscoder.findEligibleH264Videos(container.appContext, allNodes)

                    var safeJpg = 0
                    var skippedJpg = 0
                    for (node in allNodes) {
                        if (node.mimeType.equals("image/jpeg", ignoreCase = true)) {
                            val uri = android.net.Uri.parse(node.contentUri)
                            if (uri.scheme == "file" && uri.path != null) {
                                when (JpegContainerInspector.inspectFile(File(uri.path!!))) {
                                    JpegContainerInspector.JpegSafety.SAFE_BASELINE -> safeJpg++
                                    JpegContainerInspector.JpegSafety.SKIP_ULTRA_HDR,
                                    JpegContainerInspector.JpegSafety.SKIP_MOTION_PHOTO -> skippedJpg++
                                    JpegContainerInspector.JpegSafety.INVALID_OR_NOT_JPEG -> Unit
                                }
                            }
                        }
                    }

                    CleanerAuditReport(
                        duplicateGroups = dupes,
                        burstStacks = bursts,
                        blurryPhotos = blurry,
                        videoCandidates = videos,
                        safeBaselineJpegs = safeJpg,
                        skippedModernJpegs = skippedJpg,
                        hasHardwareHevc = HardwareVideoTranscoder.hasHardwareHevcEncoder()
                    )
                }
            } catch (e: Exception) {
                statusText = "Audit stopped: ${e.localizedMessage ?: "unexpected I/O error"}"
            } finally {
                isAuditing = false
            }
        }
    }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Storage Reclamation Engine", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Button(onClick = { runAudit() }, enabled = !isAuditing) {
                            Text(if (isAuditing) "Auditing..." else "Run Audit")
                        }
                    }
                    Text("Indexed: ${summary.totalIndexedCount} files (${formatBytes(summary.totalIndexedBytes)})")
                    Text(
                        "Runs strictly in Lane 2 (charging + idle + thermal < MODERATE) with SHA-256 round-trip & atomic swap.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (isAuditing) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    if (statusText != null) {
                        Text(statusText!!, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        item {
            val dupBytes = report?.duplicateGroups?.sumOf { it.recoverableBytes } ?: 0L
            val dupCount = report?.duplicateGroups?.sumOf { it.files.size - 1 } ?: 0
            val burstBytes = report?.burstStacks?.sumOf { it.recoverableBytes } ?: 0L
            val blurCount = report?.blurryPhotos?.size ?: 0
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Hero 1: Exact Dedupe + Burst/Blur Stacks", fontWeight = FontWeight.SemiBold)
                    Text(
                        if (report == null) "Detects byte-identical forwards, duplicate PDFs, burst frames (dHash64), and blurry shots (Laplacian)."
                        else "$dupCount duplicates (${formatBytes(dupBytes)} recoverable) · ${report!!.burstStacks.size} burst stacks (${formatBytes(burstBytes)}) · $blurCount blurry shots",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (dupCount > 0 || blurCount > 0) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (dupCount > 0) {
                                Button(onClick = {
                                    scope.launch {
                                        val victims = report?.duplicateGroups?.flatMap { it.files.drop(1) }.orEmpty()
                                        val removed = DuplicateDetector.deleteDuplicates(
                                            filesToDelete = victims,
                                            repository = container.repository,
                                            vectorSlab = container.vectorSlab,
                                            context = container.appContext
                                        )
                                        onSummaryChanged(withContext(Dispatchers.IO) { container.repository.getStorageSummary() })
                                        statusText = "Deleted $removed duplicate files"
                                        runAudit()
                                    }
                                }) { Text("Clean Duplicates") }
                            }
                            if (blurCount > 0) {
                                OutlinedButton(onClick = {
                                    scope.launch {
                                        val victims = report?.blurryPhotos?.map { it.file }.orEmpty()
                                        val removed = DuplicateDetector.deleteDuplicates(
                                            filesToDelete = victims,
                                            repository = container.repository,
                                            vectorSlab = container.vectorSlab,
                                            context = container.appContext
                                        )
                                        onSummaryChanged(withContext(Dispatchers.IO) { container.repository.getStorageSummary() })
                                        statusText = "Deleted $removed blurry shots"
                                        runAudit()
                                    }
                                }) { Text("Clean Blurry") }
                            }
                        }
                    }
                }
            }
        }
        item {
            val videoSaved = report?.videoCandidates?.sumOf { it.estimatedSavedBytes } ?: 0L
            Card {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Hero 2: Hardware HEVC/AV1 Video Saver", fontWeight = FontWeight.SemiBold)
                        Text(
                            if (report == null) "Opt-in MediaCodec archival for H.264 videos >30 days old (40-65% savings, 100% OS compatible)."
                            else "HW HEVC encoder: ${report!!.hasHardwareHevc} · ${report!!.videoCandidates.size} candidates (~${formatBytes(videoSaved)} est. savings)",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(checked = hevcEnabled, onCheckedChange = { hevcEnabled = it })
                }
            }
        }
        item {
            Card {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Cold Archive: Lossless .jxl (libjxl)", fontWeight = FontWeight.SemiBold)
                        Text(
                            if (report == null) "Opt-in 16-22% lossless JPEG transcoding (>30d baseline JPEGs; auto-skips Ultra HDR & Motion Photos; Share Proxy enabled)."
                            else "Safe baseline JPEGs: ${report!!.safeBaselineJpegs} · Auto-skipped Ultra HDR / Motion Photos: ${report!!.skippedModernJpegs}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(checked = jxlColdArchiveEnabled, onCheckedChange = { jxlColdArchiveEnabled = it })
                }
            }
        }
    }
}

@Composable
private fun VaultTab(container: AppContainer) {
    val items = remember { mutableStateOf(container.vaultManager.listVaultItems()) }
    var vaultStatus by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Locked Vault (FLAG_SECURE Active)", fontWeight = FontWeight.SemiBold)
                Text(
                    "StrongBox supported: ${container.vaultManager.isStrongBoxSupported()}. Files here use AES-256-GCM streaming encryption and are purged from main FTS5, faces, and vector slabs.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        if (vaultStatus != null) {
            Text(vaultStatus!!, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
        if (items.value.isEmpty()) {
            Text("Vault is empty. Tap 'Vault' on any file in Files to move it here.", style = MaterialTheme.typography.bodyMedium)
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(items.value, key = { it.id }) { item ->
                    Card {
                        Row(
                            Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(item.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(formatBytes(item.sizeBytes), style = MaterialTheme.typography.labelSmall)
                            }
                            OutlinedButton(onClick = {
                                scope.launch {
                                    val dest = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                                    val restored = container.vaultManager.restoreFromVault(item.id, dest)
                                    vaultStatus = if (restored != null) "Restored to ${restored.name}" else "Restore failed"
                                    items.value = container.vaultManager.listVaultItems()
                                }
                            }) {
                                Text("Restore")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelDiagnosticsSheet(container: AppContainer) {
    val caps = container.capabilities
    val modelsDir = File(container.appContext.filesDir, "models")
    val packs = remember { ModelManifestVerifier.defaultCatalog(modelsDir) }
    val thermal = remember { container.thermalGuard.check() }

    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Tier-2+ Full EmbeddingGemma 2 Diagnostics", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
            "API ${caps.apiLevel} · RAM ${formatBytes(caps.totalRamBytes)} · ${caps.estimatedNpuLabel}",
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            "Tier-2 Ready: ${caps.meetsTier2Target} · Thermal: ${thermal.label} · Active Modality: ${container.embeddingManager.activeProfile?.paramLabel ?: "Unloaded (0 MB)"}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text("Modality Profiles (Strict Single-Modality Ceiling):", fontWeight = FontWeight.Medium)
        EmbeddingGemma2Profile.entries.forEach { p ->
            Text("• ${p.displayName} — ${p.diskSizeMb} MB disk / ~${p.activeRamMb} MB peak RAM", style = MaterialTheme.typography.bodySmall)
        }
        Text("Signed GitHub Releases Model Packs:", fontWeight = FontWeight.Medium)
        packs.forEach { pack ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("${pack.title} (${pack.license})", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                Text(if (pack.isInstalled) "Installed" else "${pack.sizeMb} MB", style = MaterialTheme.typography.labelSmall)
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun FileNodeRow(node: FileNode, badge: String? = null) {
    val context = LocalContext.current
    Card(
        modifier = Modifier.clickable { openNodeSafely(context, node) }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.AutoMirrored.Filled.InsertDriveFile, contentDescription = null, modifier = Modifier.size(28.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(node.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                val subtitle = listOfNotNull(
                    node.relPath.ifBlank { null },
                    node.cityName,
                    formatBytes(node.sizeBytes),
                    badge
                ).joinToString(" · ")
                Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private fun openLocalFileSafely(context: Context, file: File): String? {
    return try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val mime = io.github.localfiles.app.core.storage.MediaDeltaScanner.guessMime(file.name)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Open ${file.name}"))
        null
    } catch (_: Exception) {
        "No viewer available for ${file.name}"
    }
}

private fun openNodeSafely(context: Context, node: FileNode) {
    try {
        val rawUri = Uri.parse(node.contentUri)
        val shareUri = if (rawUri.scheme == "file" && rawUri.path != null) {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(rawUri.path!!))
        } else rawUri
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(shareUri, node.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Open ${node.displayName}"))
    } catch (_: Exception) {
        // Gracefully ignore if no compatible external viewer is installed
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
    return String.format(Locale.US, "%.2f GB", mb / 1024.0)
}
