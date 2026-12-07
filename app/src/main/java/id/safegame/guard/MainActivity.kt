package id.safegame.guard

import android.app.ActivityManager
import android.content.Context
import android.os.Bundle
import android.os.StatFs
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

data class ImportedFile(val file: File, val kind: String, val size: Long, val sha256: String)
data class ScanReport(val title: String, val details: List<String>, val warnings: List<String>)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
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
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            busy = true
            try {
                val added = withContext(Dispatchers.IO) {
                    uris.mapNotNull { uri ->
                        val name = (uri.lastPathSegment ?: "file").substringAfterLast('/')
                            .substringAfterLast(':').replace(Regex("[^A-Za-z0-9._-]"), "_")
                        val dir = File(context.filesDir, "imports").apply { mkdirs() }
                        val dest = File(dir, "${System.currentTimeMillis()}_$name")
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            dest.outputStream().use { output -> input.copyTo(output) }
                        } ?: return@mapNotNull null
                        val kind = when (dest.extension.lowercase()) {
                            "zip" -> "ZIP"
                            "apk" -> "APK"
                            else -> "FILE"
                        }
                        ImportedFile(dest, kind, dest.length(), sha256(dest))
                    }
                }
                files.addAll(added)
                status = "${added.size} file berhasil diimpor ke penyimpanan aplikasi."
            } catch (e: Exception) {
                status = "Impor gagal: ${e.message ?: "kesalahan file"}"
            } finally { busy = false }
        }
    }

    MaterialTheme {
        Scaffold(topBar = {
            TopAppBar(title = { Text("SafeGame Guard") }, actions = {
                Icon(Icons.Default.Shield, contentDescription = "Perlindungan")
                Spacer(Modifier.width(12.dp))
            })
        }) { padding ->
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    Card {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Pusat keamanan berkas", style = MaterialTheme.typography.titleLarge)
                            Text("Impor, identifikasi, hitung SHA-256, dan periksa struktur ZIP/APK tanpa menjalankan berkas.")
                            Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Default.Add, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(if (busy) "Memproses…" else "Tambah berkas ZIP / APK")
                            }
                            Text(status, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                item { DeviceStatus(context) }
                item { Text("Berkas tersimpan", style = MaterialTheme.typography.titleLarge) }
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
                                        report = withContext(Dispatchers.IO) { inspect(item) }
                                        busy = false
                                    }
                                }, enabled = !busy) { Icon(Icons.Default.Security, contentDescription = "Periksa") }
                            }
                            Text("SHA-256: ${item.sha256}", style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                files.remove(item)
                                item.file.delete()
                                status = "Berkas dihapus dari SafeGame Guard."
                            }) { Text("Hapus dari aplikasi") }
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
                                    Text("Perlu ditinjau", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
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

@Composable
private fun DeviceStatus(context: Context) {
    val storage = remember {
        val stat = StatFs(context.filesDir.absolutePath)
        val total = stat.totalBytes
        val free = stat.availableBytes
        "Penyimpanan perangkat: ${formatBytes(total - free)} terpakai dari ${formatBytes(total)}"
    }
    val memory = remember {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        "RAM tersedia: ${formatBytes(info.availMem)} dari ${formatBytes(info.totalMem)}"
    }
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Status perangkat", style = MaterialTheme.typography.titleMedium)
            Text(storage)
            Text(memory)
        }
    }
}

private fun inspect(item: ImportedFile): ScanReport {
    val details = mutableListOf("Jenis berkas: ${item.kind}", "Ukuran: ${formatBytes(item.size)}", "SHA-256: ${item.sha256}")
    val warnings = mutableListOf<String>()
    if (item.kind == "ZIP") {
        try {
            ZipFile(item.file).use { zip ->
                val entries = zip.entries()
                var count = 0
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    count++
                    val path = entry.name.replace('\\', '/')
                    if (path.startsWith("/") || path.split('/').any { it == ".." }) {
                        warnings += "Nama entri mengandung jalur tidak aman: ${entry.name.take(100)}"
                    }
                    val ext = path.substringAfterLast('.', "").lowercase()
                    if (ext in setOf("apk", "dex", "jar", "exe", "bat", "cmd", "ps1", "sh")) {
                        warnings += "Entri dapat dieksekusi atau dipasang: ${entry.name.take(100)}"
                    }
                    if (count >= 5000) {
                        warnings += "Jumlah entri sangat banyak; pemeriksaan dihentikan pada 5.000 entri."
                        break
                    }
                }
                details += "Jumlah entri yang diperiksa: $count"
            }
        } catch (_: Exception) {
            warnings += "Struktur ZIP tidak dapat dibaca atau arsip rusak."
        }
    } else if (item.kind == "APK") {
        details += "Berkas APK terdeteksi. Pemeriksaan dasar belum memvalidasi sertifikat atau perilaku aplikasi."
        warnings += "APK tidak dijalankan atau dipasang oleh SafeGame Guard."
    } else {
        warnings += "Ekstensi bukan ZIP atau APK; pemeriksaan struktur terbatas."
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
