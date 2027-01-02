FROM debian:13
RUN apt-get -qq update && apt-get -qq install -y --no-install-recommends gcc-mingw-w64-ucrt64 make xz-utils bzip2 file nsis librsvg2-bin icoutils > /dev/null 2>&1
