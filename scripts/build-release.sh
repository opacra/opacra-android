#!/bin/bash
# SPDX-License-Identifier: BSD-3-Clause
# Full from-source build of the unsigned release APK: sources, native libraries, wallet library, APK.
# Compare the result with the published unsigned hash (see BUILDING.md).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
"$HERE/fetch-sources.sh"
"$HERE/build-deps.sh"
"$HERE/build-native.sh"
"$HERE/build-apk.sh"
