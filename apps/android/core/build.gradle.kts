import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// The vault on the phone (vault/): every dependency is permissive and plain
// JVM, so the format and its cross-implementation vectors are tested here,
// with no Android.
val zstdJni = "com.github.luben:zstd-jni:1.5.6-8"

dependencies {
    // Android ships org.json in the platform, so the app gets it for free;
    // only the JVM the tests run on needs the jar.
    compileOnly("org.json:json:20240303")
    testImplementation("org.json:json:20240303")
    // The app's bridge to Proton (core/proton/ProtonBridge.kt): a small HTTP
    // server in plain Java, so it runs in the app and in these tests alike.
    api("org.nanohttpd:nanohttpd:2.3.1")

    // Argon2id (MIT-style Bouncy Castle licence).
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")
    // The vault file and the index as JSON trees (Apache-2.0).
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    // WebDAV, S3, Dropbox and Google Drive (Apache-2.0).
    api("com.squareup.okhttp3:okhttp:4.12.0")
    // zstd (BSD-2-Clause). The app takes the Android build of the same
    // classes (the .aar with its native libraries); here the JVM jar, whose
    // natives cover the machines the tests run on.
    compileOnly(zstdJni)
    testImplementation(zstdJni)

    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    // A recovery kit is sealed under Argon2id with 512 MiB of memory.
    maxHeapSize = "1536m"
    // -Psand.vectors=DIR reads a freshly generated set instead of the committed one;
    // -Psand.writeVectors=DIR has the Kotlin side write its own for the Go test.
    providers.gradleProperty("sand.vectors").orNull?.let { systemProperty("sand.vectors", it) }
    providers.gradleProperty("sand.writeVectors").orNull?.let { systemProperty("sand.writeVectors", it) }
    inputs.dir("src/test/resources/vectors").optional()
}
