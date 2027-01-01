# 轻页 LanPage 0.0.1

轻页 LanPage는 LAN 정적 웹사이트 서버와 웹 관리자 패널입니다. Android 휴대폰, Windows PC, Linux 기기를 같은 Wi‑Fi에서 접속 가능한 소형 웹 서버로 만들 수 있습니다.

## 주요 기능

- 멀티 사이트 호스팅: 각 사이트는 `http://기기IP:포트/사이트이름/`에 게시되며 홈페이지, 디렉터리 목록, 단일 파일 공유, 사용자 도메인, 바인드 IP를 지원합니다.
- 웹 관리자 패널: `/admin/`에서 사이트, 접근 제어, 방문자 목록, 감사 로그, 실시간 요청, 네트워크 도구, HTTPS, NAS, 원클릭 배포를 관리합니다.
- 온라인 뷰어: 이미지, 오디오/비디오, PDF, 텍스트, Markdown 미리보기; ZIP 읽기 전용 탐색과 파일 해시 검증.
- LAN NAS: `/nas/`에서 탐색, 업로드, 다운로드, 폴더 생성; LAN 및 루프백 주소만 허용.
- 네트워크 도구: 속도 측정, IP/포트 검사, Ping, 수신 Ping 모니터, LAN 거리 추정, 애플리케이션 방화벽.
- 22개 언어: 앱에 22개 UI 언어를 내장했으며 Android는 네이티브 Android View UI를 유지합니다(Miuix/Compose 스킨 없음).

## 프로젝트 구조

```text
LanPageNative/   Android + shared server core + web admin assets
LanPageWinJvm/   Windows / Linux desktop (JVM + Swing native UI)
docs/i18n/       README translations (22 languages)
VERSION          0.0.1
```

## 빌드

```bash
cd LanPageWinJvm && bash build.sh
cd LanPageNative && bash scripts/build-android.sh
```

## 버전

현재 통일 버전: **0.0.1** (Android `versionName=0.0.1` / `versionCode=1`, 데스크톱 `KERNEL_VERSION` / `APP_VERSION`, 웹 관리자 `v0.0.1`).

## License

[MIT](../../LICENSE)

## 보안 및 면책 고지

이 프로젝트는 "있는 그대로" 제공되며 명시적 또는 묵시적 보증이 없습니다. 법적으로 허용된 네트워크와 기기에서만 사용하고, 무단 접근·공격·타인 권리 침해에 사용하지 마세요. 사용으로 인한 위험과 결과는 사용자 책임이며, 법이 허용하는 최대 범위에서 개발자와 기여자는 책임을 지지 않습니다. 전체 약관은 DISCLAIMER.md 및 SECURITY.md를 참조하세요.

[完整条款 / Full disclaimer](../../DISCLAIMER.md) · [安全策略 / Security policy](../../SECURITY.md)
