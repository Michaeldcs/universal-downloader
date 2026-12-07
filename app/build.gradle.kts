plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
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
        versionCode = 5
        versionName = "1.0.4"

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildTypes {
        release {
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
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.25.2")
    // yt-dlp wrapper para TikTok / Instagram / Facebook / X.
    // v1.0.3: o upgrade para o youtubedl-android 0.18.1 (Maven Central,
    // `io.github.junkfood02.youtubedl-android:library`) foi TENTADO e
    // ABANDONADO: o artefato existe no Central e no espelho Google
    // (POM/AAR/.module retornam HTTP 200 via curl), mas o Gradle aqui
    // não resolve o módulo (FAILED persistente, sem erro de transferência
    // capturado; o proxy de saída reseta conexões de forma intermitente —
    // ver log do `:app:dependencies`). Como o yt-dlp empacotado pode ser
    // atualizado em runtime pelo próprio `YoutubeDL.updateYoutubeDL`
    // (v1.0.3: atualização pró-ativa 1x/24h em `YtDlpEngine`), o 0.15.0
    // continua valendo: o binário 2023.03.04 é substituído por um yt-dlp
    // atual na primeira execução com internet. Reavaliar o 0.18.1 quando
    // a rede do sandbox estabilizar.
    implementation("com.github.yausername:youtubedl-android:0.15.0")

    // FFmpeg for merging separate video+audio streams and for MP3 audio extraction
    implementation("com.arthenica:ffmpeg-kit-min:6.0-2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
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
