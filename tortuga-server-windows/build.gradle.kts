plugins { kotlin("jvm"); id("org.jetbrains.compose"); id("org.jetbrains.kotlin.plugin.compose") }

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":core-ui"))
    implementation(project(":core-sync"))
    implementation(compose.desktop.currentOs)
    implementation("org.xerial:sqlite-jdbc:3.49.1.0")
    implementation("net.java.dev.jna:jna-platform:5.17.0")
    implementation("org.jmdns:jmdns:3.5.9")
}

compose.desktop { application { mainClass = "tortuga.desktop.MainKt" } }

/** Plain folder of jars for the Windows installer (installer/build.ps1). */
tasks.register<Copy>("stage") {
    dependsOn(tasks.jar)
    from(configurations.runtimeClasspath); from(tasks.jar)
    into(layout.buildDirectory.dir("stage/app"))
}
