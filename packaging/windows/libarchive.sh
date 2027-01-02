#!/bin/bash
# Builds libarchive for Windows with everything it needs inside. Encryption is Windows' own.
# The C library is the newer one (UCRT): the old one can not do UTF-8, which names in archives need.
# libarchive.sh <folder with the sources> <folder for the result>
set -euo pipefail
export H=x86_64-w64-mingw32ucrt P=/tmp/parts
cd /tmp
export CFLAGS="-O2 -fstack-protector-strong -D_WIN32_WINNT=0x0A00" CC=$H-gcc AR=$H-ar RANLIB=$H-ranlib
for f in "$1"/*.tar.*; do tar xf "$f"; done
mkdir -p $P/lib $P/include
quiet() { "$@" >/tmp/log 2>&1 || { tail -40 /tmp/log; exit 1; }; }
(cd zlib-*; quiet make -j"$(nproc)" -f win32/Makefile.gcc PREFIX=$H- LOC="$CFLAGS" libz.a; cp libz.a $P/lib; cp zlib.h zconf.h $P/include)
(cd bzip2-*; quiet make -j"$(nproc)" CC=$CC AR=$AR RANLIB=$RANLIB CFLAGS="$CFLAGS -D_FILE_OFFSET_BITS=64" libbz2.a; cp libbz2.a $P/lib; cp bzlib.h $P/include)
(cd xz-*; quiet ./configure --host=$H --disable-shared --enable-static --prefix=$P --enable-threads=vista --disable-xz --disable-xzdec --disable-lzmadec --disable-lzmainfo --disable-scripts --disable-doc --disable-nls; quiet make -j"$(nproc)" install)
(cd zstd-*/lib; quiet make -j"$(nproc)" libzstd.a UNAME=Windows; cp libzstd.a $P/lib; cp zstd.h zstd_errors.h zdict.h $P/include)
(cd lz4-*/lib; quiet make -j"$(nproc)" liblz4.a TARGET_OS=Windows; cp liblz4.a $P/lib; cp lz4*.h $P/include)
cd libarchive-*
# Names without a word on how they are stored are taken as they are, as on any other system, and not as being in the character set of DOS.
sed -i 's/^\t    (a->current_codepage == CP_C_LOCALE ||$/\t    (1 || a->current_codepage == CP_C_LOCALE ||/' libarchive/archive_string.c
[ "$(grep -c '(1 || a->current_codepage == CP_C_LOCALE' libarchive/archive_string.c)" = 2 ]
quiet env CPPFLAGS="-I$P/include -DLZMA_API_STATIC" LDFLAGS="-L$P/lib" ./configure --host=$H --prefix=/usr --disable-static --without-openssl --without-nettle --without-mbedtls --without-xml2 --without-expat --without-libb2 \
  --disable-acl --disable-xattr --disable-bsdtar --disable-bsdcpio --disable-bsdcat --disable-bsdunzip
grep -E 'HAVE_LIB(Z|BZ2|LZMA|ZSTD|LZ4) 1|HAVE_BCRYPT_H 1|ARCHIVE_CRYPTO_SHA256_WIN 1' config.h | sort
[ "$(grep -cE 'HAVE_LIB(Z|BZ2|LZMA|ZSTD|LZ4) 1|HAVE_BCRYPT_H 1' config.h)" = 6 ]
quiet make -j"$(nproc)" LDFLAGS="-L$P/lib"
# libtool refuses to put static parts into a DLL. Only libarchive's own functions can be seen from outside.
{ echo EXPORTS; $H-nm --defined-only -g .libs/libarchive.a | awk '$2 == "T" && $3 ~ /^archive_/ { print $3 }' | grep -v '^archive_.*_w32$' | sort -u; } > archive.def
$CC -shared -static-libgcc -o archive.dll archive.def -Wl,--whole-archive .libs/libarchive.a -Wl,--no-whole-archive -L$P/lib -lzstd -llz4 -llzma -lbz2 -lz -lbcrypt -lcrypt32 -lws2_32 -lxmllite -lole32 -luuid -Wl,--dynamicbase,--nxcompat,--high-entropy-va,--no-insert-timestamp
$H-strip -o "$2/archive.dll" archive.dll
# Only what every Windows has.
$H-objdump -p "$2/archive.dll" | awk '/DLL Name/ { print tolower($3) }' | sort | tee /tmp/needs
if grep -vxE '(kernel32|advapi32|bcrypt|crypt32|user32|ws2_32|ole32|xmllite|ucrtbase|api-ms-win-crt-.*)\.dll' /tmp/needs; then echo 'not on every Windows'; exit 1; fi
cd ..; mkdir -p "$2/licenses"
cp libarchive-*/COPYING "$2/licenses/libarchive.txt"; cp zlib-*/LICENSE "$2/licenses/zlib.txt"; cp bzip2-*/LICENSE "$2/licenses/bzip2.txt"
cp xz-*/COPYING.0BSD "$2/licenses/xz.txt"; cp zstd-*/LICENSE "$2/licenses/zstd.txt"; cp lz4-*/lib/LICENSE "$2/licenses/lz4.txt"
chown -R "$(stat -c %u:%g "$2")" "$2"
