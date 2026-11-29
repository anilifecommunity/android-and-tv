plugins { java }

repositories { google(); mavenCentral() }

dependencies {
    implementation("org.ow2.asm:asm:9.8")
    testImplementation("junit:junit:4.13.2")
}

java { toolchain.languageVersion.set(JavaLanguageVersion.of(17)) }
