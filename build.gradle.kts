plugins {
    java
    id("com.gradleup.shadow") version "8.3.10"
}

group = "ru.sorfin"
version = "2.0.0"

repositories {
    mavenCentral()
    maven("https://hub.spigotmc.org/nexus/content/repositories/snapshots/")
}

dependencies {
    compileOnly("org.spigotmc:spigot-api:1.17.1-R0.1-SNAPSHOT")
    implementation("org.bstats:bstats-bukkit:3.2.1")

    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testImplementation("com.google.code.gson:gson:2.11.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

sourceSets.main {
    java.srcDirs(
        "shared/core/src/main/java",
        "shared/server-metrics/src/main/java"
    )
    resources.srcDir("shared/server-metrics/src/main/resources")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.named<JavaCompile>("compileJava") {
    options.release.set(16)
}

tasks.named<JavaCompile>("compileTestJava") {
    options.release.set(21)
}

tasks.test {
    useJUnitPlatform()
}

tasks.processResources {
    filteringCharset = "UTF-8"
    val bstatsPluginId = providers.gradleProperty("bstatsPluginId").orElse("34825")
    inputs.property("bstatsPluginId", bstatsPluginId)
    inputs.property("pluginVersion", project.version)
    filesMatching("plugin.yml") {
        expand("version" to project.version)
    }
    filesMatching("config.yml") {
        expand("bstatsPluginId" to bstatsPluginId.get())
    }
}

tasks.jar {
    enabled = false
}

tasks.shadowJar {
    archiveFileName.set("WorldHeightLimit-v${project.version}-Server-1.17-26.3.jar")
    relocate("org.bstats", "ru.sorfin.worldheightlimit.libs.bstats")
}

tasks.build {
    dependsOn(tasks.shadowJar)
}
