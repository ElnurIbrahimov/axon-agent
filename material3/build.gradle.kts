plugins {
    id("rikkahub.android.library.compose")
}

android {
    namespace = "me.rerere.material3"
    sourceSets {
        named("main") {
            kotlin.directories.add("$projectDir/material-color-utilities/kotlin")
        }
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.material3)
    testImplementation(libs.junit)
    // deep-10 C36 follow-up - the module's androidTest stub imports
    // androidx.test.platform/ext.junit; the dependencies were never declared because
    // nothing compiled this source set until verify.sh gained the androidTest compile
    // stage. Mirrors :web.
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
