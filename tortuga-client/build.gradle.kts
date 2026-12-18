import java.util.Properties
plugins { id("com.android.application"); kotlin("android"); id("org.jetbrains.compose"); id("org.jetbrains.kotlin.plugin.compose") }

val sign = Properties().apply { File(System.getProperty("user.home"), ".tortuga-signing/signing.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }

android {
    namespace = "tortuga.client"; compileSdk = 36
    defaultConfig { applicationId = "quest.bootybay.tortuga.remote"; minSdk = 30; targetSdk = 35; versionCode = 1; versionName = "0.1.0" }
    if (sign.getProperty("storeFile") != null) signingConfigs.create("rel") {
        storeFile = File(sign.getProperty("storeFile")); storePassword = sign.getProperty("password"); keyAlias = "tortuga"; keyPassword = sign.getProperty("password")
    }
    buildTypes { getByName("release") { isMinifyEnabled = false; signingConfigs.findByName("rel")?.let { signingConfig = it } } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    packaging { resources { excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*") } }
}
kotlin { jvmToolchain(21); compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation(project(":core-ui")); implementation(project(":core-sync"))
    implementation("androidx.activity:activity-compose:1.10.1"); implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.work:work-runtime-ktx:2.10.1"); implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}
