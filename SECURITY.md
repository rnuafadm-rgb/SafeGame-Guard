# Security Policy — SafeGame Guard

## Status dukungan

Laporkan dugaan kerentanan yang memengaruhi versi yang masih tersedia di repositori ini. Build debug/preview bukan rilis produksi dan belum melalui audit keamanan independen.

## Cara melaporkan

Buka halaman repositori GitHub dan hubungi pemelihara melalui kanal kontak profil GitHub terlebih dahulu. Jangan mengunggah bukti eksploitasi, data pribadi, token, atau detail yang dapat membahayakan pengguna ke issue publik. Sertakan versi aplikasi, versi Android, model perangkat, langkah reproduksi yang aman, dan dampak yang teramati.

## Ruang lingkup keamanan

- Izin Android dan konfigurasi manifest.
- Penanganan tautan HTTPS dan WebView.
- Impor, penyimpanan, dan pemeriksaan ZIP/APK.
- Alur build, checksum, dan distribusi artefak.

## Batasan yang diketahui

- Pemeriksaan APK belum memverifikasi sertifikat penandatangan, kode, atau perilaku runtime.
- Pemeriksaan ZIP hanya memeriksa metadata struktur dan batas ukuran; bukan analisis malware.
- Game web berasal dari situs pihak ketiga dan dapat memiliki risiko sendiri.
- Build debug tidak boleh dianggap sebagai rilis produksi atau bukti sertifikasi Google Play Protect.

Terima kasih telah membantu menjaga keamanan pengguna.
