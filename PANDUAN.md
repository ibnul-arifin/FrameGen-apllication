# FrameGen Root - Panduan Build & Pakai

## 1. Build APK (tanpa PC / tanpa Android Studio)
1. Buat repo GitHub baru (private juga boleh), upload SELURUH isi folder proyek ini
   (termasuk folder `.github`).
2. Buka tab **Actions** > workflow **Build APK** > tunggu hijau (~4 menit).
3. Unduh artifact **FrameGen-APK** > ekstrak > `app-debug.apk`.
4. Ganti nama jadi `FrameGen.apk`, taruh di `/sdcard/Download/`.
   Modul Magisk akan memasangnya otomatis saat Action pertama.

Alternatif: buka folder ini di Android Studio > Build > Build APK.

## 2. Cara kerja (jujur & teknis)
Game (misal 60 FPS) -> layar 120Hz.
1. Layar direkam via MediaProjection -> SurfaceTexture (GPU, zero-copy).
2. Tiap frame baru C dengan frame sebelumnya P:
   - Motion estimation block 8x8 (3 tingkat pencarian, +-15 px) di fragment shader.
   - Frame tengah = P digeser -MV/2 dan C digeser +MV/2, dirata-rata.
   - Match buruk (oklusi/scene cut) -> fallback blend aman (tanpa ghosting berat).
3. Overlay fullscreen menampilkan: [frame tengah] lalu [frame C] => 2 frame per 1 frame game.
4. Overlay ditandai skip-screenshot agar tidak ikut terekam (mencegah feedback loop),
   sentuhan menembus overlay (butuh `block_untrusted_touches=0`, diatur modul).

## 3. Batas yang HARUS dipahami
- Ini menggandakan FPS TAMPILAN (yang mata lihat), bukan FPS render game.
- Syarat: refresh layar >= 1.6x FPS game. Contoh sah: layar 120Hz + game 60.
  Game 60 di layar 60Hz tidak mungkin digandakan.
- Latensi input bertambah ~1 frame game (8-16ms). Tidak cocok untuk game kompetitif.
- Artefak (ghosting/warping) muncul di objek bergerak cepat & HUD transparan.
- Beban GPU naik (capture + 2 pass shader). Pakai skala 75% / 50% bila panas.
- Android 14+: dialog rekam layar bisa muncul; pilih "Seluruh layar" lalu Mulai.
- Layar yang diam = tidak ada frame baru = overlay diam (normal).

## 4. Troubleshooting
- Layar membeku / gambar tidak berubah: skip-screenshot tidak didukung ROM-mu
  (loop capture). Android 14+: pilih "Satu aplikasi" di dialog dan pilih game.
- Sentuhan tidak masuk game: jalankan `su -c "settings put global block_untrusted_touches 0"`.
- Overlay tidak muncul: `su -c "appops set com.framegen.root SYSTEM_ALERT_WINDOW allow"`.
- Notifikasi menampilkan `game X -> tampil Y`; Y harus ~2x X. Jika Y==X, kondisi
  refresh/FPS belum memenuhi aturan di atas.

## 5. v3.0 - Auto per-game
- Action sekarang menyalakan service dalam mode "menunggu". Watcher root memantau app di layar
  tiap 2 detik: game yang ada di `/data/adb/framegen/games.conf` -> overlay ON dengan profil
  game itu (skala capture, kualitas, pengali); app lain / launcher -> overlay OFF (nol beban).
- Tambah game: `su -c "framegen add com.nama.paket seimbang"`; lihat daftar: `framegen list`.
  Cari nama paket: `su -c "pm list packages | grep -i nama"`.
- Motion estimation baru bersifat prediktif (memakai vektor frame sebelumnya + tetangga):
  ~2x lebih sedikit kandidat dibanding v2, ditambah setengah resolusi.
- Pengatur beban otomatis L0-L3 tetap aktif.
