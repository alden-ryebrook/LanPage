# LanPage 0.0.2

LanPage è un server di siti statici per LAN con pannello di amministrazione web: trasforma un telefono Android, un PC Windows o un dispositivo Linux in un piccolo server raggiungibile da qualsiasi dispositivo sulla stessa Wi‑Fi.

## Funzionalità

- Hosting multi-sito: ogni sito è pubblicato su `http://ip-dispositivo:porta/sito/`, con pagina iniziale, elenco cartelle, condivisione di singoli file, dominio personalizzato e associazione IP locale.
- Pannello web: `/admin/` gestisce siti, controllo accessi, visitatori, log di audit, richieste in tempo reale, strumenti di rete, HTTPS, NAS e distribuzione con un clic.
- Visualizzatore online: anteprima di immagini, audio/video, PDF, testo e Markdown; esplorazione ZIP in sola lettura e verifica hash.
- NAS LAN: sfoglia, carica, scarica e crea cartelle in `/nas/`; consentito solo da LAN e loopback.
- Strumenti di rete: test velocità, controllo IP/porte, Ping attivo, monitor Ping in ingresso, stima distanza LAN e firewall applicativo.
- 22 lingue: interfaccia integrata in 22 lingue; Android mantiene le viste native Android (senza skin Miuix/Compose).

## Struttura

```text
LanPageNative/   Android + núcleo compartido + recursos web
LanPageWinJvm/   Windows / Linux escritorio (JVM + Swing nativo)
docs/i18n/       README en 22 idiomas
VERSION          0.0.2
```

## Compilazione

```bash
cd LanPageWinJvm && bash build.sh
cd LanPageNative && bash scripts/build-android.sh
```

## Versione

Versione unificata attuale: **0.0.2** (Android `versionName=0.0.2` / `versionCode=1`; desktop `KERNEL_VERSION` / `APP_VERSION`; pannello web `v0.0.2`).

## License

[MIT](../../LICENSE)

## Avviso di sicurezza ed esclusione di responsabilità

Questo progetto è fornito "COSÌ COM’È", senza garanzie espresse o implicite. Usalo solo su reti e dispositivi per cui sei legalmente autorizzato; non usarlo per accessi non autorizzati, attacchi o violazioni dei diritti altrui. I rischi e le conseguenze sono a carico dell’utente; nei limiti consentiti dalla legge, sviluppatori e contributori non si assumono alcuna responsabilità. Consulta DISCLAIMER.md e SECURITY.md per i termini completi.

[完整条款 / Full disclaimer](../../DISCLAIMER.md) · [安全策略 / Security policy](../../SECURITY.md)
