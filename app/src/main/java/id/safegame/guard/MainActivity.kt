package id.safegame.guard

import android.app.ActivityManager
import android.app.DownloadManager
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import android.view.WindowManager
import android.provider.Settings
import android.provider.OpenableColumns
import android.os.Environment
import android.webkit.URLUtil
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.KeyboardType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

private const val STANDARD_IMPORT_LIMIT_BYTES = 200L * 1024L * 1024L
private const val LOW_RAM_IMPORT_LIMIT_BYTES = 50L * 1024L * 1024L

private const val MAX_GAME_ARCHIVE_ENTRIES = 2500
private const val MAX_GAME_ENTRY_BYTES = 64L * 1024L * 1024L
private const val MAX_GAME_TOTAL_BYTES = 256L * 1024L * 1024L

private fun extractGameArchive(archive: File, gamesRoot: File): File {
    require(archive.isFile && archive.extension.equals("zip", true)) { "Pilih arsip ZIP yang valid." }
    if (!gamesRoot.exists() && !gamesRoot.mkdirs()) throw IllegalStateException("Folder pustaka game tidak dapat dibuat.")
    val gameDir = File(gamesRoot, "game_${System.nanoTime()}")
    if (!gameDir.mkdirs()) throw IllegalStateException("Folder game tidak dapat disiapkan.")
    try {
        ZipFile(archive).use { zip ->
            val entries = zip.entries()
            val seenPaths = HashSet<String>()
            var entryCount = 0
            var expandedBytes = 0L
            var indexFile: File? = null
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                entryCount++
                require(entryCount <= MAX_GAME_ARCHIVE_ENTRIES) { "Arsip berisi terlalu banyak entri (maksimal 2.500)." }
                val rawPath = entry.name.replace('\\\\', '/')
                val cleanPath = rawPath.trimEnd('/')
                val segments = cleanPath.split('/')
                require(
                    cleanPath.isNotBlank() &&
                        !rawPath.startsWith("/") &&
                        !Regex("^[A-Za-z]:").containsMatchIn(cleanPath) &&
                        segments.none { it.isBlank() || it == "." || it == ".." } &&
                        !cleanPath.any { it.code == 0 }
                ) { "Arsip berisi jalur file yang tidak aman." }
                val target = File(gameDir, cleanPath).canonicalFile
                val canonicalRoot = gameDir.canonicalFile
                require(target.path.startsWith(canonicalRoot.path + File.separator)) { "Jalur file keluar dari folder game." }
                require(seenPaths.add(target.path)) { "Arsip memiliki jalur file duplikat." }
                if (entry.isDirectory) {
                    if (!target.exists() && !target.mkdirs()) throw IllegalStateException("Folder arsip tidak dapat dibuat.")
                    continue
                }
                require(entry.size <= MAX_GAME_ENTRY_BYTES || entry.size < 0L) { "Satu file di dalam arsip melebihi 64 MB." }
                if (entry.size > 0L && entry.compressedSize >= 0L) {
                    val compressed = entry.compressedSize
                    require(compressed > 0L && entry.size / compressed.coerceAtLeast(1L) <= 100L) {
                        "Rasio kompresi arsip terlalu tinggi; ekstraksi dibatalkan."
                    }
                }
                target.parentFile?.let { parent ->
                    if (!parent.exists() && !parent.mkdirs()) throw IllegalStateException("Folder tujuan tidak dapat dibuat.")
                }
                var copiedForEntry = 0L
                zip.getInputStream(entry).use { input ->
                    target.outputStream().buffered().use { output ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            copiedForEntry += count
                            expandedBytes += count
                            require(copiedForEntry <= MAX_GAME_ENTRY_BYTES) { "Satu file hasil ekstraksi melebihi 64 MB." }
                            require(expandedBytes <= MAX_GAME_TOTAL_BYTES) { "Ukuran hasil ekstraksi melebihi 256 MB." }
                            output.write(buffer, 0, count)
                        }
                    }
                }
                if (target.name.equals("index.html", true)) indexFile = target
            }
            return indexFile ?: throw IllegalArgumentException("Tidak ditemukan index.html. Arsip ini belum dapat dijalankan sebagai game HTML5.")
        }
    } catch (error: Exception) {
        gameDir.deleteRecursively()
        throw error
    }
}

private fun importLimitBytes(context: Context): Long {
    val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    return if (activityManager.isLowRamDevice) LOW_RAM_IMPORT_LIMIT_BYTES else STANDARD_IMPORT_LIMIT_BYTES
}

data class ImportedFile(val file: File, val kind: String, val size: Long, val sha256: String)
data class ScanReport(val title: String, val details: List<String>, val warnings: List<String>)
data class InstalledGameCandidate(val label: String, val packageName: String, val versionName: String)
data class GameLinkBundle(val name: String, val firstUrl: String, val secondUrl: String)
data class DownloadRecord(val id: Long, val title: String, val status: String, val progress: Int, val successful: Boolean, val sourceUrl: String?)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        setContent { SafeGameGuardApp(this) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SafeGameGuardApp(context: Context) {
    val scope = rememberCoroutineScope()
    val files = remember { mutableStateListOf<ImportedFile>() }
    var report by remember { mutableStateOf<ScanReport?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("Pilih ZIP atau APK untuk diperiksa.") }
    var gameLinkInput by remember { mutableStateOf("") }
    var selectedTab by remember { mutableStateOf("Beranda") }
    var installedApps by remember { mutableStateOf<List<InstalledGameCandidate>>(emptyList()) }
    var appScanMessage by remember { mutableStateOf("Pindai aplikasi yang memiliki ikon peluncur di perangkat.") }
    var appScanBusy by remember { mutableStateOf(false) }
    var gameLinkMessage by remember { mutableStateOf("Tambahkan tautan HTTPS untuk game berbasis web.") }
    var bundleName by remember { mutableStateOf("") }
    var bundleFirstUrl by remember { mutableStateOf("") }
    var bundleSecondUrl by remember { mutableStateOf("") }
    val gameBundles = remember {
        mutableStateListOf<GameLinkBundle>().apply {
            val saved = context.getSharedPreferences("game_link_bundles", Context.MODE_PRIVATE)
                .getStringSet("bundles", emptySet()).orEmpty()
            saved.forEach { encoded ->
                val parts = encoded.split("|")
                if (parts.size == 3) {
                    val values = parts.map { Uri.decode(it) }
                    if (values[1].startsWith("https://") && values[2].startsWith("https://")) {
                        add(GameLinkBundle(values[0], values[1], values[2]))
                    }
                }
            }
        }
    }
    fun persistGameBundles() {
        val encoded = gameBundles.map {
            listOf(it.name, it.firstUrl, it.secondUrl).joinToString("|") { value -> Uri.encode(value) }
        }.toSet()
        context.getSharedPreferences("game_link_bundles", Context.MODE_PRIVATE)
            .edit().putStringSet("bundles", encoded).apply()
    }
    val gameSettings = remember { context.getSharedPreferences("game_settings", Context.MODE_PRIVATE) }
    var englishLanguage by remember { mutableStateOf(gameSettings.getBoolean("english_language", false)) }
    var confirmClearStorage by remember { mutableStateOf(false) }
    fun tr(indonesian: String, english: String): String = if (englishLanguage) english else indonesian
    var dataSaver by remember { mutableStateOf(gameSettings.getBoolean("data_saver", false)) }
    var keepScreenOn by remember { mutableStateOf(gameSettings.getBoolean("keep_screen_on", true)) }
    val gameLinks = remember {
        mutableStateListOf<String>().apply {
            val preferences = context.getSharedPreferences("game_links", Context.MODE_PRIVATE)
            val savedLinks = preferences.getStringSet("saved_links", null)
            val starterGames = setOf(
                "https://play2048.co/",
                "https://classic.play2048.co/",
                "https://hextris.io/",
                "https://play.tetris.com/games/",
                "https://games.timvandevall.com/",
                "https://www.teamrespawn.net/arcade/"
            )
            // Seed starter games only on first launch. Later deletions stay deleted.
            val initialGames = savedLinks ?: starterGames
            addAll(initialGames.sorted())
            if (savedLinks == null) {
                preferences.edit().putStringSet("saved_links", initialGames).apply()
            }
        }
    }
    fun persistGameLinks() {
        context.getSharedPreferences("game_links", Context.MODE_PRIVATE)
            .edit().putStringSet("saved_links", gameLinks.toSet()).apply()
    }
    LaunchedEffect(Unit) {
        val restored = withContext(Dispatchers.IO) {
            File(context.filesDir, "imports").listFiles()
                ?.filter { it.isFile && it.extension.lowercase() in setOf("zip", "apk") }
                ?.take(30)
                ?.map { file ->
                    val kind = if (file.extension.equals("apk", true)) "APK" else "ZIP"
                    ImportedFile(file, kind, file.length(), sha256(file))
                } ?: emptyList()
        }
        files.addAll(restored)
        if (restored.isNotEmpty()) status = "${restored.size} berkas impor dipulihkan."
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            busy = true
            try {
                val availableSlots = (30 - files.size).coerceAtLeast(0)
                val result = withContext(Dispatchers.IO) {
                    val added = mutableListOf<ImportedFile>()
                    val issues = mutableListOf<String>()
                    if (availableSlots == 0) {
                        issues += "Batas 30 berkas impor sudah tercapai."
                    } else {
                        uris.take(availableSlots).forEach { uri ->
                            var dest: File? = null
                            try {
                                val originalName = context.contentResolver.query(
                                    uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
                                )?.use { cursor ->
                                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                    if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
                                } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
                                val name = originalName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                                val extension = name.substringAfterLast('.', "").lowercase()
                                if (extension !in setOf("zip", "apk")) {
                                    issues += "$originalName dilewati: format bukan ZIP/APK."
                                    return@forEach
                                }
                                val dir = File(context.filesDir, "imports").apply { mkdirs() }
                                dest = File(dir, "${System.nanoTime()}_$name")
                                var copied = 0L
                                val input = context.contentResolver.openInputStream(uri)
                                    ?: throw IllegalArgumentException("berkas tidak dapat dibaca")
                                input.use { source ->
                                    dest!!.outputStream().buffered().use { output ->
                                        val buffer = ByteArray(8192)
                                        while (true) {
                                            val count = source.read(buffer)
                                            if (count < 0) break
                                            copied += count
                                            if (copied > importLimitBytes(context)) {
                                                throw IllegalArgumentException("ukuran melebihi batas perangkat ${formatBytes(importLimitBytes(context))}")
                                            }
                                            output.write(buffer, 0, count)
                                        }
                                    }
                                }
                                val kind = if (extension == "apk") "APK" else "ZIP"
                                added += ImportedFile(dest!!, kind, dest!!.length(), sha256(dest!!))
                            } catch (e: Exception) {
                                dest?.delete()
                                issues += "${uri.lastPathSegment ?: "Berkas"} gagal: ${e.message ?: "kesalahan file"}."
                            }
                        }
                    }
                    Pair(added, issues)
                }
                files.addAll(result.first)
                status = buildString {
                    if (result.first.isNotEmpty()) append("${result.first.size} berkas berhasil diimpor.")
                    if (result.second.isNotEmpty()) {
                        if (isNotEmpty()) append(" ")
                        append(result.second.take(4).joinToString(" "))
                        if (result.second.size > 4) append(" Dan ${result.second.size - 4} berkas lainnya dilewati.")
                    }
                    if (isEmpty()) append("Pilih ZIP/APK (batas per berkas ${formatBytes(importLimitBytes(context))} pada perangkat ini; maksimal 30 berkas tersimpan).")
                }
            } finally {
                busy = false
            }
        }
    }

    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = Color(0xFF2457D6),
            onPrimary = Color.White,
            primaryContainer = Color(0xFFE8EEFF),
            onPrimaryContainer = Color(0xFF102B67),
            secondary = Color(0xFF52678F),
            onSecondary = Color.White,
            secondaryContainer = Color(0xFFE9EFFA),
            onSecondaryContainer = Color(0xFF1B3157),
            tertiary = Color(0xFF087E8B),
            background = Color(0xFFF3F6FC),
            surface = Color(0xFFFFFFFF),
            surfaceVariant = Color(0xFFE9EEF7),
            outline = Color(0xFFD6DEEB)
        )
    ) {
        Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.White,
                    titleContentColor = Color(0xFF17233D),
                    navigationIconContentColor = MaterialTheme.colorScheme.primary,
                    actionIconContentColor = MaterialTheme.colorScheme.primary
                ),
                navigationIcon = {
                    Icon(
                        Icons.Default.Shield,
                        contentDescription = "SafeGame Guard",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 16.dp).size(28.dp)
                    )
                },
                title = {
                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text("SafeGame Guard", style = MaterialTheme.typography.titleLarge)
                        Text(tr("Game, berkas, dan kondisi perangkat", "Games, files, and device status"), style = MaterialTheme.typography.bodySmall)
                    }
                },
                actions = {
                    Icon(Icons.Default.Security, contentDescription = "Pemeriksaan dasar", tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(16.dp))
                }
            )
        }, bottomBar = {
            NavigationBar(
                containerColor = Color.White,
                contentColor = MaterialTheme.colorScheme.primary,
                tonalElevation = 5.dp
            ) {
                listOf("Beranda", "Game", "Unduhan", "Keamanan", "Pengaturan").forEach { tab ->
                    val icon = when (tab) {
                        "Beranda" -> Icons.Default.Home
                        "Game" -> Icons.Default.SportsEsports
                        "Unduhan" -> Icons.Default.Download
                        "Keamanan" -> Icons.Default.Security
                        "Pengaturan" -> Icons.Default.Settings
                        else -> Icons.Default.PhoneAndroid
                    }
                    val label = when (tab) {
                        "Beranda" -> tr("Beranda", "Home")
                        "Game" -> tr("Game", "Games")
                        "Unduhan" -> tr("Unduhan", "Downloads")
                        "Keamanan" -> tr("Keamanan", "Safety")
                        else -> tr("Pengaturan", "Settings")
                    }
                    NavigationBarItem(
                        selected = selectedTab == tab,
                        onClick = { selectedTab = tab },
                        icon = {
                            Icon(
                                icon,
                                contentDescription = label,
                                modifier = Modifier.size(if (selectedTab == tab) 25.dp else 22.dp)
                            )
                        },
                        label = { Text(label, maxLines = 1, style = MaterialTheme.typography.labelMedium) }
                    )
                }
            }
        }) { padding ->
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (selectedTab == "Beranda") {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                        Row(
                            Modifier.fillMaxWidth().padding(18.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                Text(
                                    "Semua alat penting, satu tempat",
                                    style = MaterialTheme.typography.headlineSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Text(
                                    tr("Kelola tautan game web, periksa ZIP/APK, dan pantau kondisi HP.", "Manage web-game links, inspect ZIP/APK files, and monitor your device."),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(17.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(tr("Izin minimal • pemeriksaan lokal", "Minimal permissions • local inspection"), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Icon(Icons.Default.Shield, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(48.dp))
                        }
                    }
                }
                    item {
                        Card {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(tr("Ringkasan", "Overview"), style = MaterialTheme.typography.titleLarge)
                                Text("${gameLinks.size} game tersimpan • ${files.size} berkas diperiksa/disimpan • ${installedApps.size} aplikasi terdeteksi pada pemindaian terakhir")
                                Text(tr("Gunakan navigasi bawah untuk membuka setiap bagian.", "Use the bottom navigation to open each section."), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    item {
                        Card {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(tr("Akses cepat", "Quick access"), style = MaterialTheme.typography.titleLarge)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    OutlinedButton(onClick = { selectedTab = "Game" }, modifier = Modifier.weight(1f)) {
                                        Icon(Icons.Default.SportsEsports, contentDescription = null)
                                        Spacer(Modifier.width(6.dp))
                                        Text(tr("Game", "Games"), maxLines = 1)
                                    }
                                    OutlinedButton(onClick = { selectedTab = "Unduhan" }, modifier = Modifier.weight(1f)) {
                                        Icon(Icons.Default.Download, contentDescription = null)
                                        Spacer(Modifier.width(6.dp))
                                        Text(tr("Unduhan", "Downloads"), maxLines = 1)
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    OutlinedButton(onClick = { selectedTab = "Keamanan" }, modifier = Modifier.weight(1f)) {
                                        Icon(Icons.Default.Security, contentDescription = null)
                                        Spacer(Modifier.width(6.dp))
                                        Text(tr("Keamanan", "Safety"), maxLines = 1)
                                    }
                                    OutlinedButton(onClick = { selectedTab = "Pengaturan" }, modifier = Modifier.weight(1f)) {
                                        Icon(Icons.Default.Settings, contentDescription = null)
                                        Spacer(Modifier.width(6.dp))
                                        Text(tr("Pengaturan", "Settings"), maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                }
                if (selectedTab == "Game") {
                item {
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(tr("Paket Game (2 tautan)", "Game bundles (2 links)"), style = MaterialTheme.typography.titleLarge)
                            Text(tr("Kelompokkan dua tautan yang saling melengkapi dalam satu paket. Contohnya halaman game dan dokumentasi/berkas pendukung.", "Group two related links in one bundle, such as a game page and its supporting files."))
                            OutlinedTextField(
                                value = bundleName,
                                onValueChange = { bundleName = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text(tr("Nama paket", "Bundle name")) },
                                placeholder = { Text("Contoh: Paket RPG Saya") }
                            )
                            OutlinedTextField(
                                value = bundleFirstUrl,
                                onValueChange = { bundleFirstUrl = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text(tr("Tautan pertama (HTTPS)", "First link (HTTPS)")) },
                                placeholder = { Text("https://...") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                            )
                            OutlinedTextField(
                                value = bundleSecondUrl,
                                onValueChange = { bundleSecondUrl = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text(tr("Tautan kedua (HTTPS)", "Second link (HTTPS)")) },
                                placeholder = { Text("https://...") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                            )
                            Button(
                                onClick = {
                                    val first = bundleFirstUrl.trim()
                                    val second = bundleSecondUrl.trim()
                                    fun validHttps(value: String): Boolean {
                                        val parsed = runCatching { Uri.parse(value) }.getOrNull()
                                        return parsed?.scheme.equals("https", true) && !parsed?.host.isNullOrBlank()
                                    }
                                    when {
                                        bundleName.isBlank() -> gameLinkMessage = "Isi nama paket terlebih dahulu."
                                        !validHttps(first) || !validHttps(second) -> gameLinkMessage = "Kedua tautan harus berupa alamat HTTPS yang valid."
                                        first == second -> gameLinkMessage = "Gunakan dua tautan yang berbeda."
                                        gameBundles.any { it.name.equals(bundleName.trim(), true) } -> gameLinkMessage = "Nama paket sudah digunakan."
                                        else -> {
                                            gameBundles.add(GameLinkBundle(bundleName.trim(), first, second))
                                            persistGameBundles()
                                            bundleName = ""
                                            bundleFirstUrl = ""
                                            bundleSecondUrl = ""
                                            gameLinkMessage = "Paket berhasil disimpan."
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Default.LibraryAdd, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(tr("Simpan paket", "Save bundle"))
                            }
                            Text("Paket hanya mengelompokkan tautan. ZIP/APK tetap tidak dijalankan langsung di WebView dan pemasangan aplikasi memerlukan persetujuan Android.", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (gameBundles.isNotEmpty()) {
                    item { Text(tr("Paket tersimpan", "Saved bundles"), style = MaterialTheme.typography.titleLarge) }
                    items(gameBundles, key = { "bundle:" + it.name }) { bundle ->
                        Card {
                            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(bundle.name, style = MaterialTheme.typography.titleMedium)
                                listOf(bundle.firstUrl, bundle.secondUrl).forEachIndexed { index, url ->
                                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Text("Tautan ${index + 1}: ${Uri.parse(url).host ?: "Situs"}", style = MaterialTheme.typography.bodyMedium)
                                        Text(url, style = MaterialTheme.typography.bodySmall, maxLines = 2)
                                        OutlinedButton(
                                            onClick = {
                                                context.startActivity(
                                                    Intent(context, GameActivity::class.java)
                                                        .putExtra(GameActivity.EXTRA_URL, url)
                                                        .putExtra(GameActivity.EXTRA_DATA_SAVER, dataSaver)
                                                        .putExtra(GameActivity.EXTRA_KEEP_SCREEN_ON, keepScreenOn)
                                                )
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Icon(Icons.Default.OpenInBrowser, contentDescription = null)
                                            Spacer(Modifier.width(8.dp))
                                            Text("Buka tautan ${index + 1} di SafeGame Guard")
                                        }
                                    }
                                }
                                TextButton(onClick = {
                                    gameBundles.remove(bundle)
                                    persistGameBundles()
                                    gameLinkMessage = "Paket dihapus."
                                }) {
                                    Icon(Icons.Default.Delete, contentDescription = null)
                                    Spacer(Modifier.width(6.dp))
                                    Text(tr("Hapus paket", "Delete bundle"))
                                }
                            }
                        }
                    }
                }
                item {
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(tr("Pustaka Game Web", "Web game library"), style = MaterialTheme.typography.titleLarge)
                            Text(tr("Masukkan banyak tautan game. Setiap tautan memiliki tombol Mainkan sendiri.", "Add game links. Each saved link has its own Play button."))
                            OutlinedTextField(
                                value = gameLinkInput,
                                onValueChange = { gameLinkInput = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text(tr("Link game HTTPS", "HTTPS game link")) },
                                placeholder = { Text("https://contoh-game.com") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                            )
                            Button(
                                onClick = {
                                    val candidate = gameLinkInput.trim()
                                    val uri = runCatching { Uri.parse(candidate) }.getOrNull()
                                    if (uri?.scheme?.equals("https", ignoreCase = true) != true || uri.host.isNullOrBlank()) {
                                        gameLinkMessage = "Link tidak valid. Gunakan alamat HTTPS lengkap."
                                    } else if (gameLinks.contains(candidate)) {
                                        gameLinkMessage = "Link tersebut sudah ada di daftar."
                                    } else {
                                        gameLinks.add(candidate)
                                        gameLinks.sort()
                                        persistGameLinks()
                                        gameLinkInput = ""
                                        gameLinkMessage = "Link berhasil disimpan."
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(tr("Tambah link", "Add link"))
                            }
                            Text(gameLinkMessage, style = MaterialTheme.typography.bodySmall)
                            Text(
                                tr("Hanya game berbasis web yang kompatibel dengan Android WebView. Ini bukan emulator PC atau konsol.", "Only web games compatible with Android WebView can run here. This is not a PC or console emulator."),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
                if (gameLinks.isEmpty()) {
                    item { Text(tr("Belum ada link game tersimpan.", "No saved game links yet.")) }
                }
                items(gameLinks, key = { it }) { gameUrl ->
                    Card {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(Uri.parse(gameUrl).host ?: "Game", style = MaterialTheme.typography.titleMedium)
                                Text(gameUrl, style = MaterialTheme.typography.bodySmall, maxLines = 2)
                            }
                            IconButton(onClick = {
                                context.startActivity(
                                    Intent(context, GameActivity::class.java)
                                        .putExtra(GameActivity.EXTRA_URL, gameUrl)
                                        .putExtra(GameActivity.EXTRA_DATA_SAVER, dataSaver)
                                        .putExtra(GameActivity.EXTRA_KEEP_SCREEN_ON, keepScreenOn)
                                )
                            }) {
                                Icon(Icons.Default.PlayArrow, contentDescription = "Mainkan game")
                            }
                            IconButton(onClick = {
                                gameLinks.remove(gameUrl)
                                persistGameLinks()
                                gameLinkMessage = "Link dihapus."
                            }) {
                                Icon(Icons.Default.Delete, contentDescription = "Hapus link")
                            }
                        }
                    }
                }
                item {
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(tr("Pusat Game Terpasang & Pembaruan", "Installed apps & store"), style = MaterialTheme.typography.titleLarge)
                            Text("Pindai aplikasi yang memiliki ikon peluncur. Pilih Periksa di Play Store untuk membuka halaman toko aplikasi. Versi terbaru hanya dapat dipastikan oleh toko atau sumber resmi game.")
                            Button(
                                onClick = {
                                    scope.launch {
                                        appScanBusy = true
                                        val result = withContext(Dispatchers.IO) {
                                            val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                                            @Suppress("DEPRECATION")
                                            val activities = context.packageManager.queryIntentActivities(launchIntent, 0)
                                            activities.mapNotNull { resolve ->
                                                val info = resolve.activityInfo?.applicationInfo ?: return@mapNotNull null
                                                if (info.packageName == context.packageName) return@mapNotNull null
                                                val label = runCatching { context.packageManager.getApplicationLabel(info).toString() }.getOrDefault(info.packageName)
                                                val version = runCatching {
                                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                                        context.packageManager.getPackageInfo(info.packageName, PackageManager.PackageInfoFlags.of(0)).versionName
                                                    } else {
                                                        @Suppress("DEPRECATION")
                                                        context.packageManager.getPackageInfo(info.packageName, 0).versionName
                                                    }
                                                }.getOrNull() ?: "tidak diketahui"
                                                InstalledGameCandidate(label, info.packageName, version)
                                            }.distinctBy { it.packageName }.sortedBy { it.label.lowercase() }
                                        }
                                        installedApps = result
                                        appScanMessage = if (result.isEmpty()) "Tidak ada aplikasi peluncur lain yang terdeteksi." else "${result.size} aplikasi dengan ikon peluncur ditemukan. Daftar ini dapat mencakup aplikasi non-game."
                                        appScanBusy = false
                                    }
                                },
                                enabled = !appScanBusy,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(if (appScanBusy) "Memindai…" else "Pindai aplikasi terpasang")
                            }
                            Text(appScanMessage, style = MaterialTheme.typography.bodySmall)
                            installedApps.forEach { app ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(app.label, style = MaterialTheme.typography.titleSmall)
                                        Text("${app.packageName} • v${app.versionName}", style = MaterialTheme.typography.bodySmall)
                                    }
                                    TextButton(onClick = {
                                        val market = Uri.parse("market://details?id=${app.packageName}")
                                        val web = Uri.parse("https://play.google.com/store/apps/details?id=${app.packageName}")
                                        val intent = Intent(Intent.ACTION_VIEW, market)
                                        if (intent.resolveActivity(context.packageManager) == null) intent.data = web
                                        runCatching { context.startActivity(intent) }
                                            .onFailure { appScanMessage = "Halaman toko tidak dapat dibuka untuk ${app.label}." }
                                    }) { Text("Periksa di toko") }
                                }
                            }
                            Text("Catatan: Android membatasi visibilitas aplikasi. Pemindaian ini menampilkan aplikasi berikon peluncur yang terlihat oleh aplikasi, bukan jaminan seluruh game terpasang. SafeGame Guard tidak mengunduh atau memasang pembaruan diam-diam.", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                }
                if (selectedTab == "Game") {
                    item { LocalGameLibrary(context, files, englishLanguage, dataSaver, keepScreenOn) }
                }
                if (selectedTab == "Unduhan") {
                    item { DownloadCenter(context, dataSaver, englishLanguage, files) { status = it } }
                }
                if (selectedTab == "Keamanan") {
                item {
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(tr("Pusat keamanan berkas", "File safety center"), style = MaterialTheme.typography.titleLarge)
                            Text(tr("Impor, identifikasi, hitung SHA-256, dan periksa struktur ZIP/APK tanpa menjalankan berkas.", "Import, identify, calculate SHA-256, and inspect ZIP/APK structure without running files."))
                            if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Default.Add, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(if (busy) "Memproses…" else "Tambah berkas ZIP / APK")
                            }
                            Text(status, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                }
                if (selectedTab == "Pengaturan") {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(tr("Pengaturan", "Settings"), style = MaterialTheme.typography.headlineSmall)
                        Text(tr("Semua pilihan dikelompokkan agar mudah ditemukan. Perubahan bahasa dan preferensi disimpan otomatis.", "Options are grouped to make them easy to find. Language and preferences are saved automatically."), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                item {
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Language, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(8.dp))
                                Text(tr("Bahasa aplikasi", "App language"), style = MaterialTheme.typography.titleLarge)
                            }
                            Text(tr("Pilih bahasa yang nyaman digunakan. Pilihan akan tersimpan setelah aplikasi ditutup.", "Choose your preferred language. Your choice is saved when you close the app."), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                SegmentedButton(selected = !englishLanguage, onClick = {
                                    englishLanguage = false
                                    gameSettings.edit().putBoolean("english_language", false).apply()
                                }, shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2)) { Text("Indonesia") }
                                SegmentedButton(selected = englishLanguage, onClick = {
                                    englishLanguage = true
                                    gameSettings.edit().putBoolean("english_language", true).apply()
                                }, shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2)) { Text("English") }
                            }
                        }
                    }
                }
                item {
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Tune, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(8.dp))
                                Text(tr("Saat bermain", "While playing"), style = MaterialTheme.typography.titleLarge)
                            }
                            Text(tr("Atur kenyamanan saat membuka game.", "Adjust your game session preferences."), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(tr("Hemat data internet", "Save mobile data"), style = MaterialTheme.typography.titleMedium)
                                    Text(tr("Mengutamakan cache WebView yang tersedia. Ini dapat mengurangi pemakaian jaringan saat aset sudah tersimpan, tetapi tidak menjamin FPS naik.", "Uses available WebView cache to reduce network use for previously loaded assets. It does not guarantee higher FPS."), style = MaterialTheme.typography.bodySmall)
                                }
                                Switch(checked = dataSaver, onCheckedChange = {
                                    dataSaver = it
                                    gameSettings.edit().putBoolean("data_saver", it).apply()
                                })
                            }
                            Divider()
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(tr("Layar tetap menyala", "Keep screen on"), style = MaterialTheme.typography.titleMedium)
                                    Text(tr("Mencegah layar mati saat sesi game. Nonaktifkan untuk menghemat baterai.", "Prevents the screen from turning off during a game session. Turn off to save battery."), style = MaterialTheme.typography.bodySmall)
                                }
                                Switch(checked = keepScreenOn, onCheckedChange = {
                                    keepScreenOn = it
                                    gameSettings.edit().putBoolean("keep_screen_on", it).apply()
                                })
                            }
                        }
                    }
                }
                item {
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Storage, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(8.dp))
                                Text(tr("Penyimpanan aplikasi", "App storage"), style = MaterialTheme.typography.titleLarge)
                            }
                            Text(tr("Bersihkan hanya cache dan file impor SafeGame Guard. Foto, dokumen pribadi, dan aplikasi lain tidak disentuh.", "Only SafeGame Guard cache and imported files are cleared. Photos, personal documents, and other apps are not touched."))
                            OutlinedButton(onClick = { confirmClearStorage = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Default.DeleteSweep, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(tr("Bersihkan cache dan file impor", "Clear cache and imported files"))
                            }
                        }
                    }
                }
                item { DeviceStatus(context, englishLanguage) }
                item { DeviceProfile(context, englishLanguage) }
                item {
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(8.dp))
                                Text(tr("Privasi dan izin", "Privacy and permissions"), style = MaterialTheme.typography.titleLarge)
                            }
                            Text(tr("SafeGame Guard hanya meminta akses internet untuk membuka game web. Aplikasi tidak membutuhkan akses kontak, SMS, lokasi, mikrofon, kamera, atau daftar seluruh aplikasi.", "SafeGame Guard only needs internet access for web games. It does not need contacts, SMS, location, microphone, camera, or full app-list access."))
                            Text(tr("Izin Android dikelola oleh sistem. Play Store tidak memberikan izin khusus secara otomatis.", "Android permissions are managed by the system. Play Store does not grant special permissions automatically."))
                            OutlinedButton(onClick = {
                                val settingsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName))
                                if (settingsIntent.resolveActivity(context.packageManager) != null) context.startActivity(settingsIntent)
                            }, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Default.Settings, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(tr("Buka izin aplikasi di pengaturan HP", "Open app permissions in Android settings"))
                            }
                        }
                    }
                }
                item {
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(tr("Tentang SafeGame Guard", "About SafeGame Guard"), style = MaterialTheme.typography.titleLarge)
                            Text(tr("Edisi Android • Pengelola game dan alat pemeriksaan dasar.", "Android edition • Game manager and basic inspection tools."))
                            Text("Versi 5.0.1", style = MaterialTheme.typography.labelLarge)
                            Text(tr("Pemeriksaan APK/ZIP bukan antivirus penuh. Pengaturan optimisasi mengatur preferensi aplikasi, bukan memaksa peningkatan FPS atau mengubah batas perangkat keras.", "APK/ZIP inspection is not a full antivirus. Optimization settings adjust app preferences; they cannot force higher FPS or change hardware limits."), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (confirmClearStorage) {
                    item {
                        AlertDialog(
                            onDismissRequest = { confirmClearStorage = false },
                            title = { Text(tr("Bersihkan penyimpanan aplikasi?", "Clear app storage?")) },
                            text = { Text(tr("Cache dan semua berkas ZIP/APK yang diimpor ke SafeGame Guard akan dihapus. Tautan game tersimpan tidak dihapus.", "The cache and all ZIP/APK files imported into SafeGame Guard will be deleted. Saved game links will remain.")) },
                            confirmButton = {
                                TextButton(onClick = {
                                    confirmClearStorage = false
                                    scope.launch {
                                        busy = true
                                        withContext(Dispatchers.IO) {
                                            File(context.filesDir, "imports").deleteRecursively()
                                            context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
                                        }
                                        files.clear()
                                        report = null
                                        status = tr("Cache dan file impor SafeGame Guard sudah dibersihkan.", "SafeGame Guard cache and imported files have been cleared.")
                                        busy = false
                                    }
                                }) { Text(tr("Hapus", "Clear")) }
                            },
                            dismissButton = {
                                TextButton(onClick = { confirmClearStorage = false }) { Text(tr("Batal", "Cancel")) }
                            }
                        )
                    }
                }
                }
                if (selectedTab == "Keamanan") {
                item { Text(tr("Berkas tersimpan", "Saved files"), style = MaterialTheme.typography.titleLarge) }
                if (files.isEmpty()) item { Text("Belum ada berkas. Gunakan tombol Tambah berkas.") }
                items(files) { item ->
                    Card {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(if (item.kind == "APK") Icons.Default.Android else Icons.Default.FolderZip, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(item.file.name, style = MaterialTheme.typography.titleMedium)
                                    Text("${item.kind} • ${formatBytes(item.size)}", style = MaterialTheme.typography.bodySmall)
                                }
                                IconButton(onClick = {
                                    scope.launch {
                                        busy = true
                                        report = withContext(Dispatchers.IO) { inspect(item, context.packageManager) }
                                        busy = false
                                    }
                                }, enabled = !busy) { Icon(Icons.Default.Security, contentDescription = "Periksa") }
                            }
                            Text("SHA-256: ${item.sha256}", style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                files.remove(item)
                                item.file.delete()
                                status = "Berkas dihapus dari SafeGame Guard."
                            }) { Text(tr("Hapus dari aplikasi", "Remove from app")) }
                        }
                    }
                }
                report?.let { result ->
                    item {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(result.title, style = MaterialTheme.typography.titleLarge)
                                result.details.forEach { Text("• $it") }
                                if (result.warnings.isNotEmpty()) {
                                    Text(tr("Perlu ditinjau", "Needs review"), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
                                    result.warnings.forEach { Text("! $it") }
                                } else Text("Tidak ditemukan indikator struktur yang diperiksa. Ini bukan jaminan bebas malware.")
                            }
                        }
                    }
                }
                item {
                    Text(
                        "Catatan: pemeriksaan ini bersifat dasar, bukan antivirus penuh. Jangan instal APK atau membuka file dari sumber yang tidak dipercaya. Aplikasi tidak memaksa menutup aplikasi lain atau menjalankan game.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                }
            }
        }
    }
}


@Composable
private fun DownloadCenter(context: Context, dataSaver: Boolean, englishLanguage: Boolean, files: MutableList<ImportedFile>, onStatus: (String) -> Unit) {
    val prefs = remember { context.getSharedPreferences("safe_downloads", Context.MODE_PRIVATE) }
    val manager = remember { context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager }
    var url by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("Masukkan URL berkas HTTPS langsung.") }
    val records = remember { mutableStateListOf<DownloadRecord>() }
    val scope = rememberCoroutineScope()
    fun tr(id: String, en: String) = if (englishLanguage) en else id
    fun refresh() {
        records.clear()
        val ids = prefs.getStringSet("ids", emptySet()).orEmpty().mapNotNull { it.toLongOrNull() }
        ids.forEach { id ->
            runCatching { manager.query(DownloadManager.Query().setFilterById(id)) }.getOrNull()?.use { c ->
                if (c.moveToFirst()) {
                    val title = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)) ?: "Unduhan"
                    val code = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                    val percent = if (total > 0L) ((done * 100L) / total).toInt().coerceIn(0, 100) else 0
                    val status = when (code) {
                        DownloadManager.STATUS_PENDING -> tr("Menunggu", "Pending")
                        DownloadManager.STATUS_RUNNING -> tr("Mengunduh", "Downloading")
                        DownloadManager.STATUS_PAUSED -> tr("Dijeda", "Paused")
                        DownloadManager.STATUS_SUCCESSFUL -> tr("Selesai", "Complete")
                        DownloadManager.STATUS_FAILED -> tr("Gagal", "Failed")
                        else -> tr("Tidak diketahui", "Unknown")
                    }
                    records.add(DownloadRecord(id, title, status, percent, code == DownloadManager.STATUS_SUCCESSFUL, prefs.getString("url_$id", null)))
                }
            }
        }
    }
    LaunchedEffect(Unit) { refresh() }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Download, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(tr("Pengelola Unduhan", "Download manager"), style = MaterialTheme.typography.titleLarge)
                }
                Text(tr("Unduh berkas melalui Download Manager Android. Proses dapat berjalan di latar belakang sesuai dukungan server dan sistem.", "Downloads use Android Download Manager and may continue in the background depending on server and system support."), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(value = url, onValueChange = { url = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text(tr("URL unduhan langsung", "Direct download URL")) }, placeholder = { Text("https://example.com/game.zip") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                Button(onClick = {
                    val parsed = runCatching { Uri.parse(url.trim()) }.getOrNull()
                    if (parsed?.scheme?.equals("https", true) != true || parsed.host.isNullOrBlank()) {
                        message = tr("URL tidak valid. Gunakan tautan HTTPS langsung.", "Invalid URL. Use a direct HTTPS link.")
                    } else {
                        runCatching {
                            val guessed = URLUtil.guessFileName(url.trim(), null, null).replace(Regex("[^A-Za-z0-9._-]"), "_").take(90).ifBlank { "game-file" }
                            val filename = System.currentTimeMillis().toString() + "_" + guessed
                            val request = DownloadManager.Request(parsed)
                                .setTitle(guessed)
                                .setDescription(tr("Unduhan SafeGame Guard", "SafeGame Guard download"))
                                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                                .setAllowedOverRoaming(false)
                                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                request.setAllowedOverMetered(!dataSaver)
                            } else if (dataSaver) {
                                request.setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI)
                            }
                            val downloadId = manager.enqueue(request)
                            val saved = prefs.getStringSet("ids", emptySet()).orEmpty().toMutableSet()
                            saved.add(downloadId.toString())
                            prefs.edit().putStringSet("ids", saved).putString("url_$downloadId", url.trim()).apply()
                            url = ""
                            message = tr("Unduhan ditambahkan. Pantau status di bawah atau notifikasi Android.", "Download queued. Track it below or in Android notifications.")
                            refresh()
                        }.onFailure { message = tr("Gagal memulai unduhan.", "Could not start download.") }
                    }
                }, enabled = url.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.Download, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(tr("Mulai unduh", "Start download"))
                }
                Text(message, style = MaterialTheme.typography.bodySmall)
                Text(tr("Halaman MediaFire atau situs unduhan biasanya bukan URL file langsung. Gunakan tombol unduh resmi di browser. Periksa berkas sebelum dibuka; fitur ini bukan antivirus.", "A MediaFire or download webpage is usually not a direct file URL. Use its official download button in a browser. Inspect files before opening; this is not antivirus."), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Card {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("Riwayat unduhan", "Download history"), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    IconButton(onClick = { refresh() }) { Icon(Icons.Default.Refresh, contentDescription = tr("Perbarui", "Refresh")) }
                }
                if (records.isEmpty()) Text(tr("Belum ada riwayat unduhan.", "No download history yet."), style = MaterialTheme.typography.bodySmall)
                records.forEach { record ->
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(record.title, style = MaterialTheme.typography.titleSmall)
                        Text(record.status + if (record.progress > 0) " • " + record.progress + "%" else "", style = MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            if (record.status == tr("Gagal", "Failed") && !record.sourceUrl.isNullOrBlank()) {
                                TextButton(onClick = {
                                    runCatching {
                                        val retryUrl = Uri.parse(record.sourceUrl)
                                        require(retryUrl.scheme.equals("https", true) && !retryUrl.host.isNullOrBlank())
                                        val retryName = URLUtil.guessFileName(record.sourceUrl, null, null)
                                            .replace(Regex("[^A-Za-z0-9._-]"), "_").take(90).ifBlank { "game-file" }
                                        val retryFile = System.currentTimeMillis().toString() + "_" + retryName
                                        val request = DownloadManager.Request(retryUrl)
                                            .setTitle(retryName)
                                            .setDescription(tr("Unduhan ulang SafeGame Guard", "SafeGame Guard retry download"))
                                            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                                            .setAllowedOverRoaming(false)
                                            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, retryFile)
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) request.setAllowedOverMetered(!dataSaver)
                                        else if (dataSaver) request.setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI)
                                        val newId = manager.enqueue(request)
                                        val ids = prefs.getStringSet("ids", emptySet()).orEmpty().toMutableSet()
                                        ids.add(newId.toString())
                                        prefs.edit().putStringSet("ids", ids).putString("url_$newId", record.sourceUrl).apply()
                                        message = tr("Unduhan ulang ditambahkan.", "Retry download queued.")
                                        refresh()
                                    }.onFailure { message = tr("Tidak dapat mengulang unduhan.", "Could not retry download.") }
                                }) { Text(tr("Coba lagi", "Retry")) }
                            }
                            if (record.successful) {
                                TextButton(onClick = {
                                    if (files.size >= 30) {
                                        onStatus("Batas 30 berkas impor sudah tercapai.")
                                    } else {
                                        scope.launch {
                                            val imported = withContext(Dispatchers.IO) {
                                                var destination: File? = null
                                                try {
                                                    val extension = record.title.substringAfterLast('.', "").lowercase()
                                                    if (extension !in setOf("zip", "apk")) {
                                                        throw IllegalArgumentException("Format unduhan bukan ZIP atau APK.")
                                                    }
                                                    val uri = manager.getUriForDownloadedFile(record.id)
                                                        ?: throw IllegalArgumentException("Unduhan belum tersedia.")
                                                    val directory = File(context.filesDir, "imports").apply { mkdirs() }
                                                    val safeName = record.title.replace(Regex("[^A-Za-z0-9._-]"), "_").take(90)
                                                    destination = File(directory, "${System.nanoTime()}_${safeName}")
                                                    var copied = 0L
                                                    val source = context.contentResolver.openInputStream(uri)
                                                        ?: throw IllegalArgumentException("Berkas tidak dapat dibaca.")
                                                    source.use { input ->
                                                        destination!!.outputStream().buffered().use { output ->
                                                            val buffer = ByteArray(8192)
                                                            while (true) {
                                                                val count = input.read(buffer)
                                                                if (count < 0) break
                                                                copied += count
                                                                if (copied > importLimitBytes(context)) {
                                                                    throw IllegalArgumentException("Ukuran melebihi batas perangkat ${formatBytes(importLimitBytes(context))}.")
                                                                }
                                                                output.write(buffer, 0, count)
                                                            }
                                                        }
                                                    }
                                                    val kind = if (extension == "apk") "APK" else "ZIP"
                                                    ImportedFile(destination!!, kind, destination!!.length(), sha256(destination!!))
                                                } catch (error: Exception) {
                                                    destination?.delete()
                                                    throw error
                                                }
                                            }
                                            if (imported != null) {
                                                files.add(imported)
                                                onStatus("Berkas unduhan berhasil dimasukkan ke pemeriksaan: ${imported.file.name}")
                                            }
                                        }
                                    }
                                }) { Text(tr("Impor untuk diperiksa", "Import for inspection")) }
                            }
                            TextButton(onClick = {
                                manager.remove(record.id)
                                val saved = prefs.getStringSet("ids", emptySet()).orEmpty().toMutableSet()
                                saved.remove(record.id.toString())
                                prefs.edit().remove("url_${record.id}").putStringSet("ids", saved).apply()
                                refresh()
                            }) { Text(tr("Batalkan / hapus", "Cancel / remove")) }
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}


@Composable
private fun LocalGameLibrary(
    context: Context,
    importedFiles: List<ImportedFile>,
    englishLanguage: Boolean,
    dataSaver: Boolean,
    keepScreenOn: Boolean
) {
    val scope = rememberCoroutineScope()
    val gamesRoot = remember { File(context.filesDir, "games") }
    val games = remember { mutableStateListOf<Pair<String, String>>() }
    var busy by remember { mutableStateOf(false) }
    var message by remember {
        mutableStateOf(if (englishLanguage) "Import a ZIP archive, then extract it safely here." else "Impor arsip ZIP, lalu ekstrak dengan aman di sini.")
    }
    fun tr(id: String, en: String) = if (englishLanguage) en else id
    fun refreshGames() {
        games.clear()
        if (!gamesRoot.exists()) return
        gamesRoot.walkTopDown().maxDepth(10)
            .filter { it.isFile && it.name.equals("index.html", true) }
            .take(50)
            .forEach { index ->
                val relative = index.relativeTo(gamesRoot).invariantSeparatorsPath
                games.add((index.parentFile?.name ?: tr("Game lokal", "Local game")) to relative)
            }
    }
    LaunchedEffect(Unit) { refreshGames() }
    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Text(tr("Pustaka Game Lokal (HTML5)", "Local Game Library (HTML5)"), style = MaterialTheme.typography.titleLarge)
            Text(
                tr(
                    "Ekstrak ZIP yang berisi index.html untuk mencoba game HTML5 secara lokal. Ekstraksi memiliki batas ukuran dan jumlah file.",
                    "Extract a ZIP containing index.html to try an HTML5 game locally. Extraction is limited by file count and size."
                ),
                style = MaterialTheme.typography.bodySmall
            )
            val zipFiles = importedFiles.filter { it.kind == "ZIP" }.take(10)
            if (zipFiles.isEmpty()) {
                Text(tr("Belum ada ZIP. Tambahkan arsip melalui tab Keamanan terlebih dahulu.", "No ZIP files yet. Add an archive from the Safety tab first."), style = MaterialTheme.typography.bodySmall)
            } else {
                zipFiles.forEach { archive ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(archive.file.name, modifier = Modifier.weight(1f), maxLines = 2, style = MaterialTheme.typography.bodySmall)
                        Button(
                            enabled = !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    message = tr("Memeriksa dan mengekstrak arsip…", "Checking and extracting archive…")
                                    try {
                                        val index = withContext(Dispatchers.IO) { extractGameArchive(archive.file, gamesRoot) }
                                        refreshGames()
                                        message = tr("Game siap: ", "Game ready: ") + (index.parentFile?.name ?: index.name)
                                    } catch (error: Exception) {
                                        message = tr("Ekstraksi dibatalkan: ", "Extraction stopped: ") + (error.message ?: tr("kesalahan file", "file error"))
                                    } finally {
                                        busy = false
                                    }
                                }
                            }
                        ) { Text(tr("Ekstrak", "Extract")) }
                    }
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(message, style = MaterialTheme.typography.bodySmall)
            HorizontalDivider()
            Text(tr("Game yang tersedia", "Available games"), style = MaterialTheme.typography.titleMedium)
            if (games.isEmpty()) {
                Text(tr("Belum ada game lokal yang berhasil diekstrak.", "No local games have been extracted yet."), style = MaterialTheme.typography.bodySmall)
            } else {
                games.forEach { game ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(game.first, style = MaterialTheme.typography.titleSmall)
                            Text(game.second, style = MaterialTheme.typography.bodySmall, maxLines = 2)
                        }
                        Button(onClick = {
                            context.startActivity(
                                Intent(context, GameActivity::class.java)
                                    .putExtra(GameActivity.EXTRA_LOCAL_GAME, game.second)
                                    .putExtra(GameActivity.EXTRA_DATA_SAVER, dataSaver)
                                    .putExtra(GameActivity.EXTRA_KEEP_SCREEN_ON, keepScreenOn)
                            )
                        }) { Text(tr("Mainkan", "Play")) }
                    }
                }
            }
            Text(
                tr("Catatan: pemeriksaan ini bukan antivirus. Hanya arsip tepercaya yang sebaiknya diekstrak; konten HTML/JavaScript lokal tetap dapat menjalankan kode di WebView.", "Note: this is not antivirus. Extract only trusted archives; local HTML/JavaScript content can still execute code in WebView."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun DeviceProfile(context: Context, englishLanguage: Boolean) {
    fun tr(id: String, en: String) = if (englishLanguage) en else id
    val profile = remember(englishLanguage) {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }
        val lowRam = manager.isLowRamDevice
        val memoryClassMb = manager.memoryClass
        val metrics = context.resources.displayMetrics
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val model = Build.MODEL.orEmpty()
        val deviceTier = when {
            lowRam || memoryClassMb <= 128 -> tr("Profil ringan", "Light profile")
            memoryClassMb >= 256 && memory.totalMem >= 6L * 1024L * 1024L * 1024L -> tr("Profil performa tinggi", "High-performance profile")
            else -> tr("Profil standar", "Standard profile")
        }
        listOf(
            tr("Perangkat: $manufacturer $model", "Device: $manufacturer $model"),
            "Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            tr("Kelas perangkat: $deviceTier", "Device tier: $deviceTier"),
            tr("RAM sistem: ${formatBytes(memory.totalMem)} • RAM tersedia: ${formatBytes(memory.availMem)}", "System RAM: ${formatBytes(memory.totalMem)} • Available RAM: ${formatBytes(memory.availMem)}"),
            tr("Batas memori aplikasi standar: ${memoryClassMb} MB", "Standard app memory limit: ${memoryClassMb} MB"),
            tr("Layar: ${metrics.widthPixels} × ${metrics.heightPixels} px • skala ${"%.1f".format(metrics.density)}x", "Display: ${metrics.widthPixels} × ${metrics.heightPixels} px • scale ${"%.1f".format(metrics.density)}x"),
            tr("Batas impor adaptif: ${formatBytes(importLimitBytes(context))} per berkas", "Adaptive import limit: ${formatBytes(importLimitBytes(context))} per file")
        )
    }
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(tr("Profil & kompatibilitas perangkat", "Device profile & compatibility"), style = MaterialTheme.typography.titleLarge)
            profile.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            Text(
                tr("SafeGame Guard menggunakan profil ringan pada perangkat dengan RAM terbatas dan menyesuaikan batas impor. Ini tidak meng-overclock CPU/GPU atau memaksa Android mengosongkan RAM.", "SafeGame Guard uses a light profile on devices with limited RAM and adjusts import limits. It does not overclock the CPU/GPU or force Android to clear RAM."),
                style = MaterialTheme.typography.bodySmall
            )
            OutlinedButton(
                onClick = {
                    val intent = Intent(Settings.ACTION_DISPLAY_SETTINGS)
                    if (intent.resolveActivity(context.packageManager) != null) context.startActivity(intent)
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.DisplaySettings, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(tr("Buka pengaturan layar", "Open display settings"))
            }
        }
    }
}

@Composable
private fun DeviceStatus(context: Context, englishLanguage: Boolean) {
    fun tr(id: String, en: String) = if (englishLanguage) en else id
    var refresh by remember { mutableIntStateOf(0) }
    val metrics = remember(refresh, englishLanguage) {
        val stat = StatFs(context.filesDir.absolutePath)
        val total = stat.totalBytes
        val free = stat.availableBytes
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val temp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        val storageLine = tr("Penyimpanan: ", "Storage: ") + formatBytes(total - free) + tr(" terpakai dari ", " used of ") + formatBytes(total)
        val ramLine = tr("RAM tersedia: ", "Available RAM: ") + formatBytes(info.availMem) + tr(" dari ", " of ") + formatBytes(info.totalMem)
        val batteryLine = tr("Baterai: ", "Battery: ") + (if (percent >= 0) percent.toString() + "%" else tr("tidak tersedia", "unavailable")) +
            " • " + tr("Suhu baterai: ", "Battery temperature: ") + (if (temp >= 0) String.format("%.1f°C", temp / 10f) else tr("tidak tersedia", "unavailable"))
        Triple(storageLine, ramLine, batteryLine)
    }
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("Status perangkat", "Device status"), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                IconButton(onClick = { refresh++ }) {
                    Icon(Icons.Default.Refresh, contentDescription = tr("Perbarui status", "Refresh status"))
                }
            }
            Text(metrics.first)
            Text(metrics.second)
            Text(metrics.third)
            Text(tr("Data hanya untuk pemantauan. SafeGame Guard tidak dapat mendinginkan perangkat atau mengatur RAM sistem secara paksa.", "This information is for monitoring only. SafeGame Guard cannot cool the device or forcibly manage system RAM."), style = MaterialTheme.typography.bodySmall)
        }
    }
}
private fun inspect(item: ImportedFile, packageManager: PackageManager): ScanReport {
    val details = mutableListOf("Jenis berkas: ${item.kind}", "Ukuran: ${formatBytes(item.size)}", "SHA-256: ${item.sha256}")
    val warnings = mutableListOf<String>()
    fun warn(message: String) {
        if (warnings.size < 50) warnings += message
    }

    if (item.kind == "ZIP") {
        val maxEntries = 5000
        val maxEntryBytes = 100L * 1024L * 1024L
        val maxExpandedBytes = 512L * 1024L * 1024L
        val maxCompressionRatio = 100L
        try {
            ZipFile(item.file).use { zip ->
                val entries = zip.entries()
                val seenPaths = HashSet<String>()
                var count = 0
                var expandedBytes = 0L
                var stoppedByLimit = false
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    count++
                    val path = entry.name.replace('\\', '/')
                    val normalized = path.trimStart('/')
                    if (path.startsWith("/") || path.split('/').any { it == ".." } || path.any { it.code == 0 }) {
                        warn("Nama entri mengandung jalur tidak aman: ${entry.name.take(100)}")
                    }
                    if (!seenPaths.add(normalized)) {
                        warn("Nama entri duplikat ditemukan: ${entry.name.take(100)}")
                    }
                    val ext = path.substringAfterLast('.', "").lowercase()
                    if (ext in setOf("apk", "dex", "jar", "exe", "bat", "cmd", "ps1", "sh")) {
                        warn("Entri dapat dieksekusi atau dipasang: ${entry.name.take(100)}")
                    }
                    if (entry.size >= 0L) {
                        if (entry.size > maxEntryBytes) {
                            warn("Satu entri melebihi batas pemeriksaan 100 MB.")
                            stoppedByLimit = true
                            break
                        }
                        if (entry.size > maxExpandedBytes - expandedBytes) {
                            warn("Ukuran total hasil ekstraksi terindikasi melebihi batas 512 MB.")
                            stoppedByLimit = true
                            break
                        }
                        expandedBytes += entry.size
                    }
                    if (entry.size > 0L && entry.compressedSize >= 0L) {
                        val ratio = if (entry.compressedSize == 0L) Long.MAX_VALUE
                            else entry.size / entry.compressedSize.coerceAtLeast(1L)
                        if (ratio > maxCompressionRatio) {
                            warn("Rasio kompresi entri sangat tinggi; kemungkinan arsip perlu ditinjau.")
                        }
                    }
                    if (count >= maxEntries && entries.hasMoreElements()) {
                        warn("Jumlah entri melebihi batas pemeriksaan 5.000.")
                        stoppedByLimit = true
                        break
                    }
                }
                details += "Jumlah entri yang diperiksa: $count"
                details += "Perkiraan ukuran data tak terkompresi: ${formatBytes(expandedBytes)}"
                if (stoppedByLimit) details += "Pemeriksaan dihentikan saat batas keamanan tercapai."
                if (warnings.size >= 50) details += "Daftar peringatan dibatasi agar aplikasi tetap responsif."
            }
        } catch (_: Exception) {
            warn("Struktur ZIP tidak dapat dibaca atau arsip rusak.")
        }
    } else if (item.kind == "APK") {
        details += "Berkas APK terdeteksi. Pemeriksaan ini membaca metadata paket dan izin yang diminta; bukan analisis kode atau perilaku."
        val packageInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageArchiveInfo(
                    item.file.absolutePath,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageArchiveInfo(item.file.absolutePath, PackageManager.GET_PERMISSIONS)
            }
        } catch (_: Exception) {
            null
        }
        if (packageInfo == null) {
            warn("Metadata APK tidak dapat dibaca. Berkas mungkin rusak atau bukan APK yang valid.")
        } else {
            details += "Nama paket: ${packageInfo.packageName}"
            details += "Versi: ${packageInfo.versionName ?: "tidak dicantumkan"}"
            val requested = packageInfo.requestedPermissions?.toList().orEmpty().distinct().sorted()
            details += "Jumlah izin yang diminta: ${requested.size}"
            if (requested.isEmpty()) {
                details += "APK tidak mencantumkan izin yang diminta."
            } else {
                val notable = requested.filter { permission ->
                    permission in setOf(
                        "android.permission.READ_SMS",
                        "android.permission.SEND_SMS",
                        "android.permission.RECEIVE_SMS",
                        "android.permission.READ_CONTACTS",
                        "android.permission.WRITE_CONTACTS",
                        "android.permission.READ_CALL_LOG",
                        "android.permission.RECORD_AUDIO",
                        "android.permission.CAMERA",
                        "android.permission.ACCESS_FINE_LOCATION",
                        "android.permission.ACCESS_BACKGROUND_LOCATION",
                        "android.permission.READ_PHONE_STATE",
                        "android.permission.QUERY_ALL_PACKAGES",
                        "android.permission.REQUEST_INSTALL_PACKAGES",
                        "android.permission.SYSTEM_ALERT_WINDOW"
                    )
                }
                details += "Izin yang perlu ditinjau: ${notable.size}"
                notable.take(30).forEach { details += it }
                if (notable.isNotEmpty()) {
                    warn("APK meminta izin sensitif. Pastikan izin tersebut sesuai fungsi aplikasi sebelum memasang.")
                }
                if (requested.size > 30) details += "Daftar izin dipersingkat; total izin tetap ${requested.size}."
            }
        }
        warn("APK tidak dijalankan atau dipasang oleh SafeGame Guard.")
        warn("Pemeriksaan ini tidak memverifikasi tanda tangan, isi kode, atau perilaku saat aplikasi berjalan.")
    } else {
        warn("Ekstensi bukan ZIP atau APK; pemeriksaan struktur terbatas.")
    }
    return ScanReport("Hasil pemeriksaan: ${item.file.name}", details, warnings.distinct())
}

private fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var index = -1
    do { value /= 1024.0; index++ } while (value >= 1024 && index < units.lastIndex)
    return String.format("%.1f %s", value, units[index])
}
