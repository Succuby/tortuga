plugins { kotlin("jvm"); kotlin("plugin.serialization") }

kotlin { jvmToolchain(21); compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
java { targetCompatibility = JavaVersion.VERSION_17; sourceCompatibility = JavaVersion.VERSION_17 }

dependencies {
    api(project(":core-common"))
    api("org.nanohttpd:nanohttpd:2.3.1")
    api("org.bouncycastle:bcpkix-jdk18on:1.80")
    testImplementation(kotlin("test"))
    testImplementation("org.xerial:sqlite-jdbc:3.49.1.0")
}
tasks.test { useJUnitPlatform() }
