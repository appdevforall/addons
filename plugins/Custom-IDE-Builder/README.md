# Custom IDE Builder

Builds a copy of the installed Code on the Go with a chosen set of plugins (`.cgp`) and templates
(`.cgt`) bundled inside, signed with the user's own key. Release builds only: the host reads the bundle
from `assets/plugins/`, `assets/templates/` and `assets/bundled-addons.tsv` in its APK.

## Layout

Everything with logic is in `org.appdevforall.customidebuilder.core` and imports nothing from
`android.*`, so its tests run on a plain JVM.

```sh
../../gradlew testDebugUnitTest               # from this folder: the tests
scripts/build-plugins.sh Custom-IDE-Builder   # from the repository root: the .cgp, build/plugin/custom-ide-builder.cgp
```

Loads in Code on the Go 26.51 and later (`plugin.min_ide_version` 26.51, `plugin.max_ide_version` 99), but
builds only from a host whose APK has `assets/bundled-addons.tsv`: every release build of a Code on the Go
that installs bundled add-ons writes one, empty when it bundles nothing. 26.51 and debug builds have none,
so Build refuses them rather than make a copy that would start without its add-ons. Code on the Go does
not enforce `min_ide_version`, so this check is the gate.

| File | Does |
|---|---|
| `Zip.kt` | Reads a zip's central directory; writes zips with raw (still compressed) entries, 4-byte aligned when stored (`.so` files 16 KB) |
| `ApkRewriter.kt` | Copies the host APK entry by entry, drops the old bundle and v1 signature, adds the add-ons and a new index |
| `Bundle.kt` | The bundle index, byte for byte as Code on the Go's build writes it |
| `Selection.kt` | Validates the chosen add-ons: duplicate plugin IDs, duplicate template names, `core.cgt`, entry names |
| `Naming.kt` | The output file name; cleans a typed one, finds a free `<stem>-2.apk` when the folder already holds the name, and words the notes for a file the provider saved under a different name and for a partial file it would not delete |
| `Staging.kt` | Names the copy of a picked file (`<n>/addon.cgp`, never the provider's name) and checks a path is inside the staging folder before any write or delete |
| `Keystores.kt` | Detects PKCS12 or BKS, rejects JKS with the `keytool` conversion, loads a key |
| `Signing.kt` | apksig: signs v1, v2 and v3, then verifies |
| `Catalog.kt`, `Download.kt` | The v2 catalog, `minAppVersion` filtering against the release read from the app's versionCode (its versionName holds none), verified downloads from `addons.appdevforall.org` only |
| `Pipeline.kt` | Rewrite, sign, verify, check alignment |
| `FinishingLaunch.kt` | Launches a job and runs its end exactly once, even when a Cancel lands before the job starts |

The Android side (`BuilderFragment`, `Session`, `AndroidBits`) is the screen, the file pickers and
the Storage Access Framework output. A taken output name is a question held in `Session`
(`nameQuestion`, a `CompletableDeferred`) that the build coroutine waits on and the Fragment shows as a
dialog, so it survives a rotation; it is asked when Build is tapped and again before saving.

## Mirrors of Code on the Go

`AddonKind` repeats `BundledAddonKind`, and `BundleIndex.render` repeats `StageBundledAddons`
(`app/build.gradle.kts`). `BundledAddons.parseIndex` is copied into the index test with a comment naming its
source. If Code on the Go changes the bundle, change these together.

## Signing dependency

`com.android.tools.build:apksig` is bundled into the `.cgp`. Its version is kept equal to the Android Gradle
plugin's in `settings.gradle.kts`.
