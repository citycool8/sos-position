plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "fr.citycool.sosposition"
    compileSdk = 34

    defaultConfig {
        applicationId = "fr.citycool.sosposition"
        minSdk = 30
        targetSdk = 34
        // Numéro de version = numéro de compilation GitHub : chaque nouvelle version s'installe par-dessus l'ancienne.
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
    }

    // Signature : clé privée fournie par un secret GitHub (SIGNING_KEY_B64) si elle existe,
    // sinon clé de débogage générée par la compilation (les mises à jour demandent alors de réinstaller).
    val ks = System.getenv("SIGNING_KEYSTORE")
    signingConfigs {
        if (ks != null && file(ks).exists()) {
            create("sos") {
                storeFile = file(ks)
                storePassword = System.getenv("SIGNING_PASSWORD")
                keyAlias = System.getenv("SIGNING_ALIAS") ?: "sos"
                keyPassword = System.getenv("SIGNING_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("sos") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}
