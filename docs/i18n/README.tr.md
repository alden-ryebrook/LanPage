# 轻页 LanPage 0.0.2

轻页 LanPage, web yönetim paneli olan bir LAN statik web sitesi sunucusudur: Android telefonu, Windows PC’yi veya Linux cihazı aynı Wi‑Fi’daki tüm cihazların erişebileceği küçük bir web sunucusuna dönüştürür.

## Özellikler

- Çoklu site barındırma: her site `http://cihaz-ip:port/site/` altında; ana sayfa, klasör listesi, tek dosya paylaşımı, özel alan adı ve yerel IP bağlama desteklenir.
- Web yönetim paneli: `/admin/` siteleri, erişim denetimini, ziyaretçileri, denetim günlüklerini, canlı istekleri, ağ araçlarını, HTTPS’yi, NAS’ı ve tek tıkla dağıtımı yönetir.
- Çevrimiçi görüntüleyici: resim, ses/video, PDF, metin ve Markdown önizleme; salt okunur ZIP gezinme ve dosya karması doğrulama.
- LAN NAS: `/nas/` altında gezinme, yükleme, indirme ve klasör oluşturma; yalnızca LAN ve loopback erişimi.
- Ağ araçları: hız testi, IP/port denetimi, etkin Ping, gelen Ping izleme, LAN mesafe tahmini ve uygulama katmanı güvenlik duvarı.
- 22 dil: 22 dilli yerleşik arayüz; Android yerel Android View kullanmaya devam eder (Miuix/Compose kabuğu yok).

## Proje yapısı

```text
LanPageNative/   Android + shared server core + web admin assets
LanPageWinJvm/   Windows / Linux desktop (JVM + Swing native UI)
docs/i18n/       README translations (22 languages)
VERSION          0.0.2
```

## Derleme

```bash
cd LanPageWinJvm && bash build.sh
cd LanPageNative && bash scripts/build-android.sh
```

## Sürüm

Güncel ortak sürüm: **0.0.2** (Android `versionName=0.0.2` / `versionCode=1`; masaüstü `KERNEL_VERSION` / `APP_VERSION`; web yönetimi `v0.0.2`).

## License

[MIT](../../LICENSE)

## Güvenlik ve Sorumluluk Reddi Bildirimi

Bu proje "OLDUĞU GİBİ", açık veya zımni hiçbir garanti olmaksızın sunulur. Yalnızca yasal olarak yetkili olduğunuz ağ ve cihazlarda kullanın; yetkisiz erişim, saldırı veya başkalarının haklarını ihlal için kullanmayın. Tüm risk ve sonuçlar kullanıcıya aittir; yasaların izin verdiği azami ölçüde geliştiriciler ve katkıda bulunanlar sorumluluk kabul etmez. Tam şartlar için DISCLAIMER.md ve SECURITY.md dosyalarına bakın.

[完整条款 / Full disclaimer](../../DISCLAIMER.md) · [安全策略 / Security policy](../../SECURITY.md)
