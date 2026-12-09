# Building Opacra Wallet for Android

This builds the unsigned release APK from source. Done exactly as below, your APK is byte for byte
the unsigned file that the release was signed from, and every file in it matches the published APK.

## 1. Machine

Tested on Ubuntu 24.04 (x86_64) with about 15 GB of free disk space. Install the build packages:

```
sudo apt install build-essential git curl python3 perl pkg-config cmake ninja-build unzip
```

(Ubuntu 24.04 ships CMake 3.28 and Ninja 1.11, which build expat. The wallet library itself needs the
separate CMake 3.22.1 below.)

## 2. Tools

Put these in one folder, for example `~/opacra-tools`:

| Tool | Version | Folder name |
|---|---|---|
| Android NDK | r27 (27.0.12077973) | `android-ndk-r27` |
| CMake | 3.22.1 (Linux x86_64 release) | `cmake-3.22.1` |

And install, anywhere:

| Tool | Version |
|---|---|
| JDK | 17 (built with Temurin 17.0.21+9) |
| Android SDK | platform `android-35` and build-tools `35.0.0` |
| Gradle | 8.11.1 |

## 3. Settings

Use three empty folders outside the source tree:

```
export OPACRA_TOOLS=~/opacra-tools        # holds android-ndk-r27 and cmake-3.22.1
export OPACRA_SOURCES=~/opacra-sources    # third-party sources are downloaded here
export OPACRA_WORK=~/opacra-work          # build output
export ANDROID_HOME=~/android-sdk
export JAVA_HOME=~/jdk-17
export OPACRA_GRADLE=~/gradle-8.11.1/bin/gradle
```

## 4. Build

```
git clone https://github.com/opacra/opacra-android.git
cd opacra-android
git checkout v1.0.0
scripts/build-release.sh
```

That runs four steps, which you can also run one at a time:

1. `scripts/fetch-sources.sh` downloads the pinned third-party sources listed in
   `scripts/sources.txt` and checks every SHA-256 hash and git commit.
2. `scripts/build-deps.sh` builds Boost, ZeroMQ, OpenSSL, expat, libsodium and unbound for Android.
3. `scripts/build-native.sh` builds the wallet library into `app/wallet/src/release/jniLibs/arm64-v8a/`.
4. `scripts/build-apk.sh` builds the APK with Gradle. Gradle downloads its plugins and libraries from
   Google and Maven Central and checks each file against `app/gradle/verification-metadata.xml`;
   a changed file stops the build.

The whole build takes about 15 minutes on a fast machine and one to two hours on a small one.

## 5. Expected results

| Output | SHA-256 |
|---|---|
| `app/wallet/src/release/jniLibs/arm64-v8a/libopacra_wallet.so` | `48c46764963a63d3a7ee6646a2527c0f82e3dba5e4851f23025833307a361d46` |
| `app/wallet/build/outputs/apk/release/wallet-release-unsigned.apk` | `f16d6e31abdc2902fcfcdf60c82e891ecce789793e2e27477114d018238dc955` |

The native library hashes are written to `$OPACRA_WORK/deps/libraries-arm64-v8a.sha256`:

```
e694ac8ba663067a322ac32c8ab25e306e3bc25828a337c1685ef524c4c61678  libboost_chrono.a
21f13276015f3cdec2ff2fd7cf126f3291ef50169eec4eef257da72ec46adc0c  libboost_date_time.a
fcd08edc8cfc158a255abe7b2c1f3a79391f7f534c00ea2be20b4d3e24cd8615  libboost_filesystem.a
1ef8f2b7a8f1453326f3daeb3c0e337c3ac23c01c18acfa7e86e61da29943d3b  libboost_locale.a
a64ba28b90d9e16899bd0e3facfc6ae12fa7e4b3740f8f663b26124823c0aa55  libboost_program_options.a
7ce9f38799d0a2c3433507f7ea023d63e9018246f95d47bdd5e6a2ceb9e70ca8  libboost_regex.a
255d8602ecd7e590aa5b93abfa6349a66d6ba770fe40d786f9c5fe29ebdfc316  libboost_serialization.a
27275dfb90d2f081e936ba26c16eadbf9942635e665435f6de449a04d391d903  libboost_system.a
a9d9838e67e766c6772ad5dc4b8598d1158b5c472e58e72d5093dab9bf58cc39  libboost_thread.a
f8f36c338d0bd60e8a1707242feff89653e23b32052512997002b4edf87abc99  libboost_wserialization.a
0639d5748a500e977b03e70eb7a784fa91b7e05708026c9416e7e493335ed37a  libcrypto.a
28fb63707d6625bf62e0ef0ced5d3392af4fbd6f1d11a5ecdb472afb9a4781cb  libexpat.a
19b90e0bcf6887a3b1adef9949a0d71e29e9723de892d666a67374e4b73ebc08  libsodium.a
d7c1ff95199987fd0f2ad9505198258d78ed427880351f214ad8cb4b7619a138  libssl.a
42869b16304d738b58898222c86fdcce61f9d6b165d24e33fcd0dcdcb0859676  libunbound.a
2eeb9735f9844d7f0ce92f6c356ee41905bdab12e2bef1b8bb4843db85d99332  libzmq.a
```

## 6. Compare with the release

Download `opacra-wallet-1.0.0-arm64.apk` from the release, then:

```
python3 scripts/compare-apk.py opacra-wallet-1.0.0-arm64.apk app/wallet/build/outputs/apk/release/wallet-release-unsigned.apk
```

It compares every file in both APKs and should end with `MATCH`. The release has three extra files,
the signature (`META-INF/OPACRA.SF`, `META-INF/OPACRA.RSA`, `META-INF/MANIFEST.MF`), and nothing else differs.
Check the signature with `apksigner verify --print-certs` (certificate fingerprint in [README.md](README.md)).

## Notes

- Fixed settings keep the build repeatable: `SOURCE_DATE_EPOCH=1795190400`, `TZ=UTC`, and compiler path
  maps that replace your folder names with fixed ones, so the result does not depend on where you build.
- Only the 64-bit ARM release is built by these scripts. The debug build (for testing with a local node)
  also needs an x86_64 set of libraries and is not covered here yet.
- The instrumented and host test suites will be published in a later update.
