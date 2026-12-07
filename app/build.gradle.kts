import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

// ---------------------------------------------------------------------------
// v1.1.0 — RELEASE SIGNING with a STABLE keystore (needed so each new APK can
// install over the previous one and the app can update itself).
// Values come from, in order:
//   1. keystore.properties at the project root (local builds; git-ignored):
//        storeFile=/absolute/or/relative/path/universal-downloader-release.jks
//        storePassword=...
//        keyAlias=universaldownloader
//        keyPassword=...
//   2. Environment variables (GitHub Actions, filled from repository secrets):
//        UD_KEYSTORE_PATH, UD_KEYSTORE_PASSWORD, UD_KEY_ALIAS, UD_KEY_PASSWORD
// No keystore or password is ever committed. A release build WITHOUT these
// values FAILS with a clear message — it never falls back to a debug key.
// Debug builds and unit tests do not need them.
// ---------------------------------------------------------------------------
val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

fun releaseSigningValue(propertyKey: String, envKey: String): String? =
    keystoreProperties.getProperty(propertyKey)?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv(envKey)?.trim()?.takeIf { it.isNotEmpty() }

val releaseStorePath = releaseSigningValue("storeFile", "UD_KEYSTORE_PATH")
val releaseStorePassword = releaseSigningValue("storePassword", "UD_KEYSTORE_PASSWORD")
val releaseKeyAlias = releaseSigningValue("keyAlias", "UD_KEY_ALIAS")
val releaseKeyPassword = releaseSigningValue("keyPassword", "UD_KEY_PASSWORD")
val releaseStoreFile = releaseStorePath?.let { rootProject.file(it) }
val missingReleaseSigning = buildList {
    if (releaseStoreFile == null) add("keystore file (storeFile / UD_KEYSTORE_PATH)")
    else if (!releaseStoreFile.isFile) add("keystore file not found at ${releaseStoreFile.path}")
    if (releaseStorePassword == null) add("storePassword / UD_KEYSTORE_PASSWORD")
    if (releaseKeyAlias == null) add("keyAlias / UD_KEY_ALIAS")
    if (releaseKeyPassword == null) add("keyPassword / UD_KEY_PASSWORD")
}
val releaseSigningReady = missingReleaseSigning.isEmpty()

gradle.taskGraph.whenReady {
    val wantsRelease = allTasks.any {
        it.project == project && it.name in setOf("assembleRelease", "packageRelease", "bundleRelease")
    }
    if (wantsRelease && !releaseSigningReady) {
        throw GradleException(
            "Release signing is not configured, so no release APK was built (a debug-signed " +
                "release would break app updates). Missing: " + missingReleaseSigning.joinToString("; ") +
                ". Add keystore.properties locally or the GitHub secrets UD_KEYSTORE_BASE64, " +
                "UD_KEYSTORE_PASSWORD, UD_KEY_ALIAS, UD_KEY_PASSWORD (see README, v1.1.0)."
        )
    }
}

android {
    namespace = "com.universaldownloader"
    compileSdk = 35
    // Usa o build-tools já instalado no SDK (35.0.0); sem isso o AGP 8.5.2
    // tentaria baixar o 34.0.0.
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.universaldownloader"
        minSdk = 26
        targetSdk = 35
        versionCode = 14
        versionName = "1.1.0"

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        create("release") {
            if (releaseSigningReady) {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            // v1.1.0: stable release key (see the signing block at the top).
            signingConfig = if (releaseSigningReady) signingConfigs.getByName("release") else null
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
        compose = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            // v1.0.5 — OBRIGATÓRIO para o yt-dlp funcionar no aparelho.
            // O youtubedl-android executa binários empacotados como .so
            // (libpython.zip.so, libffmpeg.so, libaria2c.so, libqjs.so) a
            // partir do nativeLibraryDir. Com minSdk >= 23 o AGP 8 deixa as
            // libs nativas COMPRIMIDAS dentro do APK (extractNativeLibs=false)
            // e esse diretório fica vazio — o YoutubeDL.init() falhava com
            // "failed to initialize" e o motor yt-dlp ficava DESABILITADO
            // em todo aparelho (era o aviso "Modo direto ativo"). Isto
            // equivale a android:extractNativeLibs="true".
            useLegacyPackaging = true
            // ffmpeg-kit e youtubedl-android podem trazer o mesmo runtime C++.
            pickFirsts += "**/libc++_shared.so"
        }
    }
    splits {
        abi {
            isEnable = false
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.5")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.5")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.navigation:navigation-compose:2.7.7")
    implementation("androidx.work:work-runtime-ktx:2.9.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3:1.3.0")
    implementation("androidx.compose.material:material-icons-extended:1.7.0")
    implementation("androidx.compose.foundation:foundation") // HorizontalPager da navegação Liquid Glass (v1.0.4: merge glass)
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Real media extraction (no DRM): NewPipe Extractor covers YouTube, SoundCloud, PeerTube, Bandcamp, media.ccc.de
    // O JitPack usa a tag do GitHub COMO versão — a tag é "v0.25.2" (com "v"); sem o "v" o JitPack responde 404.
    // v1.0.5: v0.25.2 -> v0.27.1. A 0.25.2 sofria com o "SABR" do YouTube:
    // os formatos adaptativos (720p/1080p/1440p/4K) não vinham e só sobrava
    // o progressivo 360p (itag 18) — era a "qualidade 320p" do usuário.
    // A v0.26.3 trocou o cliente do player para contornar o SABR e a
    // v0.27.x atualizou o n-sig (evita estrangulamento do download).
    // A v0.27 exige Java 17 (o projeto já compila com 17).
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.27.1")
    // yt-dlp (youtubedl-android) — v1.0.5: 0.15.0 (JitPack, 2023, Python 3.8)
    // -> 0.18.1 (Maven Central, fork mantido pelo autor do Seal). Motivos:
    // (1) o yt-dlp atual não roda mais no Python 3.8 do 0.15.0 — a
    // atualização automática do binário deixava o motor quebrado;
    // (2) o 0.18 traz o QuickJS (--js-runtimes) que o YouTube exige hoje;
    // (3) a API usada aqui (YoutubeDL.init/execute/getInfo/
    // destroyProcessById/updateYoutubeDL, FFmpeg/Aria2c.getInstance().init)
    // é a mesma. O módulo ffmpeg é necessário para o yt-dlp MESCLAR vídeo
    // + áudio (sem ele o yt-dlp caía no formato único 360p).
    // v1.0.10: 0.18.1 is still the latest youtubedl-android on Maven Central
    // (2025-11-16), but the yt-dlp binary it bundles is older than the
    // current stable. The app overrides the library resource with
    // app/src/main/res/raw/ytdlp = yt-dlp 2026.12.06 (zipapp, SHA-256
    // 72dc239eb5d7706361f166198753981d5353ef2d44672d0a5034a57ce595b26d),
    // and the runtime STABLE updater keeps it current afterwards.
    val youtubedlAndroid = "0.18.1"
    implementation("io.github.junkfood02.youtubedl-android:library:$youtubedlAndroid")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$youtubedlAndroid")
    implementation("io.github.junkfood02.youtubedl-android:aria2c:$youtubedlAndroid")

    // FFmpeg for merging separate video+audio streams and for MP3 audio extraction
    implementation("com.arthenica:ffmpeg-kit-min:6.0-2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    // v1.0.10: VideoFormat/VideoInfo (youtubedl-android 0.18.1) are all-`val`
    // Jackson models with no setters — fixtures can only be built the way
    // the library itself builds them, by deserializing JSON. Same Jackson
    // version the library uses (2.11.1, Apache-2.0, free).
    testImplementation("com.fasterxml.jackson.core:jackson-databind:2.11.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}

// Testes de unidade (JVM) rodam num processo separado: não herdam as
// systemProps do daemon nem o JAVA_TOOL_OPTIONS. Sem isso, o teste de
// extração REAL não alcança a internet neste sandbox (proxy com auth).
// Repassa o proxy definido em gradle.properties (systemProp.*) e força
// IPv4 (o sandbox bloqueia TCP IPv6). A senha nunca é escrita aqui —
// é lida do gradle.properties em tempo de build.
tasks.withType<Test>().configureEach {
    val proxyKeys = listOf(
        "http.proxyHost", "http.proxyPort",
        "https.proxyHost", "https.proxyPort",
        "http.proxyUser", "http.proxyPassword",
        "https.proxyUser", "https.proxyPassword",
        "http.nonProxyHosts", "https.nonProxyHosts"
    )
    for (key in proxyKeys) {
        val value = project.findProperty("systemProp.$key") as? String
        if (!value.isNullOrBlank()) systemProperty(key, value)
    }
    systemProperty("java.net.preferIPv4Stack", "true")
}
