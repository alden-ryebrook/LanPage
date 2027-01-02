# LanPage 0.0.2

LanPage est un serveur de sites statiques pour réseau local avec panneau d’administration web : transformez un téléphone Android, un PC Windows ou un appareil Linux en petit serveur accessible depuis tout appareil du même Wi‑Fi.

## Fonctionnalités

- Hébergement multi-sites : chaque site est publié sur `http://ip-appareil:port/site/`, avec page d’accueil, listage, partage de fichier, domaine personnalisé et liaison à une IP locale.
- Panneau web : `/admin/` gère sites, contrôle d’accès, visiteurs, journaux d’audit, requêtes en direct, outils réseau, HTTPS, NAS et déploiement en un clic.
- Visionneuse en ligne : images, audio/vidéo, PDF, texte et Markdown ; exploration ZIP en lecture seule et vérification de hachage.
- NAS local : parcourir, envoyer, télécharger et créer des dossiers sous `/nas/` ; réservé au réseau local et au loopback.
- Outils réseau : test de débit, vérification IP/ports, Ping actif, surveillance des Ping entrants, estimation de distance LAN et pare-feu applicatif.
- 22 langues : interface intégrée en 22 langues ; Android conserve les vues natives Android (sans skin Miuix/Compose).

## Structure

```text
LanPageNative/   Android + núcleo compartido + recursos web
LanPageWinJvm/   Windows / Linux escritorio (JVM + Swing nativo)
docs/i18n/       README en 22 idiomas
VERSION          0.0.2
```

## Compilation

```bash
cd LanPageWinJvm && bash build.sh
cd LanPageNative && bash scripts/build-android.sh
```

## Version

Version unifiée actuelle : **0.0.2** (Android `versionName=0.0.2` / `versionCode=1` ; bureau `KERNEL_VERSION` / `APP_VERSION` ; panneau web `v0.0.2`).

## License

[MIT](../../LICENSE)

## Avis de sécurité et d’exclusion de responsabilité

Ce projet est fourni « EN L’ÉTAT », sans garantie expresse ou implicite. Utilisez-le uniquement sur des réseaux et appareils que vous êtes légalement autorisé à utiliser ; n’en faites pas un usage d’accès non autorisé, d’attaque ou d’atteinte aux droits d’autrui. Vous assumez tous les risques et conséquences ; dans la mesure permise par la loi, les développeurs et contributeurs déclinent toute responsabilité. Voir DISCLAIMER.md et SECURITY.md pour les conditions complètes.

[完整条款 / Full disclaimer](../../DISCLAIMER.md) · [安全策略 / Security policy](../../SECURITY.md)
