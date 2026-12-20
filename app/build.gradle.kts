import java.io.FileOutputStream
import java.util.Base64
import java.util.zip.GZIPInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val demoFirmwareAssets = layout.buildDirectory.dir("generated/demoFirmwareAssets")
val generateDemoFirmwareAssets by tasks.registering {
    val sourceParts = listOf(
        rootProject.file("firmware/prebuilt/W80xDemo-core.fls.gz.b64.part00"),
        rootProject.file("firmware/prebuilt/W80xDemo-core.fls.gz.b64.part01")
    )
    inputs.files(sourceParts)
    outputs.dir(demoFirmwareAssets)

    doLast {
        if (!sourceParts.all { it.isFile }) {
            throw GradleException("Не найдены части встроенной демо-прошивки в firmware/prebuilt")
        }
        val encoded = sourceParts.sortedBy { it.name }
            .joinToString(separator = "") { it.readText(Charsets.UTF_8) }
        val compressed = Base64.getMimeDecoder().decode(encoded)
        val core = GZIPInputStream(compressed.inputStream()).use { it.readBytes() }

        val expectedMagic = byteArrayOf(0x9F.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xA0.toByte())
        check(core.size >= 31648) { "Слишком короткий FLS-образ: ${core.size} байт" }
        check(core.copyOfRange(0, 4).contentEquals(expectedMagic)) { "Неверная сигнатура secboot в FLS" }
        check(core.copyOfRange(31644, 31648).contentEquals(expectedMagic)) { "Неверная сигнатура приложения в FLS" }
        check(core.size <= 1024 * 1024) { "Базовый FLS-образ больше Flash W806: ${core.size} байт" }

        val outputDir = demoFirmwareAssets.get().dir("demo").asFile
        outputDir.mkdirs()
        listOf(
            "W80xDemo-W801.fls" to (2 * 1024 * 1024),
            "W80xDemo-W806.fls" to (1 * 1024 * 1024)
        ).forEach { (fileName, targetSize) ->
            val output = outputDir.resolve(fileName)
            FileOutputStream(output).use { stream ->
                stream.write(core)
                val padding = ByteArray(64 * 1024) { 0xFF.toByte() }
                var remaining = targetSize - core.size
                while (remaining > 0) {
                    val count = minOf(remaining, padding.size)
                    stream.write(padding, 0, count)
                    remaining -= count
                }
            }
            logger.lifecycle("Подготовлен $fileName: $targetSize байт (данные: ${core.size} байт)")
        }
    }
}

android {
    namespace = "dev.w801.flasher"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.w801.flasher"
        minSdk = 24
        targetSdk = 34
        versionCode = 2
        versionName = "1.1"
    }

    buildTypes {
        release {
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
