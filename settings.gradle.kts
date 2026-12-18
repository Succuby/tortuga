pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "tortuga"
include(":core-common", ":core-sync", ":core-ui", ":tortuga-client", ":tortuga-server-android", ":tortuga-server-windows")
