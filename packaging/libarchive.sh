#!/bin/bash
# Builds libarchive with everything it needs inside, in a container with an old system, so that it runs on all newer ones.
# libarchive.sh <folder with the sources> <folder for the result>
set -euo pipefail
cd /tmp
export CFLAGS="-O2 -fPIC -fstack-protector-strong -D_FORTIFY_SOURCE=2" P=/tmp/parts
dnf -qy install gcc make xz bzip2 perl diffutils file >/dev/null
for f in "$1"/*.tar.*; do case $f in *.sig|*.sha256|*OpenJDK*) ;; *) tar xf "$f";; esac; done
mkdir -p $P/lib $P/include
quiet() { "$@" >/tmp/log 2>&1 || { tail -40 /tmp/log; exit 1; }; }
(cd zlib-*; quiet ./configure --static --prefix=$P; quiet make -j"$(nproc)" install)
(cd bzip2-*; quiet make -j"$(nproc)" CFLAGS="$CFLAGS -D_FILE_OFFSET_BITS=64" libbz2.a; cp libbz2.a $P/lib; cp bzlib.h $P/include)
(cd xz-*; quiet ./configure --disable-shared --enable-static --prefix=$P --disable-xz --disable-xzdec --disable-lzmadec --disable-lzmainfo --disable-scripts --disable-doc --disable-nls; quiet make -j"$(nproc)" install)
(cd zstd-*/lib; quiet make -j"$(nproc)" libzstd.a; cp libzstd.a $P/lib; cp zstd.h zstd_errors.h zdict.h $P/include)
(cd lz4-*/lib; quiet make -j"$(nproc)" liblz4.a; cp liblz4.a $P/lib; cp lz4*.h $P/include)
(cd mbedtls-*; quiet make -j"$(nproc)" -C library static; cp library/libmbed*.a $P/lib; cp -r include/* $P/include)
cd libarchive-*
quiet env CPPFLAGS="-I$P/include" LDFLAGS="-L$P/lib" LIBS="-lpthread" ./configure --prefix=/usr --disable-static --with-mbedtls --without-openssl --without-nettle --without-xml2 --without-expat --without-libb2 \
  --disable-acl --disable-xattr --disable-bsdtar --disable-bsdcpio --disable-bsdcat --disable-bsdunzip
grep -E 'HAVE_LIB(Z|BZ2|LZMA|ZSTD|LZ4|MBEDCRYPTO) 1' config.h | sort
[ "$(grep -cE 'HAVE_LIB(Z|BZ2|LZMA|ZSTD|LZ4|MBEDCRYPTO) 1' config.h)" = 6 ]
# Its parts stay hidden, so that they can't be mixed up with other copies in the same program.
quiet make -j"$(nproc)" LDFLAGS="-L$P/lib -Wl,--exclude-libs,ALL -Wl,-z,relro,-z,now"
strip -o "$2/libarchive.so.13" .libs/libarchive.so.13
cd ..
mkdir -p "$2/licenses"
cp libarchive-*/COPYING "$2/licenses/libarchive.txt"; cp zlib-*/LICENSE "$2/licenses/zlib.txt"; cp bzip2-*/LICENSE "$2/licenses/bzip2.txt"
cp xz-*/COPYING.0BSD "$2/licenses/xz.txt"; cp zstd-*/LICENSE "$2/licenses/zstd.txt"; cp lz4-*/lib/LICENSE "$2/licenses/lz4.txt"; cp mbedtls-*/LICENSE "$2/licenses/mbedtls.txt"
chown -R "$(stat -c %u:%g "$2")" "$2"
