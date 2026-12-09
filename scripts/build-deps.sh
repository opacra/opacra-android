#!/bin/bash
# SPDX-License-Identifier: BSD-3-Clause
# Build the native libraries the wallet links, from the pinned sources (run fetch-sources.sh first).
# Result: $OPACRA_WORK/deps/deps-arm64-v8a. Release builds are arm64-v8a only.
#   Boost 1.69.0 and ZeroMQ 4.3.4: Android API 26 toolchain; Boost.Locale rebuilt against the
#     Android C library's iconv at API 28 (no GNU libiconv in the app).
#   OpenSSL 3.5.10 LTS, expat 2.8.5, libsodium 1.0.22, unbound 1.26.2: Android API 28.
set -euo pipefail
: "${OPACRA_TOOLS:?Set OPACRA_TOOLS to the folder holding android-ndk-r27}"
: "${OPACRA_SOURCES:?Set OPACRA_SOURCES to the folder filled by fetch-sources.sh}"
: "${OPACRA_WORK:?Set OPACRA_WORK to an empty build folder outside the source tree}"
ABI=arm64-v8a; HOST=aarch64-linux-android
NDK=$OPACRA_TOOLS/android-ndk-r27; BIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin; S=$OPACRA_SOURCES
grep -q 'Pkg.Revision = 27.0.12077973' "$NDK/source.properties" || { echo "Android NDK r27 (27.0.12077973) required"; exit 1; }
P=$OPACRA_WORK/deps/deps-$ABI; W=$OPACRA_WORK/deps-work/$ABI
rm -rf "$P" "$W"; mkdir -p "$P" "$W"
LOG=$W/logs; mkdir -p "$LOG"
export TZ=UTC LC_ALL=C SOURCE_DATE_EPOCH=1795190400
for k in CPATH CPLUS_INCLUDE_PATH C_INCLUDE_PATH LIBRARY_PATH CPPFLAGS CXXFLAGS CFLAGS LDFLAGS; do unset $k; done

echo "== Boost 1.69.0"
tar -xzf "$S/boost_1_69_0.tar.gz" -C "$W"; B=$W/boost_1_69_0
(
  export PATH=$BIN:$PATH CC=${HOST}26-clang CXX=${HOST}26-clang++ AR=llvm-ar RANLIB=llvm-ranlib STRIP=llvm-strip \
         CFLAGS='-O2 -fPIC' CXXFLAGS='-O2 -fPIC' CPPFLAGS=-I$P/include LDFLAGS=-L$P/lib PKG_CONFIG_PATH=$P/lib/pkgconfig PKG_CONFIG_LIBDIR=$P/lib/pkgconfig
  cd "$B"
  ./bootstrap.sh --without-icu --with-libraries=chrono,filesystem,program_options,system,thread,date_time,regex,serialization > "$LOG/boost-bootstrap.log" 2>&1
  echo "using clang : : $CXX : <archiver>$AR <ranlib>$RANLIB ;" > user-config.jam
  ./b2 -j2 --user-config=user-config.jam toolset=clang --prefix="$P" variant=release link=static threading=multi \
    'cxxflags=-fPIC -std=c++11' include="$P/include" linkflags=-L"$P/lib" -sICU_PATH= boost.locale.icu=off boost.locale.iconv=on \
    install target-os=android architecture=arm address-model=64 abi=aapcs binary-format=elf > "$LOG/boost.log" 2>&1
)
echo "== Boost.Locale against the Android C library (API 28)"
(
  BB=$W/boost-bionic; mkdir -p "$BB"; cd "$B"
  echo "using clang : bionic : $BIN/$HOST""28-clang++ : <archiver>$BIN/llvm-ar <ranlib>$BIN/llvm-ranlib ;" > "$BB/user-config.jam"
  ./b2 -j2 --ignore-site-config --user-config="$BB/user-config.jam" --with-locale --build-dir="$BB/obj" --stagedir="$BB/stage" \
    toolset=clang-bionic variant=release link=static threading=multi target-os=android address-model=64 binary-format=elf \
    architecture=arm abi=aapcs "cxxflags=-fPIC -std=c++11 -ffile-prefix-map=$BB=/opacra-boost" \
    boost.locale.icu=off boost.locale.iconv=on stage > "$LOG/boost-locale.log" 2>&1
  cp "$BB/stage/lib/libboost_locale.a" "$P/lib/libboost_locale.a"
)

echo "== ZeroMQ 4.3.4"
tar -xzf "$S/zeromq-4.3.4.tar.gz" -C "$W"
(
  export PATH=$BIN:$PATH CC=${HOST}26-clang CXX=${HOST}26-clang++ AR=llvm-ar RANLIB=llvm-ranlib STRIP=llvm-strip \
         CFLAGS='-O2 -fPIC' CXXFLAGS='-O2 -fPIC' CPPFLAGS=-I$P/include LDFLAGS=-L$P/lib PKG_CONFIG_PATH=$P/lib/pkgconfig PKG_CONFIG_LIBDIR=$P/lib/pkgconfig
  cd "$W/zeromq-4.3.4"
  # PKG_CONFIG_LIBDIR keeps the build machine's own libraries (such as libbsd) out of the Android build.
  ./configure --disable-shared --enable-static --prefix="$P" --host=$HOST --without-documentation --without-libsodium \
    --disable-curve --disable-libunwind --disable-perf --with-pic > "$LOG/zeromq.log" 2>&1
  make -j2 src/libzmq.la >> "$LOG/zeromq.log" 2>&1
  make install-libLTLIBRARIES install-includeHEADERS install-pkgconfigDATA >> "$LOG/zeromq.log" 2>&1
)

API=28
export PATH=$BIN:$PATH ANDROID_NDK_ROOT=$NDK ANDROID_NDK_HOME=$NDK
export CC=$BIN/$HOST$API-clang CXX=$BIN/$HOST$API-clang++ AR=$BIN/llvm-ar RANLIB=$BIN/llvm-ranlib STRIP=$BIN/llvm-strip

echo "== OpenSSL 3.5.10"
# Neutral install prefix compiled in (the app never loads engines or modules: no-dso, no-module).
tar -xzf "$S/openssl-3.5.10.tar.gz" -C "$W"
( cd "$W/openssl-3.5.10"
  ./Configure android-arm64 no-shared no-dso no-tests no-docs no-module -D__ANDROID_API__=$API --prefix=/opacra --libdir=lib \
    --openssldir=/opacra-ssl -fPIC > "$LOG/openssl.log" 2>&1
  make -j2 build_libs >> "$LOG/openssl.log" 2>&1 && make install_dev DESTDIR="$W/stage" >> "$LOG/openssl.log" 2>&1 )
cp -a "$W/stage/opacra/." "$P/"
sed -i "s#^prefix=.*#prefix=$P#" "$P"/lib/pkgconfig/{openssl,libssl,libcrypto}.pc

echo "== expat 2.8.5"
cmake -S "$S/expat/expat" -B "$W/expat" -G Ninja -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=$ABI -DANDROID_PLATFORM=android-$API -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX="$P" -DCMAKE_INSTALL_LIBDIR=lib \
  -DEXPAT_SHARED_LIBS=OFF -DEXPAT_BUILD_TOOLS=OFF -DEXPAT_BUILD_EXAMPLES=OFF -DEXPAT_BUILD_TESTS=OFF -DEXPAT_BUILD_DOCS=OFF \
  -DEXPAT_BUILD_FUZZERS=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
  "-DCMAKE_C_FLAGS=-ffile-prefix-map=$S=/opacra-sources -ffile-prefix-map=$W=/opacra-deps-work" > "$LOG/expat.log" 2>&1
cmake --build "$W/expat" >> "$LOG/expat.log" 2>&1 && cmake --install "$W/expat" >> "$LOG/expat.log" 2>&1

echo "== libsodium 1.0.22"
tar -xzf "$S/libsodium-1.0.22.tar.gz" -C "$W"
( cd "$W/libsodium-1.0.22"
  CFLAGS="-O2 -fPIC" ./configure --host=$HOST --prefix="$P" --libdir="$P/lib" --disable-shared --enable-static --with-pic > "$LOG/sodium.log" 2>&1
  make -j2 >> "$LOG/sodium.log" 2>&1 && make install >> "$LOG/sodium.log" 2>&1 )

echo "== unbound 1.26.2"
# Neutral install prefix compiled in (default config paths the app never reads), staged, then copied.
cp -a "$S/unbound" "$W/unbound"
( cd "$W/unbound"
  CFLAGS="-O2 -fPIC" ./configure --host=$HOST --prefix=/opacra --libdir=/opacra/lib --disable-shared --enable-static --with-pic \
    --with-ssl="$P" --with-libexpat="$P" --without-pyunbound --without-pythonmodule --disable-flto --disable-rpath \
    --without-libevent --without-libnghttp2 --without-libhiredis > "$LOG/unbound.log" 2>&1
  make -j2 lib >> "$LOG/unbound.log" 2>&1 && make install-lib DESTDIR="$W/stage-unbound" >> "$LOG/unbound.log" 2>&1 )
cp -a "$W/stage-unbound/opacra/." "$P/"
rm -rf "$P/bin" "$P/share" "$P/sbin" "$P/etc"

echo "== Library hashes"
(cd "$P/lib" && sha256sum *.a) | tee "$OPACRA_WORK/deps/libraries-$ABI.sha256"
