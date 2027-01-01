# Serverus

안 쓰는 안드로이드 태블릿을 NAS 로 쓰는 앱. 서버 + 파일 탐색기. (Android 11 이상, arm64)

- 서버: SMB(4450), HTTP/WebDAV(8088), SFTP(2222), FTP/FTPS(2121), DLNA
- 접속: SMB, WebDAV(S), SFTP, FTP(S), 같은 네트워크 서버 자동 검색
- 탐색기: 서버를 열면 두 창으로 나란히(좌우 바꾸기), 이어받기, 휴지통, 일괄 이름 변경, 사진·영상·소리 썸네일, ZIP/7z 압축, ZIP/7z/RAR/TAR 풀기(다른 서버의 파일도), 보기 크기 조절
- 뷰어: 사진과 영상을 받지 않고 바로 열어 차례로 보기. 확대, 회전, 이어보기(처음부터, 매번 묻기도 가능), 좌우로 밀어 앞뒤로 이동, 방향키(좌우 10초, 위아래 음량)와 키보드·이어폰의 재생 단추, 배속, 자막(SMI, SRT, ASS, VTT, 영상에 든 자막)과 글자 크기, 구간 반복
- 소리: 화면을 끄거나 닫아도 이어서 재생, 알림과 잠금화면에서 조작, 좌우로 밀어 앞뒤로 이동, 반복과 섞어 듣기, 취침 타이머, 폴더마다 이어듣기, 표지(없으면 폴더의 cover.jpg), 가사(LRC) 전체 보기, USB DAC 으로 고해상도(24비트, 48kHz 초과) 출력
- 업데이트: 새 버전이 나오면 알리고 앱 안에서 받아 설치

## 설치와 사용

1. [Releases](https://github.com/tetomikubobim/Serverus/releases) 에서 APK 를 받아 서버로 쓸 기기와 접속할 기기에 설치한다.
2. 서버 기기: **내 서버** 탭에서 '모든 파일 접근' 과 배터리 최적화 제외를 허용하고, **설정** 탭에서 비밀번호를 정한 뒤 켠다. 영상, 사진, 소리를 내장으로 열지 다른 앱으로 열지도 설정에서 고른다.
3. 접속 기기: **연결** 탭 → 서버 추가 → SMB, 서버 주소, 포트 `4450`.
4. Windows 11 24H2 이상에서 드라이브로 연결: `net use Z: \\서버주소\Internal * /user:아이디 /TCPPORT:4450`

밖에서는 양쪽에 [Tailscale](https://tailscale.com) 을 켜고 Tailscale 주소로 접속한다. 사설망과 Tailscale 주소에서 온 접속만 받으므로 공유기 포트는 열지 않는다.

휴지통은 파일 탭의 처음 화면(집 모양)이나 ⋮ 메뉴에서 연다. 삭제할 때 '바로 삭제' 를 고르면 휴지통을 거치지 않는다.

알아 둘 것: 접속한 쪽(PC, 브라우저)에서 지운 파일은 휴지통 없이 바로 지워진다. HTTP/WebDAV 와 일반 FTP 는 암호화되지 않는다. FTP 로 연결한 영상 재생은 느리다.

## 빌드 (PowerShell)

    $env:JAVA_HOME = "C:\Android\jdk17"; $env:GRADLE_USER_HOME = "C:/Android/gradle-home"
    python -I tools/build_samba.py      # Samba 를 새로 받을 때만
    .\gradlew.bat testDebugUnitTest assembleRelease

`GRADLE_USER_HOME` 을 빼면 사용자 폴더의 한글 경로 때문에 시험이 안 돈다.

## 고칠 때 주의

- `applicationId` 를 바꾸지 말 것. Samba 바이너리 안의 경로(`/data/data/com.serverus/files/u`)와 글자 수까지 맞춰져 있다.
- `keystore/` 를 잃으면 업데이트를 덮어 깔 수 없다. 따로 백업할 것.
- 서버는 `:server` 프로세스에서 돈다. 화면 코드와 메모리를 공유하지 않고 `files/config.json` 으로만 주고받는다.
- `connectedAndroidTest` 는 앱을 지워 설정이 날아간다. `am instrument` 로 돌릴 것.
- `RemoteFsTest` 는 `SV_HOST`, `SV_PASS` 환경 변수가 있을 때만 실제 서버를 상대로 돈다.

## 라이선스

Samba(GPLv3) 등 다른 프로그램이 들어 있다. 목록과 소스 위치는 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 를 본다.
