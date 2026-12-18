plugins { kotlin("multiplatform"); id("com.android.library"); id("org.jetbrains.compose"); id("org.jetbrains.kotlin.plugin.compose") }

kotlin {
    jvmToolchain(21)
    androidTarget { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
    jvm { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
    sourceSets {
        commonMain.dependencies {
            api(project(":core-common"))
            api(compose.runtime); api(compose.foundation); api(compose.material3); api(compose.ui)
        }
        androidMain.dependencies { implementation("com.google.zxing:core:3.5.3"); implementation("androidx.activity:activity-compose:1.10.1") }
        jvmMain.dependencies { implementation("com.google.zxing:core:3.5.3"); implementation(compose.desktop.common) }
    }
}
android {
    namespace = "tortuga.ui"; compileSdk = 36
    defaultConfig { minSdk = 30 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
