plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    application
}

group = "dev.pdsl"
version = "0.1.0"

repositories {
    mavenCentral()
}

val ktorVersion = "3.6.2"

dependencies {
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-netty:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
    implementation("io.ktor:ktor-server-websockets:$ktorVersion")
    implementation("io.ktor:ktor-server-partial-content:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
    implementation("io.ktor:ktor-server-forwarded-header:$ktorVersion")
    implementation("io.ktor:ktor-server-call-logging:$ktorVersion")
    implementation("io.ktor:ktor-server-cors:$ktorVersion")
    implementation("io.ktor:ktor-server-sessions:$ktorVersion")
    implementation("io.ktor:ktor-server-html-builder:$ktorVersion")
    implementation("io.ktor:ktor-server-auto-head-response:$ktorVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    implementation("org.xerial:sqlite-jdbc:3.54.1.0")
    implementation("at.favre.lib:bcrypt:0.10.2")
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    implementation("com.github.junrar:junrar:7.5.5")
    implementation("com.twelvemonkeys.imageio:imageio-webp:3.15.3")
    implementation("ch.qos.logback:logback-classic:1.6.8")

    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation("io.ktor:ktor-client-content-negotiation:$ktorVersion")
    testImplementation("io.ktor:ktor-client-websockets:$ktorVersion")
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("dev.pdsl.server.MainKt")
}

tasks.test {
    useJUnitPlatform()
    // File names with accents (import folder) need a UTF-8 locale for the JVM.
    environment("LANG", "C.UTF-8")
}
