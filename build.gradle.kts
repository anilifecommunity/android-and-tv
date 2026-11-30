// Top-level build file — plugins are declared here and applied per-module.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.multiplatform.library) apply false
    alias(libs.plugins.android.lint) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.androidx.baselineprofile) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

// Jackson's virtual platform otherwise removes constructors used by compiled plugins.
val extensionJacksonKotlin = libs.cloudstream.jackson.asProvider().get().toString()
subprojects {
    configurations.configureEach {
        if (!name.startsWith("lint", ignoreCase = true)) {
            resolutionStrategy.force(extensionJacksonKotlin)
        }
    }
}
