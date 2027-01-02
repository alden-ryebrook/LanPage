# 轻页 LanPage 0.0.2

轻页 LanPage to serwer statycznych stron dla sieci LAN z panelem administracji web: zamień telefon Android, komputer z Windows lub urządzenie Linux w mały serwer dostępny dla każdego urządzenia w tej samej sieci Wi‑Fi.

## Funkcje

- Hosting wielu stron: każda strona pod `http://ip-urządzenia:port/strona/`, z stroną główną, listą katalogów, udostępnianiem pliku, własną domeną i powiązaniem lokalnego IP.
- Panel web: `/admin/` zarządza stronami, kontrolą dostępu, gośćmi, dziennikiem audytu, żądaniami na żywo, narzędziami sieciowymi, HTTPS, NAS i wdrażaniem jednym kliknięciem.
- Przeglądarka online: podgląd obrazów, audio/wideo, PDF, tekstu i Markdown; przeglądanie ZIP tylko do odczytu i weryfikacja skrótów plików.
- LAN NAS: przeglądanie, wysyłanie, pobieranie i tworzenie folderów w `/nas/`; tylko LAN i loopback.
- Narzędzia sieciowe: test prędkości, sprawdzanie IP/portów, aktywny Ping, monitor Ping przychodzącego, szacowanie odległości LAN i firewall aplikacyjny.
- 22 języki: wbudowany interfejs w 22 językach; Android pozostał na natywnych Android Views (bez skórki Miuix/Compose).

## Struktura projektu

```text
LanPageNative/   Android + shared server core + web admin assets
LanPageWinJvm/   Windows / Linux desktop (JVM + Swing native UI)
docs/i18n/       README translations (22 languages)
VERSION          0.0.2
```

## Kompilacja

```bash
cd LanPageWinJvm && bash build.sh
cd LanPageNative && bash scripts/build-android.sh
```

## Wersja

Aktualna wspólna wersja: **0.0.2** (Android `versionName=0.0.2` / `versionCode=1`; desktop `KERNEL_VERSION` / `APP_VERSION`; panel web `v0.0.2`).

## License

[MIT](../../LICENSE)

## Oświadczenie o bezpieczeństwie i wyłączenie odpowiedzialności

Projekt jest udostępniany "TAK JAK JEST", bez jakichkolwiek gwarancji wyraźnych lub dorozumianych. Używaj go tylko w sieciach i na urządzeniach, do których masz legalne uprawnienie; nie używaj go do nieautoryzowanego dostępu, ataków ani naruszania praw innych osób. Wszelkie ryzyko i skutki ponosi użytkownik; w maksymalnym zakresie dozwolonym przez prawo twórcy i współtwórcy nie ponoszą odpowiedzialności. Pełne warunki w DISCLAIMER.md i SECURITY.md.

[完整条款 / Full disclaimer](../../DISCLAIMER.md) · [安全策略 / Security policy](../../SECURITY.md)
