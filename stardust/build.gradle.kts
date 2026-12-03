plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("kotlin-parcelize")
    id("kotlin-kapt")
    id("maven-publish")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// ✅ Load API key (prefer from ~/.gradle/gradle.properties, fallback to environment var)
val apiKeyProvider = providers.gradleProperty("Crypt")
    .orElse(providers.environmentVariable("Crypt"))

val apiKey = apiKeyProvider.orElse("").get()

// ─── Native RNNoise build (optional) ─────────────────────────────────────────
// When `stardust/src/main/cpp/rnnoise/include/rnnoise.h` is present (created by
// running `./stardust/scripts/setup_rnnoise.sh`), enable the CMake build that
// produces librnnoise_jni.so. Otherwise skip native build entirely so the
// project keeps compiling without the RNNoise dependency.
val rnnoiseHeader = file("src/main/cpp/rnnoise/include/rnnoise.h")
val enableRnnoise = rnnoiseHeader.exists()

// ─── PigN native library: prebuilt zip, or from source ───────────────────────
// libpign_jni.so needs libjxl for method 4 (JPEG_JXL), and libjxl must be built for every ABI first —
// too slow and fragile for JitPack, which also cannot clone the private PigN repo. So normal builds
// (JitPack included) take libpign_jni.so from prebuilt/pign-native.zip, which
// scripts/package_pign_native.sh rebuilds after every PigN update. Setting stardustJxlPrefix builds PigN
// from source instead; that is how the script makes the zip.
val jxlPrefix = providers.gradleProperty("stardustJxlPrefix").orNull
val pignFromSource = !jxlPrefix.isNullOrBlank()
val pignPrebuiltZip = file("prebuilt/pign-native.zip")

/**
 * Unpacks <abi>/libpign_jni.so from the prebuilt zip into a jniLibs directory. When a PigN checkout is at a
 * different commit than the zip was built from, it warns and carries on: the zip is rebuilt only when someone
 * runs scripts/package_pign_native.sh, on purpose.
 */
abstract class UnpackPignNative : DefaultTask() {
    // A missing zip fails here, naming the path: a release without libpign_jni.so would build fine and
    // then fail every file transfer at runtime with UnsatisfiedLinkError.
    @get:InputFile abstract val zip: RegularFileProperty
    /** HEAD of the libs/PigN checkout; absent when PigN is not checked out (JitPack), and then unchecked. */
    @get:Input @get:Optional abstract val pignCheckoutCommit: Property<String>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty
    @get:javax.inject.Inject abstract val fs: FileSystemOperations
    @get:javax.inject.Inject abstract val archives: ArchiveOperations

    @TaskAction
    fun unpack() {
        val checkout = pignCheckoutCommit.orNull
        if (checkout != null) {
            // Must agree with the "pign:" line package_pign_native.sh writes into PIGN_NATIVE.txt.
            val manifest = archives.zipTree(zip).matching { include("PIGN_NATIVE.txt") }.singleOrNull()?.readText()
            val built = manifest?.let {
                Regex("""^pign:.*\(([0-9a-f]{40})\)\s*$""", RegexOption.MULTILINE).find(it)?.groupValues?.get(1)
            }
            if (built != checkout) {
                logger.warn(
                    "w: prebuilt/pign-native.zip was built from PigN ${built ?: "<unknown>"}, but libs/PigN is at " +
                        "$checkout; building with the zip. To ship this PigN: bash stardust/scripts/package_pign_native.sh"
                )
            }
        }
        fs.sync {
            from(archives.zipTree(zip)) { include("*/libpign_jni.so") }
            into(outputDir)
        }
    }
}

val unpackPignNative = tasks.register<UnpackPignNative>("unpackPignNative") {
    zip.set(pignPrebuiltZip)
    val pignDir = file("libs/PigN")
    // Only a real checkout (PigN is a hand-made, git-ignored checkout, absent on JitPack): an empty or
    // partial directory there would make `git -C` answer with this repository's HEAD instead.
    if (File(pignDir, "CMakeLists.txt").exists()) {
        pignCheckoutCommit.set(
            providers.exec {
                commandLine("git", "-C", pignDir.path, "rev-parse", "HEAD")
                isIgnoreExitValue = true
            }.standardOutput.asText.map { out -> out.trim().takeIf { it.matches(Regex("[0-9a-f]{40}")) } }
        )
    }
}

// ─── Room schema export ──────────────────────────────────────────────────────
// AppDatabase has no destructive-migration fallback, so every schema change
// needs a real Migration. Exported schemas are what those migrations get
// written and tested against; they are committed alongside the code.
kapt {
    arguments {
        arg("room.schemaLocation", "$projectDir/schemas")
    }
}

android {
    namespace = "com.commcrete.stardust"
    compileSdk = 34
    buildFeatures {
        buildConfig = true // ✅ Enable BuildConfig for library module
        aidl = true // IRemoteMic: the remote microphone's binder interface (audio/v2/framework/remote)
    }
    // MigrationTestHelper reads the exported schemas (see kapt room.schemaLocation above) as assets.
    sourceSets.getByName("androidTest").assets.srcDir("$projectDir/schemas")
    defaultConfig {
        minSdk = 26

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
        buildConfigField("String", "Crypt", "\"$apiKey\"")

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
        if (enableRnnoise) {
            externalNativeBuild {
                cmake {
                    cFlags += listOf("-O3", "-ffast-math")
                    arguments += listOf("-DANDROID_STL=c++_static")
                }
            }
        }
        // PigN from source, with method 4 (JPEG_JXL): only when -PstardustJxlPrefix=<dir> (or the same key
        // in ~/.gradle/gradle.properties) points at a per-ABI libjxl install; see src/main/cpp/CMakeLists.txt.
        // Otherwise libpign_jni.so comes from prebuilt/pign-native.zip (see unpackPignNative above).
        // PigN finds libjxl through pkg-config. Optional: when unset, the one on PATH is used.
        val pkgConfig = providers.gradleProperty("stardustPkgConfig").orNull
        if (pignFromSource) {
            externalNativeBuild {
                cmake {
                    // c++_static: libjxl is C++, and the plugin has no shared libc++ to rely on.
                    arguments += listOf("-DSTARDUST_JXL_PREFIX=$jxlPrefix", "-DANDROID_STL=c++_static")
                    if (!pkgConfig.isNullOrBlank()) arguments += "-DPKG_CONFIG_EXECUTABLE=$pkgConfig"
                }
            }
        } else {
            externalNativeBuild {
                cmake {
                    // CMake must not build its own libpign_jni.so too: two copies fail the jniLibs merge.
                    arguments += "-DSTARDUST_PIGN_PREBUILT=ON"
                }
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
//            proguardFiles(
//                getDefaultProguardFile("proguard-android-optimize.txt"),
//                "proguard-rules.pro"
//            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

}

if (!pignFromSource) {
    androidComponents {
        onVariants { variant ->
            // Wired through the variant API so every task that reads jniLibs depends on the unpack.
            variant.sources.jniLibs?.addGeneratedSourceDirectory(unpackPignNative, UnpackPignNative::outputDir)
        }
    }
}

dependencies {

    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.media3:media3-common:1.4.0")
    implementation("androidx.navigation:navigation-runtime-ktx:2.7.7")
    testImplementation("junit:junit:4.13.2")
    // Virtual time: the send pipeline's watchdogs are measured in tens of seconds, and a test that
    // waited them out in real time would never be run.
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.6.4")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")


    //BLE
    implementation("no.nordicsemi.android:ble:2.7.4")
    implementation("no.nordicsemi.android:ble-common:2.7.4")

    //Location
    implementation("com.google.android.gms:play-services-location:21.0.1")

    //Data
    implementation ("com.squareup.retrofit2:converter-gson:2.9.0")

    val room_version = "2.6.1"

    implementation("androidx.room:room-runtime:$room_version")
    annotationProcessor("androidx.room:room-compiler:$room_version")

    // To use Kotlin annotation processing tool (kapt)
    kapt("androidx.room:room-compiler:$room_version")
    // optional - Kotlin Extensions and Coroutines support for Room
    implementation("androidx.room:room-ktx:$room_version")

    // optional - RxJava2 support for Room
    implementation("androidx.room:room-rxjava2:$room_version")

    // optional - RxJava3 support for Room
    implementation("androidx.room:room-rxjava3:$room_version")

    // optional - Guava support for Room, including Optional and ListenableFuture
    implementation("androidx.room:room-guava:$room_version")

    // optional - Test helpers
    testImplementation("androidx.room:room-testing:$room_version")
    // MigrationTestHelper: migrations are tested on a device, against the exported schemas.
    androidTestImplementation("androidx.room:room-testing:$room_version")

    // optional - Paging 3 Integration
    implementation("androidx.room:room-paging:$room_version")

    //Exo player
    implementation ("com.google.android.exoplayer:exoplayer:2.19.1")
    //easy permission
    implementation ("pub.devrel:easypermissions:3.0.0")

    implementation ("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.6.4")

    implementation ("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")

    implementation ("com.github.mik3y:usb-serial-for-android:3.8.0")


    // RNNoise (xiph) — neural noise suppression, 48 kHz / 480-sample frames.
    // Loaded at runtime by RnNoiseProcessor via reflection. Uncomment ONE of
    // the options below to enable real denoising; otherwise the processor
    // falls back to pass-through and the recording pipeline still works.
    //
    // Option A — public JitPack wrapper (drop-in, no NDK setup):
    // implementation("com.github.theeasiestway:android-rnnoise:1.0.4")
    //
    // Option B — your own JNI shim around xiph/rnnoise: place librnnoise.so
    // under src/main/jniLibs/<abi>/ plus a small Kotlin/Java class whose
    // package matches one of the auto-discovery candidates documented in
    // RnNoiseProcessor.kt.

    implementation ("androidx.lifecycle:lifecycle-livedata-ktx:2.8.3")

    implementation ("com.github.shlomi-commcrete:TestNewLib4:0.0.14")

    implementation ("androidx.compose.material:material-icons-core:1.6.3")
    implementation ("androidx.compose.material:material-icons-extended:1.6.3")

    //Excel
    implementation ("org.apache.poi:poi-ooxml:5.2.3")
//    implementation ("org.apache.commons:commons-compress:1.21")
    implementation ("androidx.security:security-crypto:1.0.0")

    implementation("org.pytorch:pytorch_android_lite:2.1.0")

    implementation("org.pytorch:pytorch_android_torchvision_lite:2.1.0")

//    implementation(files("libs/ATAK-Plugin-pytorch-mx-plugin-2.1-99a20191-5.0.0-civ-debug.aar"))

//
//    configurations.configureEach {
//        exclude(group = "org.pytorch", module = "pytorch_android")
//        exclude(group = "org.pytorch", module = "pytorch_android_torchvision")
//    }
}



afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])

                groupId = "com.commcrete.stardust"
                artifactId = "stardust"
                version = "0.0.300"
            }
        }
    }
}
