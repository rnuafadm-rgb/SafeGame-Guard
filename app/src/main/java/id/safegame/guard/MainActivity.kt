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
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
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
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import java.util.zip.ZipFile

private const val IMPORT_STORAGE_RESERVE_BYTES = 128L * 1024L * 1024L

// Use available app storage with a reserve instead of a fixed 50/200 MB cap.
private fun importLimitBytes(context: Context): Long {
    val available = StatFs(context.filesDir.absolutePath).availableBytes
    return (available - IMPORT_STORAGE_RESERVE_BYTES).coerceAtLeast(0L)
}

private fun importedKind(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
    "apk" -> "APK"
    "zip" -> "ZIP"
    else -> "FILE"
}

data class ImportedFile(val file: File, val kind: String, val size: Long, val sha256: String)
data class ScanReport(val title: String, val details: List<String>, val warnings: List<String>)
data class InstalledGameCandidate(val label: String, val packageName: String, val versionName: String)
data class GameLinkBundle(val name: String, val firstUrl: String, val secondUrl: String)
data class GameAdaptationProfile(val genre: String, val orientation: String, val performance: String, val sizeMb: String, val controls: String)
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
    val gameSettings = remember { context.getSharedPreferences("game_settings", Context.MODE_PRIVATE) }
    var englishLanguage by remember { mutableStateOf(gameSettings.getBoolean("english_language", false)) }
    val localAccountPrefs = remember { context.getSharedPreferences("local_account", Context.MODE_PRIVATE) }
    var accountName by remember { mutableStateOf(localAccountPrefs.getString("display_name", "") ?: "") }
    var accountUsername by remember { mutableStateOf(localAccountPrefs.getString("username", "") ?: "") }
    var accountId by remember { mutableStateOf(localAccountPrefs.getString("account_id", "") ?: "") }
    var accountNameInput by remember { mutableStateOf(accountName) }
    var accountUsernameInput by remember { mutableStateOf(accountUsername) }
    var accountMessage by remember { mutableStateOf("") }
    var showAccountDialog by remember { mutableStateOf(false) }
    var accountPasswordInput by remember { mutableStateOf("") }
    var accountCurrentPasswordInput by remember { mutableStateOf("") }
    var accountNewPasswordInput by remember { mutableStateOf("") }
    fun tr(indonesian: String, english: String): String = if (englishLanguage) english else indonesian
    val files = remember { mutableStateListOf<ImportedFile>() }
    var report by remember { mutableStateOf<ScanReport?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember(englishLanguage) { mutableStateOf(tr("Pilih ZIP atau APK untuk diperiksa.", "Choose a ZIP or APK file to inspect.")) }
    var gameLinkInput by remember { mutableStateOf("") }
    val adaptationPrefs = remember { context.getSharedPreferences("game_adaptation_profiles", Context.MODE_PRIVATE) }
    var profileTargetUrl by remember { mutableStateOf<String?>(null) }
    var profileGenre by remember { mutableStateOf("Auto") }
    var profileOrientation by remember { mutableStateOf("Auto") }
    var profilePerformance by remember { mutableStateOf("Normal") }
    var profileSizeMb by remember { mutableStateOf("") }
    var profileControls by remember { mutableStateOf("Auto") }
    fun profileFor(url: String): GameAdaptationProfile {
        val key = url.hashCode().toString()
        val storedControls = adaptationPrefs.getString("${key}_controls", "Auto") ?: "Auto"
        // Migrate old descriptive presets to controls that actually exist.
        val effectiveControls = when (storedControls) {
            "Virtual Joystick" -> "On-screen D-pad + A/B"
            "Choice/Dialog", "Point-and-Click", "Strategy Panels" -> "Touch"
            else -> storedControls
        }
        return GameAdaptationProfile(
            adaptationPrefs.getString("${key}_genre", "Auto") ?: "Auto",
            adaptationPrefs.getString("${key}_orientation", "Auto") ?: "Auto",
            adaptationPrefs.getString("${key}_performance", "Normal") ?: "Normal",
            adaptationPrefs.getString("${key}_size_mb", "") ?: "",
            effectiveControls
        )
    }
    var selectedTab by remember { mutableStateOf("Beranda") }
    var installedApps by remember { mutableStateOf<List<InstalledGameCandidate>>(emptyList()) }
    var appScanMessage by remember(englishLanguage) { mutableStateOf(tr("Pindai aplikasi yang memiliki ikon peluncur di perangkat.", "Scan apps with launcher icons on this device.")) }
    var appScanBusy by remember { mutableStateOf(false) }
    var gameLinkMessage by remember(englishLanguage) { mutableStateOf(tr("Tambahkan tautan HTTPS untuk game berbasis web.", "Add an HTTPS link for a web game.")) }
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
    var confirmClearStorage by remember { mutableStateOf(false) }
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
                ?.filter { it.isFile }
                ?.map { file ->
                    ImportedFile(file, importedKind(file.name), file.length(), sha256(file))
                } ?: emptyList()
        }
        files.addAll(restored)
        if (restored.isNotEmpty()) status = tr("${restored.size} berkas impor dipulihkan.", "${restored.size} imported files restored.")
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            busy = true
            try {
                val availableSlots = uris.size
                val existingHashes = files.map { it.sha256 }.toMutableSet()
                val result = withContext(Dispatchers.IO) {
                    val added = mutableListOf<ImportedFile>()
                    val issues = mutableListOf<String>()
                    if (availableSlots == 0) {
                        issues += tr("Tidak ada berkas yang dipilih untuk diimpor.", "No files were selected for import.")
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
                                val dir = File(context.filesDir, "imports").apply { mkdirs() }
                                dest = File(dir, "${System.nanoTime()}_$name")
                                var copied = 0L
                                val input = context.contentResolver.openInputStream(uri)
                                    ?: throw IllegalArgumentException(tr("berkas tidak dapat dibaca", "file cannot be read"))
                                input.use { source ->
                                    dest!!.outputStream().buffered().use { output ->
                                        val buffer = ByteArray(8192)
                                        while (true) {
                                            val count = source.read(buffer)
                                            if (count < 0) break
                                            copied += count
                                            if (copied > importLimitBytes(context)) {
                                                throw IllegalArgumentException(tr("ukuran melebihi batas perangkat ${formatBytes(importLimitBytes(context))}", "file exceeds this device limit of ${formatBytes(importLimitBytes(context))}"))
                                            }
                                            output.write(buffer, 0, count)
                                        }
                                    }
                                }
                                val kind = importedKind(name)
                                val digest = sha256(dest!!)
                                if (!existingHashes.add(digest)) {
                                    dest!!.delete()
                                    issues += tr("$originalName dilewati: berkas duplikat.", "$originalName skipped: duplicate file.")
                                    return@forEach
                                }
                                added += ImportedFile(dest!!, kind, dest!!.length(), digest)
                            } catch (e: Exception) {
                                dest?.delete()
                                issues += tr("${uri.lastPathSegment ?: "Berkas"} gagal: ${e.message ?: "kesalahan file"}.", "${uri.lastPathSegment ?: "File"} failed: ${e.message ?: "file error"}.")
                            }
                        }
                    }
                    Pair(added, issues)
                }
                files.addAll(result.first)
                status = buildString {
                    if (result.first.isNotEmpty()) append(tr("${result.first.size} berkas berhasil diimpor.", "${result.first.size} files imported successfully."))
                    if (result.second.isNotEmpty()) {
                        if (isNotEmpty()) append(" ")
                        append(result.second.take(4).joinToString(" "))
                        if (result.second.size > 4) append(tr(" Dan ${result.second.size - 4} berkas lainnya dilewati.", " And ${result.second.size - 4} more files were skipped."))
                    }
                    if (isEmpty()) append(tr("Pilih berkas untuk diimpor. Batas ukuran mengikuti ruang penyimpanan aplikasi yang tersedia.", "Choose files to import. The size limit follows available app storage."))
                }
            } finally {
                busy = false
            }
        }
    }

    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = Color(0xFF009FC7),
            onPrimary = Color.White,
            primaryContainer = Color(0xFFD5F5FF),
            onPrimaryContainer = Color(0xFF073746),
            secondary = Color(0xFF007E9F),
            onSecondary = Color.White,
            secondaryContainer = Color(0xFFD7F1F6),
            onSecondaryContainer = Color(0xFF083D49),
            tertiary = Color(0xFF008A72),
            background = Color(0xFFF4FAFC),
            surface = Color.White,
            onSurface = Color(0xFF172D35),
            surfaceVariant = Color(0xFFF1F6F8),
            onSurfaceVariant = Color(0xFF52636B),
            surfaceContainerLowest = Color.White,
            surfaceContainerLow = Color.White,
            surfaceContainer = Color(0xFFFAFCFD),
            surfaceContainerHigh = Color(0xFFF4F8FA),
            surfaceContainerHighest = Color(0xFFEDF3F5),
            outline = Color(0xFFD9E5E9),
            outlineVariant = Color(0xFFE6EEF0)
        ),
        shapes = MaterialTheme.shapes.copy(
            medium = RoundedCornerShape(18.dp),
            large = RoundedCornerShape(22.dp)
        )
    ) {
        Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color(0xFFEAF8FB),
                    titleContentColor = Color(0xFF103746),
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
                    IconButton(onClick = {
                        selectedTab = if (selectedTab == "Profil") "Beranda" else "Profil"
                    }) {
                        Icon(Icons.Default.AccountCircle, contentDescription = tr("Profil akun", "Account profile"), tint = MaterialTheme.colorScheme.primary)
                    }
                    IconButton(onClick = { selectedTab = "Keamanan" }) {
                        Icon(Icons.Default.Security, contentDescription = tr("Pusat keamanan", "Safety center"), tint = MaterialTheme.colorScheme.primary)
                    }
                    Spacer(Modifier.width(8.dp))
                    if (showAccountDialog) {
                        AlertDialog(
                            onDismissRequest = { showAccountDialog = false },
                            title = { Text(if (accountId.isBlank()) tr("Buat akun lokal", "Create local account") else tr("Profil akun", "Account profile")) },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (accountId.isBlank()) {
                                        Text(tr("Buat profil sekali saja. Setelah tersimpan, formulir ini tidak akan muncul lagi saat aplikasi dibuka.", "Create your profile once. After saving, this form will not appear again when the app opens."), style = MaterialTheme.typography.bodySmall)
                                        OutlinedTextField(value = accountNameInput, onValueChange = { accountNameInput = it.take(40) }, label = { Text(tr("Nama tampilan", "Display name")) }, singleLine = true)
                                        OutlinedTextField(value = accountUsernameInput, onValueChange = { accountUsernameInput = it.filter { ch -> ch.isLetterOrDigit() || ch == '_' }.take(20) }, label = { Text(tr("Nama pengguna", "Username")) }, supportingText = { Text(tr("3–20 huruf, angka, atau garis bawah.", "3–20 letters, numbers, or underscores.")) }, singleLine = true)
                                        OutlinedTextField(value = accountPasswordInput, onValueChange = { accountPasswordInput = it.take(128) }, label = { Text(tr("Sandi (minimal 8 karakter)", "Password (at least 8 characters)")) }, singleLine = true, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                                    } else {
                                        Text(tr("Profil ini tersimpan di perangkat. Kamu tidak perlu masuk ulang setiap membuka aplikasi.", "This profile is stored on this device. You do not need to sign in again whenever you open the app."), style = MaterialTheme.typography.bodySmall)
                                        OutlinedTextField(value = accountNameInput, onValueChange = { accountNameInput = it.take(40) }, label = { Text(tr("Nama tampilan", "Display name")) }, singleLine = true)
                                        OutlinedTextField(value = accountUsernameInput, onValueChange = { accountUsernameInput = it.filter { ch -> ch.isLetterOrDigit() || ch == '_' }.take(20) }, label = { Text(tr("Nama pengguna", "Username")) }, supportingText = { Text(tr("3–20 huruf, angka, atau garis bawah.", "3–20 letters, numbers, or underscores.")) }, singleLine = true)
                                        OutlinedTextField(value = accountCurrentPasswordInput, onValueChange = { accountCurrentPasswordInput = it.take(128) }, label = { Text(tr("Sandi saat ini", "Current password")) }, singleLine = true, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                                        OutlinedTextField(value = accountNewPasswordInput, onValueChange = { accountNewPasswordInput = it.take(128) }, label = { Text(tr("Sandi baru (kosongkan jika tidak diubah)", "New password (leave blank to keep current)")) }, singleLine = true, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                                    }
                                    if (accountMessage.isNotBlank()) Text(accountMessage, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    val cleanName = accountNameInput.trim()
                                    if (cleanName.isBlank()) {
                                        accountMessage = tr("Nama tampilan wajib diisi.", "Display name is required.")
                                    } else if (accountId.isBlank()) {
                                        val cleanUsername = accountUsernameInput.trim()
                                        if (cleanUsername.length !in 3..20 || accountPasswordInput.length < 8) {
                                            accountMessage = tr("Username harus 3–20 karakter dan sandi minimal 8 karakter.", "Username must be 3–20 characters and password at least 8 characters.")
                                        } else {
                                            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
                                            val encodedSalt = Base64.encodeToString(salt, Base64.NO_WRAP)
                                            val encodedHash = hashLocalPassword(accountPasswordInput, salt)
                                            val newId = java.util.UUID.randomUUID().toString().replace("-", "").take(10).uppercase()
                                            localAccountPrefs.edit().putString("display_name", cleanName).putString("username", cleanUsername).putString("account_id", newId).putString("password_salt", encodedSalt).putString("password_hash", encodedHash).apply()
                                            accountName = cleanName
                                            accountUsername = cleanUsername
                                            accountId = newId
                                            accountPasswordInput = ""
                                            accountMessage = tr("Profil lokal berhasil dibuat.", "Local profile created.")
                                            showAccountDialog = false
                                        }
                                    } else {
                                        val cleanUsername = accountUsernameInput.trim()
                                        val savedSalt = localAccountPrefs.getString("password_salt", null)
                                        val savedHash = localAccountPrefs.getString("password_hash", null)
                                        val salt = runCatching { Base64.decode(savedSalt, Base64.NO_WRAP) }.getOrNull()
                                        if (cleanUsername.length !in 3..20) {
                                            accountMessage = tr("Nama pengguna harus 3–20 karakter.", "Username must be 3–20 characters.")
                                        } else if (accountCurrentPasswordInput.isBlank() || salt == null || savedHash.isNullOrBlank() || hashLocalPassword(accountCurrentPasswordInput, salt) != savedHash) {
                                            accountMessage = tr("Sandi saat ini tidak benar.", "Current password is incorrect.")
                                        } else if (accountNewPasswordInput.isNotBlank() && accountNewPasswordInput.length < 8) {
                                            accountMessage = tr("Sandi baru minimal 8 karakter.", "New password must be at least 8 characters.")
                                        } else {
                                            val editor = localAccountPrefs.edit()
                                                .putString("display_name", cleanName)
                                                .putString("username", cleanUsername)
                                            if (accountNewPasswordInput.isNotBlank()) {
                                                val newSalt = ByteArray(16).also { SecureRandom().nextBytes(it) }
                                                editor.putString("password_salt", Base64.encodeToString(newSalt, Base64.NO_WRAP))
                                                    .putString("password_hash", hashLocalPassword(accountNewPasswordInput, newSalt))
                                            }
                                            editor.apply()
                                            accountName = cleanName
                                            accountUsername = cleanUsername
                                            accountNameInput = cleanName
                                            accountUsernameInput = cleanUsername
                                            accountCurrentPasswordInput = ""
                                            accountNewPasswordInput = ""
                                            accountMessage = tr("Profil berhasil diperbarui.", "Profile updated.")
                                            showAccountDialog = false
                                        }
                                    }
                                }) { Text(if (accountId.isBlank()) tr("Buat akun", "Create account") else tr("Simpan", "Save")) }
                            },
                            dismissButton = { TextButton(onClick = { showAccountDialog = false }) { Text(tr("Batal", "Cancel")) } }
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                }
            )
        }, bottomBar = {
            NavigationBar(
                containerColor = Color(0xFFEAF8FB),
                contentColor = MaterialTheme.colorScheme.primary,
                tonalElevation = 8.dp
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
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.TopCenter
            ) {
            LazyColumn(
                modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth().fillMaxHeight()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                if (selectedTab == "Beranda") {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer), elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)) {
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
                                    tr("Kelola tautan game web, simpan berbagai jenis berkas dengan aman, dan pantau kondisi HP.", "Manage web-game links, safely store different file types, and monitor your device."),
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
                        Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(tr("Ringkasan", "Overview"), style = MaterialTheme.typography.titleLarge)
                                Text(tr("${gameLinks.size} game tersimpan • ${files.size} berkas disimpan • ${installedApps.size} aplikasi terdeteksi pada pemindaian terakhir", "${gameLinks.size} games saved • ${files.size} files stored • ${installedApps.size} apps found in the last scan"))
                                Text(tr("Gunakan navigasi bawah untuk membuka setiap bagian.", "Use the bottom navigation to open each section."), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    item {
                        Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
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
                    Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(tr("Paket Game (2 tautan)", "Game bundles (2 links)"), style = MaterialTheme.typography.titleLarge)
                            Text(tr("Kelompokkan dua tautan yang saling melengkapi dalam satu paket. Contohnya halaman game dan dokumentasi/berkas pendukung.", "Group two related links in one bundle, such as a game page and its supporting files."))
                            OutlinedTextField(
                                value = bundleName,
                                onValueChange = { bundleName = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text(tr("Nama paket", "Bundle name")) },
                                placeholder = { Text(tr("Contoh: Paket RPG Saya", "Example: My RPG Bundle")) }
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
                                        bundleName.isBlank() -> gameLinkMessage = tr("Isi nama paket terlebih dahulu.", "Enter a bundle name first.")
                                        !validHttps(first) || !validHttps(second) -> gameLinkMessage = tr("Kedua tautan harus berupa alamat HTTPS yang valid.", "Both links must be valid HTTPS URLs.")
                                        first == second -> gameLinkMessage = tr("Gunakan dua tautan yang berbeda.", "Use two different links.")
                                        gameBundles.any { it.name.equals(bundleName.trim(), true) } -> gameLinkMessage = tr("Nama paket sudah digunakan.", "That bundle name is already in use.")
                                        else -> {
                                            gameBundles.add(GameLinkBundle(bundleName.trim(), first, second))
                                            persistGameBundles()
                                            bundleName = ""
                                            bundleFirstUrl = ""
                                            bundleSecondUrl = ""
                                            gameLinkMessage = tr("Paket berhasil disimpan.", "Bundle saved successfully.")
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Default.LibraryAdd, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(tr("Simpan paket", "Save bundle"))
                            }
                            Text(tr("Paket hanya mengelompokkan tautan. ZIP/APK tidak dijalankan di WebView dan pemasangan memerlukan persetujuan Android.", "Bundles only group links. ZIP/APK files are not run in WebView, and installation requires Android approval."), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (gameBundles.isNotEmpty()) {
                    item { Text(tr("Paket tersimpan", "Saved bundles"), style = MaterialTheme.typography.titleLarge) }
                    items(gameBundles, key = { "bundle:" + it.name }) { bundle ->
                        Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
                            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(bundle.name, style = MaterialTheme.typography.titleMedium)
                                listOf(bundle.firstUrl, bundle.secondUrl).forEachIndexed { index, url ->
                                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Text(tr("Tautan ${index + 1}: ${Uri.parse(url).host ?: "Situs"}", "Link ${index + 1}: ${Uri.parse(url).host ?: "Website"}"), style = MaterialTheme.typography.bodyMedium)
                                        Text(url, style = MaterialTheme.typography.bodySmall, maxLines = 2)
                                        OutlinedButton(
                                            onClick = {
                                                context.startActivity(
                                                    Intent(context, GameActivity::class.java)
                                                        .putExtra(GameActivity.EXTRA_URL, url)
                                                        .putExtra(GameActivity.EXTRA_DATA_SAVER, dataSaver)
                                                        .putExtra(GameActivity.EXTRA_KEEP_SCREEN_ON, keepScreenOn)
                                                        .putExtra(GameActivity.EXTRA_ENGLISH_LANGUAGE, englishLanguage)
                                                        .putExtra(GameActivity.EXTRA_ORIENTATION, profileFor(url).orientation)
                                                        .putExtra(GameActivity.EXTRA_PERFORMANCE, profileFor(url).performance)
                                                        .putExtra(GameActivity.EXTRA_GENRE, profileFor(url).genre)
                                                        .putExtra(GameActivity.EXTRA_CONTROLS, profileFor(url).controls)
                                                )
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Icon(Icons.Default.OpenInBrowser, contentDescription = null)
                                            Spacer(Modifier.width(8.dp))
                                            Text(tr("Buka tautan ${index + 1} di SafeGame Guard", "Open link ${index + 1} in SafeGame Guard"))
                                        }
                                    }
                                }
                                TextButton(onClick = {
                                    gameBundles.remove(bundle)
                                    persistGameBundles()
                                    gameLinkMessage = tr("Paket dihapus.", "Bundle deleted.")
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
                    Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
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
                                        gameLinkMessage = tr("Link tidak valid. Gunakan alamat HTTPS lengkap.", "Invalid link. Enter a complete HTTPS URL.")
                                    } else if (gameLinks.contains(candidate)) {
                                        gameLinkMessage = tr("Link tersebut sudah ada di daftar.", "That link is already in the list.")
                                    } else {
                                        gameLinks.add(candidate)
                                        gameLinks.sort()
                                        persistGameLinks()
                                        gameLinkInput = ""
                                        gameLinkMessage = tr("Link berhasil disimpan.", "Link saved successfully.")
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
                    Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(Uri.parse(gameUrl).host ?: "Game", style = MaterialTheme.typography.titleMedium)
                                Text(gameUrl, style = MaterialTheme.typography.bodySmall, maxLines = 2)
                                val gameProfile = profileFor(gameUrl)
                                Text(tr("Profil: ${gameProfile.genre} • ${gameProfile.orientation} • ${gameProfile.performance} • kontrol: ${gameProfile.controls} • ukuran: ${if (gameProfile.sizeMb.isBlank()) "belum diketahui" else gameProfile.sizeMb + " MB"}", "Profile: ${gameProfile.genre} • ${gameProfile.orientation} • ${gameProfile.performance} • controls: ${gameProfile.controls} • size: ${if (gameProfile.sizeMb.isBlank()) "unknown" else gameProfile.sizeMb + " MB"}"), style = MaterialTheme.typography.labelSmall)
                                TextButton(onClick = {
                                    val savedProfile = profileFor(gameUrl)
                                    profileTargetUrl = gameUrl
                                    profileGenre = savedProfile.genre
                                    profileOrientation = savedProfile.orientation
                                    profilePerformance = savedProfile.performance
                                    profileSizeMb = savedProfile.sizeMb
                                    profileControls = savedProfile.controls
                                }) { Text(tr("Atur adaptasi game", "Configure game adaptation")) }
                            }
                            IconButton(onClick = {
                                context.startActivity(
                                    Intent(context, GameActivity::class.java)
                                        .putExtra(GameActivity.EXTRA_URL, gameUrl)
                                        .putExtra(GameActivity.EXTRA_DATA_SAVER, dataSaver)
                                        .putExtra(GameActivity.EXTRA_KEEP_SCREEN_ON, keepScreenOn)
                                                            .putExtra(GameActivity.EXTRA_ENGLISH_LANGUAGE, englishLanguage)
                                        .putExtra(GameActivity.EXTRA_ORIENTATION, profileFor(gameUrl).orientation)
                                        .putExtra(GameActivity.EXTRA_PERFORMANCE, profileFor(gameUrl).performance)
                                        .putExtra(GameActivity.EXTRA_GENRE, profileFor(gameUrl).genre)
                                        .putExtra(GameActivity.EXTRA_CONTROLS, profileFor(gameUrl).controls)
                                )
                            }) {
                                Icon(Icons.Default.PlayArrow, contentDescription = tr("Mainkan game", "Play game"))
                            }
                            IconButton(onClick = {
                                gameLinks.remove(gameUrl)
                                persistGameLinks()
                                gameLinkMessage = tr("Link dihapus.", "Link deleted.")
                            }) {
                                Icon(Icons.Default.Delete, contentDescription = tr("Hapus link", "Delete link"))
                            }
                        }
                    }
                }
                item {
                    Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(tr("Pusat Game Terpasang & Pembaruan", "Installed apps & store"), style = MaterialTheme.typography.titleLarge)
                            Text(tr("Pindai aplikasi yang memiliki ikon peluncur. Pilih Periksa di Play Store untuk membuka halaman toko aplikasi. Versi terbaru hanya dapat dipastikan oleh toko atau sumber resmi game.", "Scan apps with launcher icons. Choose View in Store to open the app store page. Only the store or game publisher can confirm the latest version."))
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
                                                }.getOrNull() ?: tr("tidak diketahui", "unknown")
                                                InstalledGameCandidate(label, info.packageName, version)
                                            }.distinctBy { it.packageName }.sortedBy { it.label.lowercase() }
                                        }
                                        installedApps = result
                                        appScanMessage = if (result.isEmpty()) tr("Tidak ada aplikasi peluncur lain yang terdeteksi.", "No other launcher apps were detected.") else tr("${result.size} aplikasi dengan ikon peluncur ditemukan. Daftar ini dapat mencakup aplikasi non-game.", "${result.size} launcher apps found. The list may include non-game apps.")
                                        appScanBusy = false
                                    }
                                },
                                enabled = !appScanBusy,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(if (appScanBusy) tr("Memindai…", "Scanning…") else tr("Pindai aplikasi terpasang", "Scan installed apps"))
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
                                            .onFailure { appScanMessage = tr("Halaman toko tidak dapat dibuka untuk ${app.label}.", "Could not open the store page for ${app.label}.") }
                                    }) { Text(tr("Periksa di toko", "View in store")) }
                                }
                            }
                            Text(tr("Catatan: Android membatasi visibilitas aplikasi. Pemindaian ini menampilkan aplikasi berikon peluncur yang terlihat oleh aplikasi, bukan jaminan seluruh game terpasang. SafeGame Guard tidak mengunduh atau memasang pembaruan diam-diam.", "Note: Android limits app visibility. This scan shows launcher apps visible to this app and may not include every installed game. SafeGame Guard does not silently download or install updates."), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                }
                if (selectedTab == "Unduhan") {
                    item { DownloadCenter(context, dataSaver, englishLanguage, files) { status = it } }
                }
                if (selectedTab == "Keamanan") {
                item {
                    Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(tr("Pusat keamanan berkas", "File safety center"), style = MaterialTheme.typography.titleLarge)
                            Text(tr("Impor berbagai jenis berkas dan hitung SHA-256. ZIP/APK mendapat pemeriksaan struktur/metadata; jenis lain disimpan dan diidentifikasi tanpa dijalankan.", "Import many file types and calculate SHA-256. ZIP/APK receive structure/metadata checks; other types are stored and identified without execution."))
                            if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Default.Add, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(if (busy) tr("Memproses…", "Processing…") else tr("Tambah berbagai jenis berkas", "Add files of any type"))
                            }
                            Text(status, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                }
                if (selectedTab == "Profil") {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(tr("Profil", "Profile"), style = MaterialTheme.typography.headlineSmall)
                            Text(tr("Kelola identitas akun lokal SafeGame Guard dari satu tempat.", "Manage your SafeGame Guard local account in one place."), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    item {
                        Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.AccountCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(30.dp))
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(tr("Akun lokal", "Local account"), style = MaterialTheme.typography.titleLarge)
                                        Text(tr("Tersimpan hanya di perangkat ini", "Stored only on this device"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                if (accountId.isNotBlank()) {
                                    Text(accountName, style = MaterialTheme.typography.titleLarge)
                                    Text("@$accountUsername", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                                    Text(tr("ID akun: $accountId", "Account ID: $accountId"), style = MaterialTheme.typography.bodySmall)
                                    Text(tr("Akun tetap aktif saat aplikasi dibuka kembali. Formulir pembuatan akun tidak akan muncul lagi.", "Your account stays active when the app is reopened. The account-creation form will not appear again."), style = MaterialTheme.typography.bodySmall)
                                    Button(onClick = {
                                        accountNameInput = accountName
                                        accountUsernameInput = accountUsername
                                        accountPasswordInput = ""
                                        accountCurrentPasswordInput = ""
                                        accountNewPasswordInput = ""
                                        accountMessage = ""
                                        showAccountDialog = true
                                    }, modifier = Modifier.fillMaxWidth()) {
                                        Icon(Icons.Default.Edit, contentDescription = null)
                                        Spacer(Modifier.width(8.dp))
                                        Text(tr("Ubah nama atau kata sandi", "Change name or password"))
                                    }
                                } else {
                                    Text(tr("Belum ada akun. Buat akun lokal satu kali untuk menyimpan nama pengguna dan profil di perangkat ini. Tidak memerlukan Gmail atau akun Google.", "No account yet. Create a local account once to save your username and profile on this device. No Gmail or Google account is required."), style = MaterialTheme.typography.bodyMedium)
                                    Button(onClick = {
                                        accountNameInput = ""
                                        accountUsernameInput = ""
                                        accountPasswordInput = ""
                                        accountCurrentPasswordInput = ""
                                        accountNewPasswordInput = ""
                                        accountMessage = ""
                                        showAccountDialog = true
                                    }, modifier = Modifier.fillMaxWidth()) {
                                        Icon(Icons.Default.PersonAdd, contentDescription = null)
                                        Spacer(Modifier.width(8.dp))
                                        Text(tr("Buat akun lokal", "Create local account"))
                                    }
                                }
                                Divider()
                                Text(tr("Keamanan akun", "Account security"), style = MaterialTheme.typography.titleMedium)
                                Text(tr("Kata sandi disimpan sebagai hash dengan salt pada penyimpanan privat aplikasi, bukan sebagai teks biasa. Jangan lupa kata sandimu: akun lokal ini tidak memiliki pemulihan melalui email.", "The password is stored as a salted hash in the app's private storage, not as plain text. Remember your password: this local account has no email-based recovery."), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                    Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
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
                    Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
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
                    Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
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
                    Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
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
                    Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(tr("Tentang SafeGame Guard", "About SafeGame Guard"), style = MaterialTheme.typography.titleLarge)
                            Text(tr("Edisi Android • Pengelola game dan alat pemeriksaan dasar.", "Android edition • Game manager and basic inspection tools."))
                            Text("Versi ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.labelLarge)
                            Text(tr("Pemeriksaan APK/ZIP bukan antivirus penuh. Pengaturan optimisasi mengatur preferensi aplikasi, bukan memaksa peningkatan FPS atau mengubah batas perangkat keras.", "APK/ZIP inspection is not a full antivirus. Optimization settings adjust app preferences; they cannot force higher FPS or change hardware limits."), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (confirmClearStorage) {
                    item {
                        AlertDialog(
                            onDismissRequest = { confirmClearStorage = false },
                            title = { Text(tr("Bersihkan penyimpanan aplikasi?", "Clear app storage?")) },
                            text = { Text(tr("Cache dan semua berkas impor SafeGame Guard akan dihapus. Tautan game tersimpan dan profil akun tidak dihapus.", "The cache and all files imported into SafeGame Guard will be deleted. Saved game links and the local account will remain.")) },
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
                if (files.isEmpty()) item { Text(tr("Belum ada berkas. Gunakan tombol Tambah berkas.", "No files yet. Use the Add files button.")) }
                items(files) { item ->
                    Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(when (item.kind) { "APK" -> Icons.Default.Android; "ZIP" -> Icons.Default.FolderZip; else -> Icons.Default.InsertDriveFile }, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(item.file.name, style = MaterialTheme.typography.titleMedium)
                                    Text("${item.kind} • ${formatBytes(item.size)}", style = MaterialTheme.typography.bodySmall)
                                }
                                IconButton(onClick = {
                                    scope.launch {
                                        busy = true
                                        try {
                                            report = withContext(Dispatchers.IO) { inspect(item, context.packageManager, englishLanguage) }
                                        } catch (error: Exception) {
                                            report = ScanReport(
                                                tr("Pemeriksaan gagal", "Inspection failed"),
                                                listOf(error.message ?: tr("Terjadi kesalahan saat memeriksa berkas.", "An error occurred while inspecting the file.")),
                                                emptyList()
                                            )
                                        } finally {
                                            busy = false
                                        }
                                    }
                                }, enabled = !busy) { Icon(Icons.Default.Security, contentDescription = tr("Periksa", "Inspect")) }
                            }
                            Text("SHA-256: ${item.sha256}", style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                files.remove(item)
                                item.file.delete()
                                status = tr("Berkas dihapus dari SafeGame Guard.", "File removed from SafeGame Guard.")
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
                                OutlinedButton(
                                    onClick = {
                                        val reportText = buildString {
                                            appendLine("SafeGame Guard — Laporan Pemeriksaan")
                                            appendLine(result.title)
                                            appendLine()
                                            appendLine(tr("Rincian:", "Details:"))
                                            result.details.forEach { appendLine("• $it") }
                                            appendLine()
                                            appendLine(tr("Peringatan:", "Warnings:"))
                                            if (result.warnings.isEmpty()) appendLine(tr("Tidak ada indikator struktur yang diperiksa; ini bukan jaminan bebas malware.", "No checked structural indicators were found; this does not guarantee the file is malware-free."))
                                            else result.warnings.forEach { appendLine("! $it") }
                                            appendLine()
                                            appendLine(tr("Catatan: pemeriksaan dasar, bukan antivirus penuh. APK tidak dijalankan atau dipasang.", "Note: basic inspection only, not a full antivirus. APK files are not run or installed."))
                                        }
                                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_SUBJECT, "Laporan SafeGame Guard")
                                            putExtra(Intent.EXTRA_TEXT, reportText)
                                        }
                                        runCatching {
                                            context.startActivity(Intent.createChooser(shareIntent, tr("Bagikan laporan", "Share report")))
                                        }.onFailure {
                                            status = tr("Tidak dapat membuka menu berbagi.", "Could not open the share menu.")
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Default.Share, contentDescription = null)
                                    Spacer(Modifier.width(8.dp))
                                    Text(tr("Bagikan laporan pemeriksaan", "Share inspection report"))
                                }
                                if (result.warnings.isNotEmpty()) {
                                    Text(tr("Perlu ditinjau", "Needs review"), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
                                    result.warnings.forEach { Text("! $it") }
                                } else Text(tr("Tidak ditemukan indikator struktur yang diperiksa. Ini bukan jaminan bebas malware.", "No checked structural indicators were found. This does not guarantee the file is malware-free."))
                            }
                        }
                    }
                }
                item {
                    Text(
                        tr("Catatan: pemeriksaan ini bersifat dasar, bukan antivirus penuh. Jangan instal APK atau membuka file dari sumber yang tidak dipercaya. Aplikasi tidak memaksa menutup aplikasi lain atau menjalankan game.", "Note: this is basic inspection, not a full antivirus. Do not install APKs or open files from untrusted sources. The app does not force-close other apps or run game files."),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                }
            }
            }
        }
    }
    profileTargetUrl?.let { targetUrl ->
        AlertDialog(onDismissRequest = { profileTargetUrl = null }, title = { Text(tr("Profil adaptasi game", "Game adaptation profile")) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(Uri.parse(targetUrl).host ?: targetUrl, style = MaterialTheme.typography.bodySmall)
                val display = context.resources.displayMetrics
                val widthDp = (display.widthPixels / display.density).toInt()
                val heightDp = (display.heightPixels / display.density).toInt()
                Text(tr("Layar perangkat: ${display.widthPixels} × ${display.heightPixels} px (${widthDp} × ${heightDp} dp)", "Device screen: ${display.widthPixels} × ${display.heightPixels} px (${widthDp} × ${heightDp} dp)"), style = MaterialTheme.typography.bodySmall)
                Text(tr("Tampilan WebView menyesuaikan viewport dan orientasi yang dipilih. Situs tetap menentukan tata letak internalnya.", "WebView fits the viewport and selected orientation. The website still controls its internal layout."), style = MaterialTheme.typography.bodySmall)
                Text(tr("Genre", "Genre"), style = MaterialTheme.typography.titleSmall)
                listOf("Auto", "Romance", "RPG", "Action", "Strategy", "Simulation", "Puzzle", "Adventure", "Other").forEach { option ->
                    Row(verticalAlignment = Alignment.CenterVertically) { RadioButton(selected = profileGenre == option, onClick = { profileGenre = option }); Text(option) }
                }
                Text(tr("Orientasi layar", "Screen orientation"), style = MaterialTheme.typography.titleSmall)
                listOf("Auto", "Portrait", "Landscape").forEach { option ->
                    Row(verticalAlignment = Alignment.CenterVertically) { RadioButton(selected = profileOrientation == option, onClick = { profileOrientation = option }); Text(when(option) { "Portrait" -> tr("Potret", "Portrait"); "Landscape" -> tr("Lanskap", "Landscape"); else -> tr("Otomatis", "Auto") }) }
                }
                Text(tr("Mode penggunaan", "Usage mode"), style = MaterialTheme.typography.titleSmall)
                listOf("Economy", "Normal").forEach { option ->
                    Row(verticalAlignment = Alignment.CenterVertically) { RadioButton(selected = profilePerformance == option, onClick = { profilePerformance = option }); Text(if (option == "Economy") tr("Hemat data/cache", "Data/cache saver") else tr("Normal", "Normal")) }
                }
                Text(tr("Profil kontrol yang disarankan", "Suggested control profile"), style = MaterialTheme.typography.titleSmall)
                listOf("Auto", "Touch", "Gamepad Keyboard Map", "On-screen D-pad + A/B").forEach { option ->
                    Row(verticalAlignment = Alignment.CenterVertically) { RadioButton(selected = profileControls == option, onClick = { profileControls = option }); Text(when(option) { "Touch" -> tr("Sentuh bawaan situs", "Website-native touch"); "Gamepad Keyboard Map" -> tr("Gamepad fisik: D-pad + A/B/X/Y", "Physical gamepad: D-pad + A/B/X/Y"); "On-screen D-pad + A/B" -> tr("Tombol layar: arah + A/B", "On-screen buttons: directions + A/B"); else -> tr("Otomatis", "Auto") }) }
                }
                OutlinedTextField(value = profileSizeMb, onValueChange = { profileSizeMb = it.filter { ch -> ch.isDigit() || ch == '.' }.take(8) }, label = { Text(tr("Perkiraan ukuran game (MB, opsional)", "Estimated game size (MB, optional)")) }, supportingText = { Text(tr("Ukuran total tidak selalu bisa diketahui dari tautan web.", "Total size cannot always be determined from a web link.",)) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
                Text(tr("Kontrol layar mengirim tombol arah dan A=Z/B=X saat ditekan. Gamepad fisik memakai D-pad + A/B/X/Y. Semua pemetaan mengirim event keyboard; game web harus mendukung tombol tersebut. Genre seperti dialog/strategi tetap memakai antarmuka sentuh bawaan situs.", "On-screen controls send directions and A=Z/B=X while pressed. Physical gamepad uses D-pad + A/B/X/Y. All mappings send keyboard events; the web game must support those keys. Dialog/strategy genres still use the site's native touch interface."), style = MaterialTheme.typography.bodySmall)
            }
        }, confirmButton = { TextButton(onClick = {
            val key = targetUrl.hashCode().toString()
            adaptationPrefs.edit().putString("${key}_genre", profileGenre).putString("${key}_orientation", profileOrientation).putString("${key}_performance", profilePerformance).putString("${key}_size_mb", profileSizeMb).putString("${key}_controls", profileControls).apply()
            profileTargetUrl = null
            gameLinkMessage = tr("Profil adaptasi disimpan untuk game ini.", "Adaptation profile saved for this game.")
        }) { Text(tr("Simpan", "Save")) } }, dismissButton = { TextButton(onClick = { profileTargetUrl = null }) { Text(tr("Batal", "Cancel")) } })
    }
}


@Composable
private fun DownloadCenter(context: Context, dataSaver: Boolean, englishLanguage: Boolean, files: MutableList<ImportedFile>, onStatus: (String) -> Unit) {
    val prefs = remember { context.getSharedPreferences("safe_downloads", Context.MODE_PRIVATE) }
    val manager = remember { context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager }
    var url by remember { mutableStateOf("") }
    var message by remember(englishLanguage) { mutableStateOf(if (englishLanguage) "Enter a direct HTTPS file URL." else "Masukkan URL berkas HTTPS langsung.") }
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
        Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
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
        Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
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
                                    scope.launch {
                                        val imported = withContext(Dispatchers.IO) {
                                            var destination: File? = null
                                            try {
                                                val uri = manager.getUriForDownloadedFile(record.id)
                                                    ?: throw IllegalArgumentException(tr("Unduhan belum tersedia.", "Download is not available yet."))
                                                val directory = File(context.filesDir, "imports").apply { mkdirs() }
                                                val safeName = record.title.replace(Regex("[^A-Za-z0-9._-]"), "_").take(90)
                                                destination = File(directory, "${System.nanoTime()}_${safeName}")
                                                var copied = 0L
                                                val source = context.contentResolver.openInputStream(uri)
                                                    ?: throw IllegalArgumentException(tr("Berkas tidak dapat dibaca.", "File cannot be read."))
                                                source.use { input ->
                                                    destination!!.outputStream().buffered().use { output ->
                                                        val buffer = ByteArray(8192)
                                                        while (true) {
                                                            val count = input.read(buffer)
                                                            if (count < 0) break
                                                            copied += count
                                                            if (copied > importLimitBytes(context)) {
                                                                throw IllegalArgumentException(tr("Ukuran melebihi ruang kosong yang aman: ${formatBytes(importLimitBytes(context))}.", "File exceeds safe available storage: ${formatBytes(importLimitBytes(context))}."))
                                                            }
                                                            output.write(buffer, 0, count)
                                                        }
                                                    }
                                                }
                                                ImportedFile(destination!!, importedKind(record.title), destination!!.length(), sha256(destination!!))
                                            } catch (error: Exception) {
                                                destination?.delete()
                                                throw error
                                            }
                                        }
                                        if (files.any { it.sha256 == imported.sha256 }) {
                                            withContext(Dispatchers.IO) { imported.file.delete() }
                                            onStatus(tr("Berkas unduhan dilewati karena isinya sudah ada di pustaka.", "Downloaded file skipped because the same content is already in the library."))
                                        } else {
                                            files.add(imported)
                                            onStatus(tr("Berkas unduhan berhasil dimasukkan ke pustaka: ${imported.file.name}", "Downloaded file added to library: ${imported.file.name}"))
                                        }
                                    }
                                }) { Text(tr("Impor untuk diperiksa", "Import into library")) }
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
            tr("Layar: ${metrics.widthPixels} × ${metrics.heightPixels} px • rasio ${"%.2f".format(metrics.widthPixels.toFloat() / metrics.heightPixels.coerceAtLeast(1))}:1 • skala ${"%.1f".format(metrics.density)}x", "Display: ${metrics.widthPixels} × ${metrics.heightPixels} px • aspect ${"%.2f".format(metrics.widthPixels.toFloat() / metrics.heightPixels.coerceAtLeast(1))}:1 • scale ${"%.1f".format(metrics.density)}x"),
            tr("CPU: ${Runtime.getRuntime().availableProcessors()} core terdeteksi • ABI: ${Build.SUPPORTED_ABIS.joinToString()}", "CPU: ${Runtime.getRuntime().availableProcessors()} cores reported • ABI: ${Build.SUPPORTED_ABIS.joinToString()}"),
            tr("Grafis: OpenGL ES ${manager.deviceConfigurationInfo.reqGlEsVersion.let { "%d.%d".format(it shr 16, it and 0xffff) }} (kemampuan yang dilaporkan; bukan nama/model GPU)", "Graphics: OpenGL ES ${manager.deviceConfigurationInfo.reqGlEsVersion.let { "%d.%d".format(it shr 16, it and 0xffff) }} (reported capability; not GPU model)"),
            tr("Batas ukuran impor mengikuti ruang kosong aplikasi, menyisakan 128 MB untuk sistem", "Import size follows free app storage, reserving 128 MB for the system")
        )
    }
    Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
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
    Card(elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) {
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
private fun inspect(item: ImportedFile, packageManager: PackageManager, englishLanguage: Boolean): ScanReport {
    fun tr(id: String, en: String) = if (englishLanguage) en else id
    val details = mutableListOf(
        tr("Jenis berkas: ${item.kind}", "File type: ${item.kind}"),
        tr("Ukuran: ${formatBytes(item.size)}", "Size: ${formatBytes(item.size)}"),
        "SHA-256: ${item.sha256}"
    )
    val warnings = mutableListOf<String>()
    fun warn(message: String) {
        if (warnings.size < 50) warnings += message
    }

    if (item.kind == "ZIP") {
        // Stream local ZIP entries instead of ZipFile: this avoids loading a potentially
        // enormous central directory into memory on low-RAM Android devices.
        val maxEntries = 2000
        val maxEntryBytes = 50L * 1024L * 1024L
        val maxExpandedBytes = 150L * 1024L * 1024L
        try {
            var count = 0
            var expandedBytes = 0L
            var stoppedByLimit = false
            val seenPaths = HashSet<String>()
            val samplePaths = mutableListOf<String>()
            java.util.zip.ZipInputStream(item.file.inputStream().buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    count++
                    val path = entry.name.replace('\\', '/')
                    val normalized = path.trimStart('/')
                    if (samplePaths.size < 30) samplePaths += entry.name.take(120)
                    if (path.startsWith("/") || Regex("^[A-Za-z]:").containsMatchIn(path) ||
                        path.split('/').any { it == ".." } || path.any { it.code == 0 }
                    ) {
                        warn(tr("Nama entri mengandung jalur tidak aman: ${entry.name.take(100)}", "Entry contains an unsafe path: ${entry.name.take(100)}"))
                    }
                    if (!seenPaths.add(normalized)) {
                        warn(tr("Nama entri duplikat ditemukan: ${entry.name.take(100)}", "Duplicate entry name found: ${entry.name.take(100)}"))
                    }
                    val ext = path.substringAfterLast('.', "").lowercase()
                    if (ext in setOf("apk", "dex", "jar", "exe", "bat", "cmd", "ps1", "sh")) {
                        warn(tr("Entri dapat dieksekusi atau dipasang: ${entry.name.take(100)}", "Executable or installable entry: ${entry.name.take(100)}"))
                    }
                    if (ext in setOf("html", "htm", "js", "mjs", "wasm")) {
                        warn(tr("Entri berisi konten web yang dapat dijalankan di browser: ${entry.name.take(100)}", "Entry contains web content that can run in a browser: ${entry.name.take(100)}"))
                    }

                    if (entry.size > maxEntryBytes) {
                        warn(tr("Satu entri melebihi batas pemeriksaan 50 MB.", "An entry exceeds the 50 MB inspection limit."))
                        stoppedByLimit = true
                    }
                    var entryBytes = 0L
                    val buffer = ByteArray(8192)
                    while (!stoppedByLimit) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        entryBytes += read
                        expandedBytes += read
                        if (entryBytes > maxEntryBytes) {
                            warn(tr("Data satu entri melampaui batas 50 MB; pemeriksaan dihentikan.", "One entry expanded beyond 50 MB; inspection was stopped."))
                            stoppedByLimit = true
                        } else if (expandedBytes > maxExpandedBytes) {
                            warn(tr("Data hasil dekompresi melampaui batas 150 MB; pemeriksaan dihentikan.", "Expanded data exceeded the 150 MB limit; inspection was stopped."))
                            stoppedByLimit = true
                        }
                    }
                    // Do not drain a truncated entry after hitting a limit: closeEntry() can
                    // decompress the remainder and defeat the expansion cap.
                    if (!stoppedByLimit) runCatching { zip.closeEntry() }
                    if (entry.size >= 0L && entry.size > maxEntryBytes) stoppedByLimit = true
                    if (count >= maxEntries && !stoppedByLimit) {
                        warn(tr("Jumlah entri mencapai batas pemeriksaan 2.000.", "The inspection limit of 2,000 entries was reached."))
                        stoppedByLimit = true
                    }
                    if (stoppedByLimit) break
                }
            }
            if (count == 0) {
                warn(tr("Tidak ada entri ZIP yang dapat dibaca; arsip mungkin kosong atau tidak valid.", "No readable ZIP entries were found; the archive may be empty or invalid."))
            }
            details += tr("Jumlah entri yang diperiksa: $count", "Entries inspected: $count")
            details += tr("Data yang dibaca secara aman: ${formatBytes(expandedBytes)}", "Data safely read: ${formatBytes(expandedBytes)}")
            if (samplePaths.isNotEmpty()) details += tr("Contoh isi arsip: ${samplePaths.joinToString(", ")}", "Archive samples: ${samplePaths.joinToString(", ")}")
            if (samplePaths.any { it.substringAfterLast('/', it).equals("index.html", true) }) {
                details += tr("index.html ditemukan. Konten arsip tidak dijalankan.", "index.html found. Archive content was not executed.")
            }
            if (stoppedByLimit) details += tr("Pemeriksaan dihentikan saat batas keamanan tercapai.", "Inspection stopped after reaching a safety limit.")
            if (warnings.size >= 50) details += tr("Daftar peringatan dibatasi agar aplikasi tetap responsif.", "Warnings are capped to keep the app responsive.")
        } catch (error: Exception) {
            warn(tr("Struktur ZIP tidak dapat dibaca atau arsip rusak: ${error.message ?: "format tidak valid"}.", "ZIP structure could not be read or the archive is damaged: ${error.message ?: "invalid format"}."))
        }
    } else if (item.kind == "APK") {
        details += tr("Berkas APK terdeteksi. Pemeriksaan membaca metadata paket dan izin; bukan analisis kode atau perilaku.", "APK detected. Inspection reads package metadata and requested permissions, not code or runtime behavior.")
        val packageInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageArchiveInfo(item.file.absolutePath, PackageManager.PackageInfoFlags.of(
                    (PackageManager.GET_PERMISSIONS or PackageManager.GET_SIGNING_CERTIFICATES).toLong()
                ))
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                packageManager.getPackageArchiveInfo(item.file.absolutePath, PackageManager.GET_PERMISSIONS or PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageArchiveInfo(item.file.absolutePath, PackageManager.GET_PERMISSIONS or PackageManager.GET_SIGNATURES)
            }
        } catch (_: Exception) { null }
        if (packageInfo == null) {
            warn(tr("Metadata APK tidak dapat dibaca. Berkas mungkin rusak atau bukan APK yang valid.", "APK metadata could not be read. The file may be damaged or not a valid APK."))
        } else {
            details += tr("Nama paket: ${packageInfo.packageName}", "Package name: ${packageInfo.packageName}")
            details += tr("Versi: ${packageInfo.versionName ?: "tidak dicantumkan"}", "Version: ${packageInfo.versionName ?: "not specified"}")
            val signerBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageInfo.signingInfo?.apkContentsSigners?.map { it.toByteArray() }.orEmpty()
            } else {
                @Suppress("DEPRECATION")
                packageInfo.signatures?.map { it.toByteArray() }.orEmpty()
            }
            if (signerBytes.isEmpty()) {
                warn(tr("Sertifikat penandatangan APK tidak dapat dibaca.", "APK signing certificate could not be read."))
            } else {
                details += tr("Sertifikat penandatangan terdeteksi: ${signerBytes.size}", "Signing certificates detected: ${signerBytes.size}")
                signerBytes.take(5).forEachIndexed { index, bytes ->
                    val fingerprint = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                    details += tr("Sidik jari sertifikat ${index + 1} (SHA-256): $fingerprint", "Certificate fingerprint ${index + 1} (SHA-256): $fingerprint")
                }
                if (signerBytes.size > 5) details += tr("Daftar sertifikat dipersingkat.", "Certificate list shortened.")
            }
            val requested = packageInfo.requestedPermissions?.toList().orEmpty().distinct().sorted()
            details += tr("Jumlah izin yang diminta: ${requested.size}", "Requested permissions: ${requested.size}")
            if (requested.isEmpty()) {
                details += tr("APK tidak mencantumkan izin yang diminta.", "The APK does not list requested permissions.")
            } else {
                val notable = requested.filter { it in setOf(
                    "android.permission.READ_SMS", "android.permission.SEND_SMS", "android.permission.RECEIVE_SMS",
                    "android.permission.READ_CONTACTS", "android.permission.WRITE_CONTACTS", "android.permission.READ_CALL_LOG",
                    "android.permission.RECORD_AUDIO", "android.permission.CAMERA", "android.permission.ACCESS_FINE_LOCATION",
                    "android.permission.ACCESS_BACKGROUND_LOCATION", "android.permission.READ_PHONE_STATE",
                    "android.permission.QUERY_ALL_PACKAGES", "android.permission.REQUEST_INSTALL_PACKAGES",
                    "android.permission.SYSTEM_ALERT_WINDOW"
                ) }
                details += tr("Izin yang perlu ditinjau: ${notable.size}", "Permissions to review: ${notable.size}")
                notable.take(30).forEach { details += it }
                if (notable.isNotEmpty()) warn(tr("APK meminta izin sensitif. Pastikan izin sesuai fungsi aplikasi sebelum memasang.", "The APK requests sensitive permissions. Check that they match the app's purpose before installing."))
                if (requested.size > 30) details += tr("Daftar izin dipersingkat; total izin tetap ${requested.size}.", "Permission list shortened; total permissions: ${requested.size}.")
            }
        }
        warn(tr("APK tidak dijalankan atau dipasang oleh SafeGame Guard.", "SafeGame Guard does not run or install APK files."))
        warn(tr("Pemeriksaan ini tidak memverifikasi isi kode atau perilaku saat aplikasi berjalan.", "This inspection does not verify code contents or runtime behavior."))
    } else {
        details += tr("Jenis berkas umum. Nama, ukuran, dan SHA-256 dicatat; isi tidak dijalankan atau diekstrak.", "General file type. Name, size, and SHA-256 are recorded; contents are not executed or extracted.")
        warn(tr("Pemeriksaan isi khusus hanya tersedia untuk APK dan ZIP.", "Format-specific inspection is only available for APK and ZIP."))
    }
    return ScanReport(tr("Hasil pemeriksaan: ${item.file.name}", "Inspection result: ${item.file.name}"), details, warnings.distinct())
}


private fun hashLocalPassword(password: String, salt: ByteArray): String {
    val spec = PBEKeySpec(password.toCharArray(), salt, 120_000, 256)
    return try {
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        Base64.encodeToString(bytes, Base64.NO_WRAP)
    } finally {
        spec.clearPassword()
    }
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
