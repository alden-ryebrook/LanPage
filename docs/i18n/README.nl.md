# 轻页 LanPage 0.0.1

轻页 LanPage is een statische LAN-webserver met webbeheerpaneel: maak van een Android-telefoon, Windows-pc of Linux-apparaat een kleine webserver die bereikbaar is vanaf elk apparaat op dezelfde Wi‑Fi.

## Functies

- Meerdere sites hosten: elke site staat op `http://apparaat-ip:poort/site/`, met startpagina, mapoverzicht, enkel bestand delen, eigen domein en lokale IP-binding.
- Webbeheerpaneel: `/admin/` beheert sites, toegangscontrole, bezoekers, auditlogboeken, live verzoeken, netwerktools, HTTPS, NAS en implementatie met één klik.
- Online viewer: voorbeeld van afbeeldingen, audio/video, PDF, tekst en Markdown; ZIP alleen-lezen bekijken en bestandshashes controleren.
- LAN-NAS: bladeren, uploaden, downloaden en mappen maken in `/nas/`; alleen LAN en loopback toegestaan.
- Netwerktools: snelheidstest, IP-/poortcontrole, actieve Ping, inkomende Ping-monitor, LAN-afstandsschatting en applicatiefirewall.
- 22 talen: 22 UI-talen ingebouwd; Android blijft native Android Views gebruiken (geen Miuix/Compose-skin).

## Projectstructuur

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

## Versie

Huidige gezamenlijke versie: **0.0.1** (Android `versionName=0.0.1` / `versionCode=1`; desktop `KERNEL_VERSION` / `APP_VERSION`; webbeheer `v0.0.1`).

## License

[MIT](../../LICENSE)

## Beveiligings- en disclaimer kennisgeving

Dit project wordt geleverd "ZOALS HET IS", zonder expliciete of impliciete garanties. Gebruik het alleen op netwerken en apparaten waarvoor je wettelijk bevoegd bent; gebruik het niet voor ongeautoriseerde toegang, aanvallen of schending van rechten van anderen. Alle risico's en gevolgen zijn voor de gebruiker; voor zover wettelijk toegestaan zijn ontwikkelaars en bijdragers niet aansprakelijk. Zie DISCLAIMER.md en SECURITY.md voor de volledige voorwaarden.

[完整条款 / Full disclaimer](../../DISCLAIMER.md) · [安全策略 / Security policy](../../SECURITY.md)
