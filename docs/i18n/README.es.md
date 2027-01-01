# LanPage 0.0.1

LanPage es un servidor de sitios web estáticos para LAN con panel de administración web: convierte un móvil Android, PC Windows o dispositivo Linux en un pequeño servidor accesible desde cualquier equipo de la misma Wi‑Fi.

## Funciones

- Alojamiento multisitio: cada sitio se publica en `http://ip-del-dispositivo:puerto/sitio/`, con página inicial, listado de carpetas, archivos individuales, dominios propios y enlace a IP local.
- Panel web: `/admin/` gestiona sitios, control de acceso, visitantes, auditoría, solicitudes en vivo, herramientas de red, HTTPS, NAS y despliegue en un clic.
- Visor en línea: vista previa de imágenes, audio/vídeo, PDF, texto y Markdown; exploración ZIP de solo lectura y verificación de hashes.
- NAS en LAN: navegar, subir, descargar y crear carpetas en `/nas/`; restringido a LAN y loopback.
- Herramientas de red: prueba de velocidad, comprobación de IP/puertos, Ping activo, monitor de Ping entrante, estimación de distancia LAN y firewall de aplicación.
- 22 idiomas: interfaz integrada en 22 idiomas; Android usa vistas nativas de Android (sin Miuix/Compose).

## Estructura

```text
LanPageNative/   Android + núcleo compartido + recursos web
LanPageWinJvm/   Windows / Linux escritorio (JVM + Swing nativo)
docs/i18n/       README en 22 idiomas
VERSION          0.0.1
```

## Compilación

```bash
cd LanPageWinJvm && bash build.sh
cd LanPageNative && bash scripts/build-android.sh
```

## Versión

Versión unificada actual: **0.0.1** (Android `versionName=0.0.1` / `versionCode=1`; escritorio `KERNEL_VERSION` / `APP_VERSION`; panel web `v0.0.1`).

## License

[MIT](../../LICENSE)

## Aviso de seguridad y exención de responsabilidad

Este proyecto se proporciona "TAL CUAL", sin garantía expresa ni implícita. Úselo solo en redes y dispositivos para los que tenga autorización legal; no lo use para acceso no autorizado, ataques o violación de derechos de terceros. El usuario asume todos los riesgos y consecuencias; en la medida máxima permitida por la ley, los desarrolladores y colaboradores no asumen responsabilidad. Consulte DISCLAIMER.md y SECURITY.md para los términos completos.

[完整条款 / Full disclaimer](../../DISCLAIMER.md) · [安全策略 / Security policy](../../SECURITY.md)
