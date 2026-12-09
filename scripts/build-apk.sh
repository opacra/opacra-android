#!/bin/bash
# SPDX-License-Identifier: BSD-3-Clause
# Package the unsigned release APK (arm64-v8a). Needs build-native.sh first.
# Gradle downloads its plugins and libraries from Google and Maven Central, or from a local mirror in
# OPACRA_MAVEN_REPO; every file is checked against app/gradle/verification-metadata.xml.
set -euo pipefail
: "${OPACRA_TOOLS:?Set OPACRA_TOOLS to the folder holding android-ndk-r27}"
: "${ANDROID_HOME:?Set ANDROID_HOME to an Android SDK with platform 35 and build-tools 35.0.0}"
: "${JAVA_HOME:?Set JAVA_HOME to JDK 17}"
SRC=$(cd "$(dirname "$0")/.." && pwd)
GRADLE=${OPACRA_GRADLE:-gradle}
"$GRADLE" --version | grep -q '^Gradle 8.11.1' || { echo "Gradle 8.11.1 required (set OPACRA_GRADLE)"; exit 1; }
export OPACRA_NDK=$OPACRA_TOOLS/android-ndk-r27 SOURCE_DATE_EPOCH=1795190400 TZ=UTC
cd "$SRC/app"
"$GRADLE" --no-daemon --no-scan --console=plain clean :wallet:assembleRelease
APK=$SRC/app/wallet/build/outputs/apk/release/wallet-release-unsigned.apk
sha256sum "$APK"
