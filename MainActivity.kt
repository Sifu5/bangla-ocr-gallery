package com.example.banglaocrgallery

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.room.*
import androidx.work.*
import coil.compose.AsyncImage
import com.googlecode.tesseract.android.TessBaseAPI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

// --- 1. Local Room Database ---

@Entity(tableName = "ocr_photos")
data class OcrPhotoEntity(
    @PrimaryKey val mediaId: Long,
    val contentUri: String,
    val displayName: String,
    val dateModified: Long,
    val extractedText: String
)

@Dao
interface OcrPhotoDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(photo: OcrPhotoEntity)

    @Query("SELECT dateModified FROM ocr_photos WHERE mediaId = :mediaId LIMIT 1")
    suspend fun getDateModified(mediaId: Long): Long?

    @Query("SELECT COUNT(*) FROM ocr_photos")
    fun observeIndexedCount(): Flow<Int>

    @Query(
        """
        SELECT * FROM ocr_photos 
        WHERE extractedText LIKE '%' || :query || '%' 
           OR displayName LIKE '%' || :query || '%'
        ORDER BY dateModified DESC
        """
    )
    fun searchPhotos(query: String): Flow<List<OcrPhotoEntity>>

    @Query("SELECT * FROM ocr_photos ORDER BY dateModified DESC LIMIT 50")
    fun observeRecentPhotos(): Flow<List<OcrPhotoEntity>>
}

@Database(entities = [OcrPhotoEntity::class], version = 1, exportSchema = false)
abstract class OcrDatabase : RoomDatabase() {
    abstract fun ocrPhotoDao(): OcrPhotoDao

    companion object {
        @Volatile
        private var INSTANCE: OcrDatabase? = null

        fun getInstance(context: Context): OcrDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    OcrDatabase::class.java,
                    "ocr_gallery.db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}

// --- 2. Tesseract Language Data Helper ---

object TessDataManager {
    private val LANGUAGES = listOf("ben.traineddata", "eng.traineddata")

    fun prepareTessData(context: Context): String {
        val tessDir = File(context.filesDir, "tessdata")
        if (!tessDir.exists()) tessDir.mkdirs()

        for (fileName in LANGUAGES) {
            val outFile = File(tessDir, fileName)
            if (!outFile.exists() || outFile.length() == 0L) {
                context.assets.open("tessdata/$fileName").use { input ->
                    FileOutputStream(outFile).use { output ->
                        input.copyTo(output)
                    }
                }
            }
        }
        return context.filesDir.absolutePath
    }
}

// --- 3. Background Gallery Scanner Worker ---

class GalleryScanWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        const val KEY_PROGRESS = "progress"
        const val KEY_TOTAL = "total"
        private const val CHANNEL_ID = "ocr_scan_channel"
        private const val NOTIFICATION_ID = 1001
        private const val MAX_IMAGE_DIMENSION = 1600
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val dao = OcrDatabase.getInstance(applicationContext).ocrPhotoDao()
        val dataPath = TessDataManager.prepareTessData(applicationContext)

        val tessApi = TessBaseAPI()
        if (!tessApi.init(dataPath, "ben+eng")) {
            tessApi.recycle()
            return@withContext Result.failure()
        }
        tessApi.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)

        try {
            val images = queryAllGalleryImages()
            val total = images.size
            setForeground(createForegroundInfo(0, total))

            images.forEachIndexed { index, item ->
                if (isStopped) return@withContext Result.success()

                val existingModified = dao.getDateModified(item.id)
                if (existingModified == null || existingModified != item.dateModified) {
                    val bitmap = decodeSampledBitmap(item.uri)
                    if (bitmap != null) {
                        try {
                            tessApi.setImage(bitmap)
                            val text = tessApi.getUTF8Text()?.trim().orEmpty()
                            dao.upsert(
                                OcrPhotoEntity(
                                    mediaId = item.id,
                                    contentUri = item.uri.toString(),
                                    displayName = item.displayName,
                                    dateModified = item.dateModified,
                                    extractedText = text
                                )
                            )
                        } finally {
                            tessApi.clear()
                            bitmap.recycle()
                        }
                    }
                }

                val current = index + 1
                setProgress(workDataOf(KEY_PROGRESS to current, KEY_TOTAL to total))
                if (current % 5 == 0 || current == total) {
                    setForeground(createForegroundInfo(current, total))
                }
            }
            Result.success()
        } catch (e: Exception) {
            Result.retry()
        } finally {
            tessApi.recycle()
        }
    }

    private data class GalleryItem(
        val id: Long,
        val uri: Uri,
        val displayName: String,
        val dateModified: Long
    )

    private fun queryAllGalleryImages(): List<GalleryItem> {
        val result = mutableListOf<GalleryItem>()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_MODIFIED
        )
        val sortOrder = "${MediaStore.Images.Media.DATE_MODIFIED} DESC"

        applicationContext.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            sortOrder
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val name = cursor.getString(nameCol) ?: "image_$id"
                val dateModified = cursor.getLong(dateCol)
                val uri = ContentUris.withAppendedId(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    id
                )
                result.add(GalleryItem(id, uri, name, dateModified))
            }
        }
        return result
    }

    private fun decodeSampledBitmap(uri: Uri): Bitmap? {
        val resolver = applicationContext.contentResolver
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, boundsOpts)
        }
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

        var sampleSize = 1
        while (
            boundsOpts.outWidth / sampleSize > MAX_IMAGE_DIMENSION ||
            boundsOpts.outHeight / sampleSize > MAX_IMAGE_DIMENSION
        ) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        }
    }

    private fun createForegroundInfo(progress: Int, total: Int): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Gallery OCR Scanning",
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle("Scanning gallery (Bangla + English)")
            .setContentText("Processed $progress of $total photos")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setOngoing(true)
            .setProgress(total, progress, total == 0)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }
}

// --- 4. UI & Search Screen ---

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                GallerySearchScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GallerySearchScreen() {
    val context = LocalContext.current
    val dao = remember { OcrDatabase.getInstance(context).ocrPhotoDao() }
    val workManager = remember { WorkManager.getInstance(context) }

    var searchQuery by remember { mutableStateOf("") }
    var selectedPhoto by remember { mutableStateOf<OcrPhotoEntity?>(null) }

    val indexedCount by dao.observeIndexedCount().collectAsState(initial = 0)
    val photos by remember(searchQuery) {
        if (searchQuery.isBlank()) dao.observeRecentPhotos()
        else dao.searchPhotos(searchQuery.trim())
    }.collectAsState(initial = emptyList())

    val workInfos by workManager
        .getWorkInfosForUniqueWorkFlow("gallery_ocr_scan")
        .collectAsState(initial = emptyList())
    val activeWork = workInfos.firstOrNull()
    val isScanning = activeWork?.state == WorkInfo.State.RUNNING ||
        activeWork?.state == WorkInfo.State.ENQUEUED
    val progress = activeWork?.progress?.getInt(GalleryScanWorker.KEY_PROGRESS, 0) ?: 0
    val total = activeWork?.progress?.getInt(GalleryScanWorker.KEY_TOTAL, 0) ?: 0

    fun enqueueScan() {
        val request = OneTimeWorkRequestBuilder<GalleryScanWorker>().build()
        workManager.enqueueUniqueWork(
            "gallery_ocr_scan",
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val galleryGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            grants[Manifest.permission.READ_MEDIA_IMAGES] == true
        } else {
            grants[Manifest.permission.READ_EXTERNAL_STORAGE] == true
        }
        if (galleryGranted) {
            enqueueScan()
        }
    }

    LaunchedEffect(Unit) {
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.READ_MEDIA_IMAGES)
                add(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Bangla + English OCR Search") },
                actions = {
                    TextButton(onClick = { enqueueScan() }, enabled = !isScanning) {
                        Text(if (isScanning) "Scanning..." else "Scan")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(12.dp)
        ) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                label = { Text("Search বাংলা or English text...") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Indexed locally: $indexedCount photos",
                    style = MaterialTheme.typography.bodySmall
                )
                if (isScanning && total > 0) {
                    Text(
                        text = "$progress / $total",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            if (isScanning) {
                Spacer(modifier = Modifier.height(4.dp))
                if (total > 0) {
                    LinearProgressIndicator(
                        progress = { progress.toFloat() / total.toFloat() },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(photos, key = { it.mediaId }) { photo ->
                    Card(
                        modifier = Modifier
                            .aspectRatio(1f)
                            .clickable { selectedPhoto = photo }
                    ) {
                        AsyncImage(
                            model = Uri.parse(photo.contentUri),
                            contentDescription = photo.displayName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }
    }

    selectedPhoto?.let { photo ->
        AlertDialog(
            onDismissRequest = { selectedPhoto = null },
            title = {
                Text(
                    text = photo.displayName,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            text = {
                Column(modifier = Modifier.heightIn(max = 360.dp)) {
                    AsyncImage(
                        model = Uri.parse(photo.contentUri),
                        contentDescription = photo.displayName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp)
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = photo.extractedText.ifBlank { "(No text detected)" },
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(Uri.parse(photo.contentUri), "image/*")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(intent)
                }) {
                    Text("Open Image")
                }
            },
            dismissButton = {
                TextButton(onClick = { selectedPhoto = null }) {
                    Text("Close")
                }
            }
        )
    }
}
