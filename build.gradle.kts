import java.net.URI
import java.security.MessageDigest

plugins {
    java
    application
}

group = "io.github.jacksongrow0"
version = "0.1.0"

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

repositories {
    mavenCentral()
}

// GrimAC publishes only a Bukkit jar. grim-pumpkin runs it unchanged and never starts its Bukkit entrypoint, so the
// pinned release is downloaded and checked here rather than taken from a Maven repository. To upgrade, change both.
val grimUrl = "https://cdn.modrinth.com/data/LJNGWSvH/versions/U78MQ1Y4/grimac-bukkit-2.3.75-2168f82.jar"
val grimSha256 = "8f29f5a358c5a9dc283152a6d42540576df495f8cb91cf210351057b1aff0e47"
val grimJar = layout.buildDirectory.file("grim/grimac.jar")

val downloadGrim by tasks.registering {
    description = "Downloads the pinned GrimAC jar and checks its SHA-256."
    outputs.file(grimJar)
    inputs.property("url", grimUrl)
    inputs.property("sha256", grimSha256)
    doLast {
        val target = grimJar.get().asFile
        target.parentFile.mkdirs()
        val bytes = URI(grimUrl).toURL().openStream().use { it.readBytes() }
        val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        check(actual == grimSha256) { "GrimAC jar checksum mismatch: expected $grimSha256, got $actual" }
        target.writeBytes(bytes)
    }
}

dependencies {
    // The Netty Grim's PacketEvents expects on the classpath (it doesn't shade one).
    implementation("io.netty:netty-all:4.1.118.Final")
    implementation(files(grimJar).builtBy(downloadGrim))
    // What a Bukkit server provides and Grim's jar leaves out.
    implementation("com.google.code.gson:gson:2.14.0")
    implementation("com.google.guava:guava:33.4.0-jre")
    implementation("org.yaml:snakeyaml:2.5")
    runtimeOnly("org.xerial:sqlite-jdbc:3.50.3.0") // Grim's default history datastore.

    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Grim reads GrimPlatformOverride from the JVM command line when its classes load (see GrimPumpkin).
// GrimKickOnViaProxy=false: Grim kicks players a ViaVersion proxy reports unless it knows it is behind a proxy, which only
// its Bukkit side can tell. The relay is always behind one; it exempts players ViaVersion translates instead.
val jvmFlags = listOf("-DGrimPlatformOverride=fabric", "-DGrimKickOnViaProxy=false", "--enable-native-access=ALL-UNNAMED")

application {
    mainClass = "io.github.jacksongrow0.grimpumpkin.Main"
    applicationDefaultJvmArgs = jvmFlags
}

distributions.main {
    contents { from("LICENSE", "README.md") }
}

// The test bot and the Pumpkin harness, released for extensions' own live tests.
val testJar by tasks.registering(Jar::class) {
    archiveClassifier = "tests"
    from(sourceSets.test.get().output)
}

tasks.test {
    useJUnitPlatform()
    jvmArgs(jvmFlags)
    // The live test starts a real Pumpkin server when PUMPKIN_BIN points at one; otherwise it is skipped.
    environment("PUMPKIN_BIN", System.getenv("PUMPKIN_BIN") ?: "")
    testLogging { events("passed", "skipped", "failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
