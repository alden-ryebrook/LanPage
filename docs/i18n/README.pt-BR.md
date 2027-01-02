# LanPage 0.0.2

LanPage é um servidor de sites estáticos para LAN com painel administrativo web: transforme um celular Android, PC Windows ou dispositivo Linux em um pequeno servidor acessível por qualquer aparelho na mesma Wi‑Fi.

## Recursos

- Hospedagem multisite: cada site fica em `http://ip-do-dispositivo:porta/site/`, com página inicial, lista de diretórios, compartilhamento de arquivo, domínio próprio e vínculo a IP local.
- Painel web: `/admin/` gerencia sites, controle de acesso, visitantes, auditoria, requisições ao vivo, ferramentas de rede, HTTPS, NAS e implantação com um clique.
- Visualizador online: pré-visualização de imagens, áudio/vídeo, PDF, texto e Markdown; navegação ZIP somente leitura e verificação de hash.
- NAS na LAN: navegar, enviar, baixar e criar pastas em `/nas/`; permitido apenas para LAN e loopback.
- Ferramentas de rede: teste de velocidade, verificação de IP/portas, Ping ativo, monitor de Ping recebido, estimativa de distância LAN e firewall de aplicação.
- 22 idiomas: interface integrada em 22 idiomas; Android mantém Views nativas do Android (sem skin Miuix/Compose).

## Estrutura

```text
LanPageNative/   Android + núcleo compartido + recursos web
LanPageWinJvm/   Windows / Linux escritorio (JVM + Swing nativo)
docs/i18n/       README en 22 idiomas
VERSION          0.0.2
```

## Compilação

```bash
cd LanPageWinJvm && bash build.sh
cd LanPageNative && bash scripts/build-android.sh
```

## Versão

Versão unificada atual: **0.0.2** (Android `versionName=0.0.2` / `versionCode=1`; desktop `KERNEL_VERSION` / `APP_VERSION`; painel web `v0.0.2`).

## License

[MIT](../../LICENSE)

## Aviso de segurança e isenção de responsabilidade

Este projeto é fornecido "NO ESTADO EM QUE SE ENCONTRA", sem garantias expressas ou implícitas. Use apenas em redes e dispositivos para os quais você tenha autorização legal; não use para acesso não autorizado, ataques ou violação de direitos de terceiros. Você assume todos os riscos e consequências; na máxima medida permitida por lei, desenvolvedores e contribuidores não respondem por danos. Veja DISCLAIMER.md e SECURITY.md para os termos completos.

[完整条款 / Full disclaimer](../../DISCLAIMER.md) · [安全策略 / Security policy](../../SECURITY.md)
