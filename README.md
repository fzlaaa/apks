# OTG Print Driver (Android Print Service + USB OTG)

Aplikasi layanan cetak Android native (`PrintService`) dengan dukungan **USB OTG** dan antarmuka *Printing Preferences* bergaya Windows (Layout, Quality, Profiles, dan USB OTG).

## Cara Build Otomatis Tanpa Android Studio (GitHub Actions)
1. Buat repositori baru di GitHub, lalu *upload* seluruh isi folder proyek ini.
2. Buka tab **Actions** di repositori GitHub Anda — *workflow* **Build Android APK** akan berjalan otomatis (atau klik **Run workflow**).
3. Setelah selesai (berwarna hijau), buka *run* tersebut dan unduh *artifact* **`otg-print-driver-debug-apk`** yang berisi `app-debug.apk`.
4. Hubungkan HP/tablet Android dengan **USB debugging** aktif, lalu pasang lewat terminal:
   ```bash
   adb install -r app-debug.apk
   ```

## Cara Pakai di Perangkat Android
1. Aktifkan **OTG Print Driver** di *Settings > Connected devices > Connection preferences > Printing* (atau *Printing* di pengaturan perangkat).
2. Colokkan printer menggunakan kabel USB OTG, setujui izin akses USB, pilih profil/protokol (`ESC_POS`, `TSPL`, `CPCL`, `RAW`), lalu tekan **Test Print** atau cetak langsung dari aplikasi dokumen/PDF.
