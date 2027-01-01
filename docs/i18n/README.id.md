# 轻页 LanPage 0.0.1

轻页 LanPage adalah server situs web statis LAN dengan panel admin web: ubah ponsel Android, PC Windows, atau perangkat Linux menjadi server web kecil yang bisa diakses dari perangkat lain di Wi‑Fi yang sama.

## Fitur

- Hosting multi-situs: setiap situs tersedia di `http://ip-perangkat:port/situs/`, dengan halaman utama, daftar folder, berbagi satu file, domain khusus, dan pengikatan IP lokal.
- Panel admin web: `/admin/` mengelola situs, kontrol akses, daftar tamu, log audit, permintaan langsung, alat jaringan, HTTPS, NAS, dan deploy sekali klik.
- Penampil online: pratinjau gambar, audio/video, PDF, teks, dan Markdown; jelajahi ZIP hanya-baca dan verifikasi hash file.
- NAS LAN: jelajahi, unggah, unduh, dan buat folder di `/nas/`; hanya untuk LAN dan loopback.
- Alat jaringan: uji kecepatan, cek IP/port, Ping aktif, pemantau Ping masuk, perkiraan jarak LAN, dan firewall lapisan aplikasi.
- 22 bahasa: antarmuka bawaan 22 bahasa; Android tetap memakai View native Android (tanpa skin Miuix/Compose).

## Struktur proyek

```text
LanPageNative/   Android + shared server core + web admin assets
LanPageWinJvm/   Windows / Linux desktop (JVM + Swing native UI)
docs/i18n/       README translations (22 languages)
VERSION          0.0.1
```

## Build

```bash
cd LanPageWinJvm && bash build.sh
cd LanPageNative && bash scripts/build-android.sh
```

## Versi

Versi terpadu saat ini: **0.0.1** (Android `versionName=0.0.1` / `versionCode=1`; desktop `KERNEL_VERSION` / `APP_VERSION`; admin web `v0.0.1`).

## License

[MIT](../../LICENSE)

## Pemberitahuan Keamanan & Penafian

Proyek ini disediakan "SEBAGAIMANA ADANYA", tanpa jaminan tersurat maupun tersirat. Gunakan hanya pada jaringan dan perangkat yang Anda berwenang secara hukum; jangan gunakan untuk akses tidak sah, serangan, atau pelanggaran hak orang lain. Semua risiko dan akibat ditanggung pengguna; sejauh diizinkan hukum, pengembang dan kontributor tidak bertanggung jawab. Lihat DISCLAIMER.md dan SECURITY.md untuk ketentuan lengkap.

[完整条款 / Full disclaimer](../../DISCLAIMER.md) · [安全策略 / Security policy](../../SECURITY.md)
