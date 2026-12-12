plugins { java }

repositories {
    google()
    // Central rate limits hosted builds; use its documented mirror only for the pinned build tool.
    maven("https://maven-central.storage-download.googleapis.com/maven2/") {
        content {
            includeVersion("org.ow2.asm", "asm", "9.8")
            includeVersion("org.ow2", "ow2", "1.5.1")
        }
    }
    mavenCentral()
}

dependencies {
    implementation("org.ow2.asm:asm:9.8")
    testImplementation("junit:junit:4.13.2")
}

java { toolchain.languageVersion.set(JavaLanguageVersion.of(17)) }
