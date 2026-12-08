plugins {
    id("com.android.application")
}

android {
    namespace = "com.bench.spotifyadskip"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.bench.spotifyadskip"
        minSdk = 27
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("META-INF/*")
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    // Xposed API only. No runtime deps on purpose: LSPatch merges these classes
    // into the Spotify dex, so anything extra risks a clash with Spotify's own
    // bundled libraries.
    compileOnly("de.robv.android.xposed:api:82")
}
