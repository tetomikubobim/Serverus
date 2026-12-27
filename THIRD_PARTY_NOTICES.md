# 포함된 다른 프로그램

## Samba 와 그 라이브러리 (APK 안의 `libsv_*.so`)

[Termux](https://termux.dev) 가 arm64 용으로 빌드한 바이너리다. Samba 는 **GPLv3** 이며 전문은 [licenses/GPL-3.0.txt](licenses/GPL-3.0.txt) 에 있다.
나머지 라이브러리는 각자의 라이선스를 따른다(아래 홈페이지 참고).

- 바꾼 것: 바이너리 안의 경로 문자열 `/data/data/com.termux/files/usr` 를 같은 길이의 `/data/data/com.serverus/files/u` 로 치환했다. 바꾸는 코드는 [tools/build_samba.py](tools/build_samba.py) 이다. 그 밖의 수정은 없다.
- 소스: 원본 소스는 아래 홈페이지에서, 빌드 스크립트와 패치는 [termux-packages](https://github.com/termux/termux-packages/tree/master/packages) 의 해당 패키지 폴더에서 받을 수 있다. Samba 소스는 <https://download.samba.org/pub/samba/stable/> 에 버전별로 있다.
- Serverus 는 Samba 를 별도 프로세스로 실행하며 링크하지 않는다.

| 패키지 | 버전 | 홈페이지 |
|---|---|---|
| krb5 | 1.22.5 | https://web.mit.edu/kerberos |
| libandroid-execinfo | 0.1-3 | https://man7.org/linux/man-pages/man3/backtrace.3.html |
| libandroid-glob | 0.6-3 | https://man7.org/linux/man-pages/man3/glob.3.html |
| libandroid-spawn | 0.3 | https://man7.org/linux/man-pages/man3/posix_spawn.3.html |
| libandroid-support | 29-1 | https://github.com/termux/libandroid-support |
| libbsd | 0.12.2 | https://libbsd.freedesktop.org |
| libc++ | 30 | https://libcxx.llvm.org/ |
| libcap | 2.78 | https://sites.google.com/site/fullycapable/ |
| libcrypt | 0.2-7 | http://michael.dipperstein.com/crypt/ |
| libffi | 3.8.3 | https://sourceware.org/libffi/ |
| libgmp | 6.3.0-2 | https://gmplib.org/ |
| libgnutls | 3.8.14 | https://www.gnutls.org/ |
| libiconv | 1.19.1 | https://www.gnu.org/software/libiconv/ |
| libicu | 79.1 | http://site.icu-project.org/home |
| libidn2 | 2.3.8-1 | https://www.gnu.org/software/libidn/#libidn2 |
| libmd | 1.3.0 | https://www.hadrons.org/software/libmd/ |
| libnettle | 4.0+really3.10.2 | https://www.lysator.liu.se/~nisse/nettle/ |
| libpopt | 1.19-3 | https://www.linuxfromscratch.org/blfs/view/svn/general/popt.html |
| libresolv-wrapper | 1.1.8 | https://cwrap.org/resolv_wrapper.html |
| libtalloc | 2.6.0 | https://talloc.samba.org/talloc/doc/html/index.html |
| libtasn1 | 4.21.0 | https://www.gnu.org/software/libtasn1/ |
| libtdb | 1.4.16 | https://tdb.samba.org/ |
| libunistring | 1.5 | https://www.gnu.org/software/libunistring/ |
| openssl | 1:4.1.1 | https://www.openssl.org/ |
| p11-kit | 0.26.6 | https://p11-glue.github.io/p11-glue/p11-kit.html |
| samba | 4.25.4 | https://www.samba.org/ |
| zlib | 1.4 | https://www.zlib.net/ |
| zstd | 1.6.0 | https://github.com/facebook/zstd |

## 자바 라이브러리

| 이름 | 라이선스 |
|---|---|
| Apache FtpServer, Apache MINA SSHD, Apache Commons Net | Apache-2.0 |
| smbj, sshj, OkHttp, AndroidX / Jetpack Compose / Media3, Kotlin | Apache-2.0 |
| Rapid7 dcerpc | BSD-3-Clause |
| Bouncy Castle | MIT 계열 |
| 7-Zip-JBinding-4Android (7-Zip 포함) | LGPL-2.1 이상 + unRAR 제한 (RAR 압축기를 만드는 데 쓸 수 없음) |
