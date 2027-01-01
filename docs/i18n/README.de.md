# LanPage 0.0.1

LanPage ist ein statischer LAN-Webserver mit Web-Verwaltungsoberfläche: Android-Smartphone, Windows-PC oder Linux-Gerät werden zu einem kleinen Webserver für alle Geräte im selben WLAN.

## Funktionen

- Multi-Site-Hosting: jede Seite läuft unter `http://geräte-ip:port/seite/` mit Startseite, Verzeichnisliste, Einzeldateifreigabe, eigener Domain und lokaler IP-Bindung.
- Web-Admin: `/admin/` verwaltet Seiten, Zugriffskontrolle, Besucherlisten, Audit-Logs, Live-Anfragen, Netzwerktools, HTTPS, NAS und Ein-Klick-Deployment.
- Online-Viewer: Vorschau für Bilder, Audio/Video, PDF, Text und Markdown; ZIP nur lesen und Datei-Hashes prüfen.
- LAN-NAS: unter `/nas/` durchsuchen, hochladen, herunterladen und Ordner anlegen; nur LAN und Loopback erlaubt.
- Netzwerktools: Geschwindigkeitstest, IP-/Portprüfung, aktives Ping, eingehende Ping-Überwachung, LAN-Entfernungsschätzung und Anwendungs-Firewall.
- 22 Sprachen: 22 UI-Sprachen integriert; Android nutzt weiterhin native Android-Views (kein Miuix/Compose-Skin).

## Projektstruktur

```text
LanPageNative/   Android + núcleo compartido + recursos web
LanPageWinJvm/   Windows / Linux escritorio (JVM + Swing nativo)
docs/i18n/       README en 22 idiomas
VERSION          0.0.1
```

## Build

```bash
cd LanPageWinJvm && bash build.sh
cd LanPageNative && bash scripts/build-android.sh
```

## Version

Aktuelle einheitliche Version: **0.0.1** (Android `versionName=0.0.1` / `versionCode=1`; Desktop `KERNEL_VERSION` / `APP_VERSION`; Web-Admin `v0.0.1`).

## License

[MIT](../../LICENSE)

## Sicherheits- und Haftungshinweis

Dieses Projekt wird „WIE BESEHEN“ ohne ausdrückliche oder stillschweigende Gewährleistung bereitgestellt. Nutzen Sie es nur in rechtlich autorisierten Netzwerken und auf autorisierten Geräten; kein unbefugter Zugriff, keine Angriffe und keine Verletzung von Rechten Dritter. Risiken und Folgen trägt der Nutzer; im gesetzlich zulässigen Umfang haften Entwickler und Mitwirkende nicht. Vollständige Bedingungen siehe DISCLAIMER.md und SECURITY.md.

[完整条款 / Full disclaimer](../../DISCLAIMER.md) · [安全策略 / Security policy](../../SECURITY.md)
