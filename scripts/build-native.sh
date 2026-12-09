#!/bin/bash
# SPDX-License-Identifier: BSD-3-Clause
# Build the wallet library (core wallet code + JNI bridge) into app/wallet/src/release/jniLibs/arm64-v8a.
# Needs build-deps.sh first. Source, build, tool and dependency paths are mapped to fixed names so the
# library does not depend on where you build.
set -euo pipefail
: "${OPACRA_TOOLS:?Set OPACRA_TOOLS to the folder holding android-ndk-r27 and cmake-3.22.1}"
: "${OPACRA_WORK:?Set OPACRA_WORK to the build folder used for build-deps.sh}"
SRC=$(cd "$(dirname "$0")/.." && pwd); T=$(cd "$OPACRA_TOOLS" && pwd); WORK=$(cd "$OPACRA_WORK" && pwd)
case "$WORK/" in "$SRC/"*) echo "OPACRA_WORK must be outside the source tree"; exit 1;; esac
ABI=arm64-v8a; VAR=release; P=$WORK/deps/deps-$ABI; B=$WORK/build-$VAR-$ABI; C=$T/cmake-3.22.1/bin/cmake
"$C" --version | grep -q 'cmake version 3.22.1' || { echo "CMake 3.22.1 required in $T/cmake-3.22.1"; exit 1; }
export SOURCE_DATE_EPOCH=1795190400 TZ=UTC PKG_CONFIG_PATH=$P/lib/pkgconfig
MAP="-ffile-prefix-map=$SRC=/opacra -fdebug-prefix-map=$SRC=/opacra -ffile-prefix-map=$B=/opacra-build/build-$VAR-$ABI -ffile-prefix-map=$T=/opacra-tools -ffile-prefix-map=$P/="
rm -rf "$B"
"$C" -S "$SRC/mobile-core" -B "$B" -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_MAKE_PROGRAM="$(command -v ninja)" \
 -DCMAKE_PREFIX_PATH="$P" -DPHASE2_DEPS="$P" -DMONERO_WALLET_CRYPTO_LIBRARY=cn -DBOOST_ROOT="$P" -DBOOST_IGNORE_SYSTEM_PATHS=ON \
 -DOPENSSL_ROOT_DIR="$P" -DUNBOUND_INCLUDE_DIR="$P/include" -DUNBOUND_LIBRARIES="$P/lib/libunbound.a" \
 -DZMQ_INCLUDE_PATH="$P/include" -DZMQ_LIB="$P/lib/libzmq.a" -DSODIUM_INCLUDE_PATH="$P/include" -DSODIUM_LIBRARY="$P/lib/libsodium.a" \
 -DUSE_DEVICE_TREZOR=OFF -DUSE_DEVICE_TREZOR_LIBUSB=OFF -DUSE_READLINE=OFF -DBUILD_TESTS=OFF -DBUILD_GUI_DEPS=ON -DSTACK_TRACE=OFF \
 -DMANUAL_SUBMODULES=ON -DCMAKE_POSITION_INDEPENDENT_CODE=ON -DSTATIC=ON -DPER_BLOCK_CHECKPOINT=OFF \
 -DCMAKE_DISABLE_FIND_PACKAGE_HIDAPI=TRUE -DCMAKE_DISABLE_FIND_PACKAGE_LibUSB=TRUE \
 -DCMAKE_TOOLCHAIN_FILE="$T/android-ndk-r27/build/cmake/android.toolchain.cmake" -DANDROID_ABI=$ABI -DANDROID_PLATFORM=android-28 \
 -DANDROID_STL=c++_static -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON -DBUILD_64=ON -DCMAKE_FIND_ROOT_PATH="$P" \
 -DOPACRA_VARIANT=$VAR -DOPACRA_MOBILE_ROOT="$SRC" \
 "-DCMAKE_C_FLAGS=$MAP" "-DCMAKE_CXX_FLAGS=$MAP" "-DCMAKE_ASM_FLAGS=$MAP" \
 -DARCH=armv8-a -DARM=ON -DARM_ID=armv8-a
"$C" --build "$B" --target opacra-wallet-$VAR -j2
sha256sum "$SRC/app/wallet/src/$VAR/jniLibs/$ABI/libopacra_wallet.so"
