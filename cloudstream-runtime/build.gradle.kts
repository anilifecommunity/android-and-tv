import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.multiplatform.library)
    alias(libs.plugins.android.lint)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    android {
        namespace = "com.lagradost.api"
        compileSdk = 35
        minSdk = 22
        optimization.consumerKeepRules.publish = true
        optimization.consumerKeepRules.files("consumer-rules.pro")
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_1_8)
            moduleName.set("library")
        }
        withHostTest { isIncludeAndroidResources = true }
    }
    compilerOptions {
        freeCompilerArgs.addAll("-Xexpect-actual-classes", "-Xannotation-default-target=param-property")
    }
    sourceSets {
        all {
            languageSettings.optIn("com.lagradost.cloudstream3.InternalAPI")
            languageSettings.optIn("com.lagradost.cloudstream3.Prerelease")
        }
        commonMain {
            kotlin.srcDir("upstream/library/src/commonMain/kotlin")
            dependencies {
                implementation(libs.cloudstream.annotation)
                implementation(libs.cloudstream.jackson)
                implementation(libs.cloudstream.jackson.databind)
                implementation(libs.cloudstream.jackson.core)
                implementation(libs.cloudstream.jackson.annotations)
                implementation(libs.cloudstream.jsoup)
                implementation(libs.cloudstream.atomicfu)
                implementation(libs.cloudstream.coroutines)
                implementation(libs.cloudstream.datetime)
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.cloudstream.ksoup)
                implementation(libs.cloudstream.ktor)
                implementation(libs.cloudstream.nicehttp)
                implementation(libs.cloudstream.rhino)
                implementation(libs.cloudstream.tmdb)
                implementation(libs.cloudstream.cryptography)
                implementation(libs.cloudstream.cryptography.provider)
                implementation(libs.cloudstream.fuzzywuzzy)
            }
        }
        commonTest {
            kotlin.srcDir("upstream/library/src/commonTest/kotlin")
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.cloudstream.coroutines.test)
            }
        }
        androidMain {
            kotlin.srcDir("host")
            kotlin.srcDirs("upstream/library/src/jvmCommonMain/kotlin", "upstream/library/src/androidMain/kotlin")
            dependencies {
                implementation(libs.cloudstream.coroutines.android)
                implementation(libs.kotlin.reflect)
                implementation(libs.cloudstream.newpipe)
            }
        }
        getByName("androidHostTest").dependencies {
            implementation(libs.junit)
            implementation("org.robolectric:robolectric:4.15.1")
        }
    }
}

tasks.withType<Test>().configureEach {
    // Match the app's official Central mirror for uncached API22 fixtures on hosted runners.
    systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
}
