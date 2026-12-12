plugins {
    kotlin("android")
    id("kotlinx-serialization")
    id("com.android.library")
    id("com.google.devtools.ksp")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":common"))

    ksp(libs.kaidl.compiler)
    ksp(libs.androidx.room.compiler)

    implementation(libs.kotlin.coroutine)
    implementation(libs.kotlin.serialization.json)
    implementation(libs.androidx.core)
    implementation(libs.androidx.room.runtime)
    // room-ktx merged into room-runtime in Room 2.7; no separate line.
    // 1.7.41 migration step 1: AgeKeyStore writes now use Keystore
    // AES-GCM directly; this stays only to read pre-1.7.41
    // EncryptedSharedPreferences data (Age keys here, Tor bridges
    // reflectively from the app module). Drop it once TorLocalStore
    // moves too, and rerun verification-metadata then.
    implementation(libs.androidx.security.crypto)
    implementation(libs.kaidl.runtime)
    implementation(libs.rikkax.multiprocess)
}

afterEvaluate {
    android {
        libraryVariants.forEach {
            sourceSets[it.name].kotlin.srcDir(buildDir.resolve("generated/ksp/${it.name}/kotlin"))
            sourceSets[it.name].java.srcDir(buildDir.resolve("generated/ksp/${it.name}/java"))
        }
    }
}
