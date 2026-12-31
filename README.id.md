<p align="center"><img src="docs/images/idromac-icon.svg" width="128" alt="Ikon iDroMac"></p>

<h1 align="center">iDroMac</h1>
<p align="center">by BxiiDN</p>
<p align="center"><a href="README.md">English</a> · Bahasa Indonesia</p>

iDroMac menjalankan macOS Apple silicon di HP dan tablet Android. macOS dipasang dari dalam aplikasi, langsung dari server Apple.

![Launcher iDroMac](docs/images/launcher.png)

**[Unduh APK](https://github.com/BxiiDN/iDroMac/releases/latest)**

## Fitur

- **Launcher dengan karakter.** Setiap Mac adalah monitor berwajah: tidur saat mati, bangun saat berjalan, dan bertanda jeda saat ditangguhkan, di atas gambar terakhir di layarnya. Tiap versi macOS punya warna dan pemandangan sendiri.
- **Dock** yang ikonnya membesar mengikuti jari.
- **Delapan tema:** Gelap, Terang, Hitam (untuk layar OLED), Laut, Hutan, Senja, Kertas, dan Sakura. Bisa juga mengikuti mode gelap Android.
- **Cek Device** (Device Check). Memeriksa prosesor, memori, penyimpanan, dan GPU, lalu menilai tiap versi macOS dari 12 sampai 27: Baik, Terbatas, Perlu tindakan, atau Tidak.
- **Langkah** (Steps). Panduan dari memeriksa perangkat sampai Mac berjalan. Aplikasi tahu langkah mana yang sudah selesai dan membuka langkah berikutnya.
- **Pemasangan di latar belakang.** Buka aplikasi lain atau matikan layar selama macOS diunduh dan dipasang. Kalau koneksi putus, aplikasi menunggu, lalu unduhan dilanjutkan dari posisi terakhir, juga setelah aplikasi tertutup.
- **Pengaturan yang disarankan** untuk versi macOS yang dipilih: memori, inti CPU, ukuran disk, resolusi, mesin, dan driver.
- **Penyiapan macOS dari aplikasi.** Bahasa, wilayah, dan akun dijawab sebelum Mac dinyalakan.
- **Tangguhkan dan lanjutkan**, pembesaran disk, menu Wi-Fi dan Akun Apple, mengetik teks yang disalin.
- **Sentuhan** langsung, asli, atau seperti trackpad, dengan gulir dua jari.
- **Driver GPU.** Aplikasi mencoba driver yang cocok untuk GPU Anda, memeriksa apakah gambarnya benar, mengukur kecepatannya, lalu mengatur Mac dengan yang terbaik. Turnip juga bisa diunduh atau diimpor sendiri.
- **Tujuh bahasa:** Inggris (bawaan), Indonesia, Jepang, Mandarin (sederhana), Thai, Mandarin Hong Kong, dan Filipina. Gantinya di Pengaturan. Terjemahannya belum diperiksa penutur asli, jadi koreksi sangat diterima.

![Mac ditangguhkan, macOS 27, tema Sakura, dan Mac yang berjalan](docs/images/launcher-lain.png)

![Langkah: panduan membuat Mac sendiri](docs/images/steps.png)

![Pengaturan dalam enam tema](docs/images/tema.png)

<sub>Gambar dibuat dari tes tampilan di komputer, dengan Mac contoh.</sub>

## Kebutuhan

| | |
|---|---|
| Android | 13 ke atas, 64-bit |
| CPU | ARMv8.2 dengan FP16 dan dot product (kira-kira Snapdragon 845 ke atas) |
| GPU | Vulkan 1.2. Di Adreno dengan driver lama, pasang Turnip dari aplikasi. Belum ada Mac yang terlihat berjalan di Mali, Xclipse, atau PowerVR. |
| Memori | 8 GB ke atas |
| Penyimpanan | Sekitar 33 sampai 53 GB kosong saat memasang, tergantung versi macOS |

Penilaian di Cek Device bersumber dari pengukuran di dua perangkat, yaitu Galaxy Z Fold7 dan Xiaomi Pad 6. Untuk perangkat lain nilainya perkiraan.

## Isi repo

| Folder | Isi |
|---|---|
| `android/` | Aplikasinya (Java, tanpa Gradle) |
| `crates/` | Bagian GPU (Rust) |
| `shaders/` | Penerjemah shader Metal ke Vulkan (Rust) |
| `engine/` | Mesin yang menjalankan macOS (C) |

Cara membangun: `./build-all.sh`, lihat [docs/BUILDING.id.md](docs/BUILDING.id.md).

## Lisensi dan kredit

GPL-3.0-or-later ([LICENSE](LICENSE)). iDroMac adalah versi modifikasi dari [Hiramasa](https://github.com/ushiushim0/Hiramasa) karya ushiushim0, diubah oleh BxiiDN sejak 26 Desember 2026. Mesinnya berasal dari [Henge](https://github.com/Leviidev/Henge) karya Leviidev, dan penerjemah shadernya dari [metal2vulkan](https://github.com/steelbrain/metal2vulkan) karya steelbrain. Pembesaran disk dan sinyal penyegaran layar terinspirasi dari [iDream](https://github.com/JacobSalih/iDream). Daftar lengkapnya di [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

iDroMac tidak berafiliasi dengan atau didukung oleh Apple. macOS dan boot ROM adalah milik Apple dan tidak disertakan; aplikasi mengunduhnya langsung dari Apple. Lisensi macOS hanya mengizinkan virtualisasi di perangkat keras bermerek Apple, dan mematuhinya adalah tanggung jawab Anda.
