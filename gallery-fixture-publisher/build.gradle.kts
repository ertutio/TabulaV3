plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.tabula.fixturepublisher"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.tabula.fixturepublisher"
        minSdk = 26
        targetSdk = 36
    }
}
