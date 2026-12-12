# Android dependency upgrade batch (1.7.40)

Audit residue #240 (old dependencies, staged upgrades) plus #192
(Android Gradle dependency verification metadata). Iron rule for
this batch: fix the plumbing, do not change the look. Anything
whose upgrade changes component defaults or surface colors is
either capped below the visual change or recorded for a separate
decision.

## The ceiling

The project is minSdk 21 / compileSdk 35 / Kotlin 2.1.0 /
AGP 8.8.0 / Gradle 8.10.2. Raising minSdk to 23 is the user's
call and has not been made, so every target below is the highest
stable release that still supports minSdk 21 and compileSdk 35
(checked against official release notes, 2026-12). The newest
stable lines are mostly unreachable for now:

- Compose Material 3 Expressive (material3 1.5.0, BOM 2026.12.00)
  needs minSdk 23 (Compose 1.10+), Kotlin 2.2+ and
  compileSdk 37.1. Not this batch; the material3 ceiling here
  is 1.3.2.
- Room 2.8.x and MDC material 1.14.0 need minSdk 23.
- serialization 1.10+ / coroutines 1.11 are built on Kotlin
  2.3/2.2; the 2.1.0 compiler plugin pairs with serialization
  1.8.1 and coroutines 1.10.x.

## Upgrades in this batch

| Dependency | From | To | Why this is the cap / risk |
|---|---|---|---|
| androidx.room | 2.4.2 | 2.7.2 | 2.8 needs minSdk 23. KSP now generates Kotlin (stricter nullability); room-ktx merged into room-runtime, so the ktx dependency line is removed. Schema unchanged, no new migration. |
| kotlinx-serialization-json | 1.3.3 | 1.8.1 | Last line paired with the Kotlin 2.1 plugin. Default encode behaviour unchanged across 1.4-1.8. |
| kotlinx-coroutines-android | 1.10.1 | 1.10.2 | Patch only. |
| compose-bom | 2025.01.00 | 2025.06.01 | ui 1.7.6 -> 1.8.3, material3 1.3.1 -> 1.3.2 (patch, no token/default changes). Capped here on purpose: BOM 2025.09.01+ maps material3 1.4.0, whose release notes change NavigationBar selected-label color, component MotionScheme and indeterminate progress animation — look/feel changes that need the user's eyes first (verified: the generated verification metadata for 2025.11.01 resolved material3 1.4.0, so that BOM was rejected). Compose 1.10+ needs minSdk 23. |
| lifecycle-*-compose | 2.8.7 | 2.9.4 | 2.10 needs minSdk 23. 2.9.4 pulls Compose runtime 1.9.0 (newer than the BOM's ui 1.8.3; runtime is the stable-ABI layer, CI plus device check is the gate). |
| com.google.android.material | 1.6.1 | 1.10.0 | Deliberately capped: 1.11 replaces elevation overlay with tonal surface colors (dark-mode surfaces change) and 1.12 redraws progress indicators. Both are look changes that need the user's eyes first. 1.13.0 is the minSdk-21 ceiling once approved. |
| androidx.core:core-ktx | 1.8.0 | 1.16.0 | 1.17 needs compileSdk 36. 1.16 adds JSpecify nullability; Kotlin 2.1 strict mode may surface compile errors to fix in place. |
| androidx.fragment | 1.5.0 | 1.8.9 | 1.9 line is past the AndroidX minSdk-24 default. Predictive-back callbacks arrive; behaviour otherwise preserved. |
| androidx.appcompat | 1.4.2 | 1.7.1 | 1.8 needs minSdk 23. Per-app locales and menu-prepare timing changed upstream; theme/menu/locale pages need device regression. |
| androidx.coordinatorlayout | 1.2.0 | 1.3.0 | Latest stable; 1.4 needs minSdk 23. |
| androidx.recyclerview | 1.2.1 | 1.4.0 | Requires compileSdk 35 exactly. Must pair with viewpager2 1.1.0 (older viewpager2 crashes on recyclerview 1.3.1+). |
| androidx.viewpager2 | 1.0.0 | 1.1.0 | Latest stable; insets fix stays opt-in, old behaviour kept. |
| androidx.webkit | 1.12.0 | 1.14.0 | 1.15 needs minSdk 23. Also fixes 1.12.0 shipping without its own API. |
| quickie-bundled | 1.11.0 | 1.11.0 (unchanged) | 1.12.0 tried and reverted: CI AAR metadata showed it needs minSdk 23 and compileSdk 36 (transitive CameraX 1.6.1 also needs AGP 8.9.1+). 1.11.0 is the ceiling here. |
| zxing core | 3.5.3 | 3.5.4 | Patch; pure Java. |

Unchanged, already at their compatible ceiling: activity 1.9.3
(excluded from this batch), biometric 1.1.0 (1.4 needs
minSdk 23 + compileSdk 36.1), security-crypto 1.1.0 (final
release, all APIs deprecated upstream; migrating off
EncryptedSharedPreferences is a separate project), ML Kit
barcode 17.3.0 (latest), rikkax multiprocess 1.0.0 (no newer
release found), IPtProxy 5.8.0 (Tor transport, not touched
here), kaidl/golang plugins (pinned third-party build plugins).

## #192 verification metadata

After the dependency set is final and CI is green, dispatch
generate-verification-metadata.yaml (its GenerateAndroid job
already exists: assembleAlphaRelease + assembleAlphaDebug +
lintAlphaDebug with --write-verification-metadata sha256).
Review the generated gradle/verification-metadata.xml (component
list against the catalog, no surprise versions), commit it, and
let CI prove strict verification passes. From then on every
Android build verifies dependency checksums, same as desktop.
Regeneration is required after any future dependency bump; the
workflow header already documents the desktop side, and the
Android leg comment covers the rest.

## Verification

- CI: Build Debug (lint + alpha/meta/legacy release assembles)
  is the gate; AAR-metadata failures mean a target overshot the
  minSdk/compileSdk ceiling and that one dependency steps back.
- Device (user): app opens with existing data (Room schema
  untouched), subscription list/nodes/settings pages look
  identical in light and dark, QR scan still works, biometric
  unlock still works, WebView/Tor page loads.
