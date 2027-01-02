# 轻页 LanPage 0.0.2

轻页 LanPage ialah pelayan laman web statik LAN dengan panel pentadbir web: jadikan telefon Android, PC Windows atau peranti Linux sebagai pelayan web kecil yang boleh diakses dari peranti lain pada Wi‑Fi sama.

## Ciri

- Penghosotan berbilang laman: setiap laman di `http://ip-peranti:port/laman/`, dengan halaman utama, senarai folder, perkongsian fail tunggal, domain tersuai dan ikatan IP setempat.
- Panel pentadbir web: `/admin/` mengurus laman, kawalan akses, pelawat, log audit, permintaan langsung, alat rangkaian, HTTPS, NAS dan penggunaan sekali klik.
- Pemapar dalam talian: pratonton imej, audio/video, PDF, teks dan Markdown; semak imbas ZIP baca sahaja dan pengesahan hash fail.
- NAS LAN: semak imbas, muat naik, muat turun dan buat folder dalam `/nas/`; hanya LAN dan loopback dibenarkan.
- Alat rangkaian: ujian kelajuan, semakan IP/port, Ping aktif, pemantau Ping masuk, anggaran jarak LAN dan tembok api aplikasi.
- 22 bahasa: antara muka terbina dengan 22 bahasa; Android kekal menggunakan View natif Android (tiada kulit Miuix/Compose).

## Struktur projek

```text
LanPageNative/   Android + shared server core + web admin assets
LanPageWinJvm/   Windows / Linux desktop (JVM + Swing native UI)
docs/i18n/       README translations (22 languages)
VERSION          0.0.2
```

## Bina

```bash
cd LanPageWinJvm && bash build.sh
cd LanPageNative && bash scripts/build-android.sh
```

## Versi

Versi bersatu semasa: **0.0.2** (Android `versionName=0.0.2` / `versionCode=1`; desktop `KERNEL_VERSION` / `APP_VERSION`; pentadbir web `v0.0.2`).

## License

[MIT](../../LICENSE)

## Notis Keselamatan & Penafian

Projek ini disediakan "SEBAGAIMANA ADANYA", tanpa sebarang jaminan nyata atau tersirat. Gunakan hanya pada rangkaian dan peranti yang anda sah secara undang-undang; jangan gunakan untuk akses tanpa kebenaran, serangan atau pelanggaran hak orang lain. Semua risiko dan kesan ditanggung oleh pengguna; setakat yang dibenarkan undang-undang, pembangun dan penyumbang tidak bertanggungjawab. Lihat DISCLAIMER.md dan SECURITY.md untuk syarat penuh.

[完整条款 / Full disclaimer](../../DISCLAIMER.md) · [安全策略 / Security policy](../../SECURITY.md)
