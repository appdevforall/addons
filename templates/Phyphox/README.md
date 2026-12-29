# Phyphox

A [Code on the Go](https://github.com/appdevforall/CodeOnTheGo) template that adds the full source of
[phyphox](https://phyphox.org) to the New Project screen and builds it offline (ADFA-7677).

## Sources

| Part | Repository | Commit |
|---|---|---|
| App (1.3.0) | `phyphox/phyphox-android` | `44a4261d` |
| `app/src/main/assets/experiments` | `Staacks/phyphox-experiments` | `497eb863` |
| `app/src/main/assets/remote` | `Staacks/phyphox-webinterface` | `752939f7` |

Phyphox is GPL-3.0; its licence is in `Phyphox/LICENSE`. "phyphox" and "RWTH Aachen University" are
registered trademarks. The generated app takes the name and application id the user types.

## Changes from upstream

- **Toolchain:** Gradle, AGP, Kotlin and the SDK levels come from Code on the Go's placeholders, and
  `ndkVersion` is the NDK that the NDK-Installer plugin installs. Upstream used SDK 37 and NDK 28.
- **`ACCESS_LOCAL_NETWORK`:** SDK 36 has no constant for it, so the code uses the permission's name as a string.
- **Repositories moved to `settings.gradle`.** Gradle ignores the repository Code on the Go injects
  there when a project declares its own.
- **Application id:** `PACKAGE_NAME`, so the app installs beside the store version. The Java package
  stays `de.rwth_aachen.phyphox`, because the JNI function names contain it. The export provider's
  authority follows the application id, as the code already expects.
- **Release lint off**, as in the built-in templates. Its tools would add about 100 MB to the bundle.
- **FFTW's manual removed** (`cpp/fftw3/doc`). The CMake build does not use it.
- **Tests removed**, with their dependencies. They need a separate `phyphox-docs` checkout.

## Offline libraries

`templates.json` lists every file that phyphox needs and Code on the Go's `localMvnRepository` does not
have. The build downloads them, checks each SHA-256 and packages them as `offline-repo/`, a Maven repository.

Regenerate the list when a dependency changes or Code on the Go drops a library: build the generated
project with an empty Gradle cache and `localMvnRepository` as the first repository. Whatever lands in
`caches/modules-2/files-2.1` is the new list.

## Build and test

See [`../README.md`](../README.md), sections 10 to 12.

```sh
uv run --directory tools/addons addons --root "$PWD" check
./scripts/build-templates.sh Phyphox
```
