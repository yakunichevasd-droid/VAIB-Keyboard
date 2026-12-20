plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lev.expressive"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.lev.expressive"
        minSdk = 29
        targetSdk = 34
        // номер сборки GitHub — каждое обновление получает свой номер и ставится поверх
        val build = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionCode = build
        versionName = "1.$build"
    }
    // отдельный APK под каждый тип процессора телефона — так файл в разы легче
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true      // один файл, который ставится на любой телефон
        }
    }
    // нативные библиотеки (переводчик) храним сжатыми — меньше скачивать
    packaging { jniLibs { useLegacyPackaging = true } }
    signingConfigs {
        getByName("debug") {
            // свой секретный ключ (секреты KEYSTORE_B64 и KEYSTORE_PASS в GitHub) — подделать обновление нельзя.
            // Пока секретов нет — старый общий ключ из репозитория.
            val ks = System.getenv("PRIMM_KEYSTORE")
            if (ks != null && file(ks).exists()) {
                storeFile = file(ks)
                storeType = "pkcs12"
                storePassword = System.getenv("PRIMM_KS_PASS")
                keyAlias = "primm"
                keyPassword = System.getenv("PRIMM_KS_PASS")
            } else {
                storeFile = file("debug.keystore")
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // переводчик прямо на телефоне (Google ML Kit); языки скачиваются один раз
    implementation("com.google.mlkit:translate:17.0.3")
}
