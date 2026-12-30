plugins {
    id("java-library")
    id("com.gradleup.shadow") version "9.0.0-beta4"
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.extendedclip.com/releases/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")
    compileOnly("me.clip:placeholderapi:2.12.3")
    // Bundled into the expansion jar (relocated below) because PlaceholderAPI
    // only provides its own classes to expansions, not third-party libraries.
    implementation("redis.clients:jedis:5.2.0")
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(21)
}

tasks {
    shadowJar {
        archiveClassifier.set("")
        relocate("redis.clients", "xyz.lncvrt.multiProxySyncPlaceholders.libs.redis")
        relocate("org.apache.commons.pool2", "xyz.lncvrt.multiProxySyncPlaceholders.libs.pool2")
    }

    build {
        dependsOn(shadowJar)
    }
}
