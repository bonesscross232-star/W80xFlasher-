plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val demoFirmwareAssets = layout.buildDirectory.dir("generated/demoFirmwareAssets")
val demoFirmwareFiles = listOf(
    rootProject.file("firmware/prebuilt/W80xDemo-W801.fls") to (2 * 1024 * 1024),
    rootProject.file("firmware/prebuilt/W80xDemo-W806.fls") to (1 * 1024 * 1024)
)

val generateDemoFirmwareAssets by tasks.registering {
    inputs.files(demoFirmwareFiles.map { it.first })
    outputs.dir(demoFirmwareAssets)

    doLast {
        if (!demoFirmwareFiles.all { (file, _) -> file.isFile }) {
            throw GradleException(
                "Не найдены собранные демо-прошивки. Сначала выполните firmware/tools/install_w80x_core.sh и firmware/tools/build_demo.sh"
            )
        }

        val expectedMagic = byteArrayOf(0x9F.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xA0.toByte())
        val outputDir = demoFirmwareAssets.get().dir("demo").asFile
        outputDir.mkdirs()

        demoFirmwareFiles.forEach { (source, expectedSize) ->
            val image = source.readBytes()
            check(image.size in 31648..expectedSize) {
                "${source.name}: размер ${image.size} байт вне допустимого диапазона 31648..$expectedSize"
            }
            check(image.copyOfRange(0, 4).contentEquals(expectedMagic)) {
                "${source.name}: неверная сигнатура secboot в начале FLS"
            }
            check(image.copyOfRange(31644, 31648).contentEquals(expectedMagic)) {
                "${source.name}: неверная сигнатура приложения в FLS"
            }

            val output = outputDir.resolve(source.name)
            source.copyTo(output, overwrite = true)
            logger.lifecycle("Проверен и подготовлен ${source.name}: ${image.size} байт (лимит $expectedSize)")
        }
    }
}

val releaseKeystorePath = providers.environmentVariable("ANDROID_KEYSTORE_PATH").orNull
val releaseKeystorePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").orNull
val hasReleaseSigning = listOf(
    releaseKeystorePath,
    releaseKeystorePassword,
    releaseKeyAlias,
    releaseKeyPassword
).all { !it.isNullOrBlank() }

android {
    namespace = "dev.w801.flasher"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.w801.flasher"
        minSdk = 24
        targetSdk = 34
        versionCode = 3
        versionName = "1.0.0"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
    }

    sourceSets.getByName("main").assets.srcDir(demoFirmwareAssets)
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.4")
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.8.4")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // USB-serial (CH340/CH34x, CP210x, FTDI, PL2303, CDC) — JitPack
    implementation("com.github.mik3y:usb-serial-for-android:3.12.0")
}

tasks.named("preBuild").configure {
    dependsOn(generateDemoFirmwareAssets)
}
