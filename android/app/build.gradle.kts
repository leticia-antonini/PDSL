plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.pdsl.reader"
    // Compose BOM 2026.11 pede o SDK 37.1 (Android 17 QPR1).
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "dev.pdsl.reader"
        // Android 12+: Material You (cores dinâmicas), ImageDecoder com AVIF, splash screen nativa.
        minSdk = 31
        targetSdk = 37
        // O workflow de release passa a versão pela tag (ex.: v0.3.1 → 0.3.1 e 301).
        versionCode = providers.gradleProperty("pdsl.versionCode").orNull?.toInt() ?: 2
        versionName = providers.gradleProperty("pdsl.versionName").orNull ?: "0.2.0"
    }

    signingConfigs {
        // ATENÇÃO: chave e senhas ficam no repositório público por decisão do projeto, para o
        // workflow de release não precisar de Secrets. Qualquer pessoa pode assinar um APK
        // que o Android aceita como atualização deste app. Para distribuir de verdade, troque
        // por uma chave guardada em Secrets do GitHub.
        create("release") {
            storeFile = file("release.keystore")
            storePassword = "CDyWaU8GO8aFyK40VJv5MHROl64x"
            keyAlias = "pdsl"
            keyPassword = "CDyWaU8GO8aFyK40VJv5MHROl64x"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Exigido pelo Readium 3.4.
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "/META-INF/INDEX.LIST", "/META-INF/DEPENDENCIES")
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.work.runtime.ktx)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.client.websockets)
    implementation(libs.ktor.serialization.json)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    // EPUB: Readium Kotlin Toolkit
    implementation(libs.readium.shared)
    implementation(libs.readium.streamer)
    implementation(libs.readium.navigator)

    // CBR (RAR4)
    implementation(libs.junrar)

    coreLibraryDesugaring(libs.desugar.jdk.libs)

    testImplementation(libs.junit)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.kotlinx.coroutines.test)
}
