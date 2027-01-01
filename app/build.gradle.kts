import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 디버그·배포 모두 같은 키로 서명한다. 그래야 서로 덮어 깔 수 있다. (키를 잃으면 업데이트 불가)
val ksFile: File = rootProject.file("keystore/keystore.properties")
val ks = Properties().apply { if (ksFile.exists()) ksFile.inputStream().use { this.load(it) } }

android {
    namespace = "com.serverus"
    compileSdk = 35
    buildToolsVersion = "35.0.1"

    defaultConfig {
        applicationId = "com.serverus"   // 바꾸면 안 됨: Samba 바이너리 안의 경로와 길이까지 맞춰져 있다
        minSdk = 30
        targetSdk = 35
        versionCode = 108
        versionName = "0.2.6"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += "arm64-v8a" }
    }
    signingConfigs {
        if (ksFile.exists()) create("app") {
            storeFile = rootProject.file("keystore/" + ks.getProperty("storeFile"))
            storePassword = ks.getProperty("storePassword")
            keyAlias = ks.getProperty("keyAlias")
            keyPassword = ks.getProperty("keyPassword")
        }
    }
    buildTypes {
        val key = signingConfigs.findByName("app") ?: signingConfigs.getByName("debug")
        debug { signingConfig = key }
        release { signingConfig = key }
    }
    packaging {
        // Samba 실행 파일이 nativeLibraryDir 에 실제 파일로 풀려 있어야 실행할 수 있다
        resources { excludes += setOf("META-INF/versions/**", "META-INF/DEPENDENCIES", "META-INF/*.md", "META-INF/LICENSE*", "META-INF/NOTICE*") }
        jniLibs { useLegacyPackaging = true; keepDebugSymbols += "**/libsv_*.so" }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true; aidl = true }
    testOptions { unitTests.isReturnDefaultValues = true; unitTests.all { it.maxParallelForks = 4 } }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    val bom = platform("androidx.compose:compose-bom:2025.01.00")
    implementation(bom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")

    // 영상·소리 플레이어
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-ui:1.8.0")
    implementation("androidx.media3:media3-session:1.8.0")

    // 서버: FTP(S), SFTP
    implementation("org.apache.ftpserver:ftpserver-core:1.2.0")
    implementation("org.apache.sshd:sshd-core:2.14.0")

    implementation("org.bouncycastle:bcpkix-jdk18on:1.79")

    // 다른 서버에 접속
    implementation("com.hierynomus:smbj:0.14.0")
    implementation("com.rapid7.client:dcerpc:0.12.13")
    implementation("com.hierynomus:sshj:0.39.0")
    implementation("commons-net:commons-net:3.11.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // 7z·RAR 풀기, 7z 만들기
    implementation("com.github.omicronapps:7-Zip-JBinding-4Android:Release-16.02-2.03")

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
