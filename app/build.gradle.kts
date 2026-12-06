/*
 * build.gradle.kts (app)
 *
 * DIPENDENZE STARPRNT SDK:
 * Gli archivi ufficiali Star Micronics sono già presenti in app/libs/:
 *   - stario.aar            (livello basso: StarIOPort, PortInfo, Bluetooth ...)
 *   - starioextension.aar   (StarIoExtManager + ICommandBuilder/PrintItems)
 * Se in futuro servissero versioni più aggiornate, scaricare lo StarPRNT SDK da
 * https://www.starmicronics.com/support/sdkdocumentation.aspx
 * e sostituire i file .aar in app/libs/ (il blocco dependencies() li include
 * automaticamente tramite fileTree).
 */
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.start300iprinter"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.start300iprinter"
        minSdk = 31
        targetSdk = 34
        versionCode = 16
        versionName = "1.16"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            // Firma con la chiave di debug per rendere l'APK release installabile
            // senza configurazione extra. Sostituire con un keystore proprio per
            // la pubblicazione su Play Store.
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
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
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    // ---- StarPRNT SDK ufficiale (file locali in app/libs) ----
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar"))))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.cardview:cardview:1.0.0")
    implementation("androidx.coordinatorlayout:coordinatorlayout:1.2.0")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.fragment:fragment-ktx:1.8.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.2")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
