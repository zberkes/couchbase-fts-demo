plugins {
    java
    id("org.springframework.boot") version "4.1.0"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "zoli"
version = "0.0.1-SNAPSHOT"
description = "couchbase-fts-demo"

// Requires a JDK 25 installation. Auto-provisioning is deliberately not configured, so
// without one the build fails with "Cannot find a Java installation ... languageVersion=25".
// Point Gradle at it via JAVA_HOME, org.gradle.java.home, or -Porg.gradle.java.installations.paths.
java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-couchbase")
    implementation("org.springframework.boot:spring-boot-starter-data-couchbase")
    implementation("net.datafaker:datafaker:2.4.3")
    compileOnly("org.projectlombok:lombok")
    annotationProcessor("org.projectlombok:lombok")
    testImplementation("org.springframework.boot:spring-boot-starter-couchbase-test")
    testImplementation("org.springframework.boot:spring-boot-starter-data-couchbase-test")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-couchbase")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testCompileOnly("org.projectlombok:lombok")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testAnnotationProcessor("org.projectlombok:lombok")
}

// Self-contained: spins up its own Couchbase via Testcontainers.
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("smoke") }
}

// Runs against the local instance from docker-compose, with its seeded 20k documents.
// Aborts (does not fail) when nothing is listening on :8091.
tasks.register<Test>("smokeTest") {
    group = "verification"
    description = "Smoke-tests the running local Couchbase and its full dataset."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("smoke") }
    outputs.upToDateWhen { false }
}
