plugins {
    `java-library`
}

group = "dev.musheck.relay"
version = "0.1.0"

repositories { mavenCentral() }

dependencies {
    // Minecraft and ZenithProxy both ship Gson; the plugin/mod provides it at runtime.
    compileOnly("com.google.code.gson:gson:2.11.0")
    testImplementation("com.google.code.gson:gson:2.11.0")
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    // Runs on Java 21 (Minecraft 1.21.x, ZenithProxy) and newer.
    toolchain { languageVersion = JavaLanguageVersion.of(25) }
}
tasks.withType<JavaCompile>().configureEach { options.release = 21 }
tasks.test { useJUnitPlatform() }
