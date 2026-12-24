plugins {
    id("androidcompiler.android.library")
    id("androidcompiler.android.hilt")
}

android {
    namespace = "com.androidcompiler.toolchain"
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:data"))
    implementation(project(":network"))
    implementation(libs.okhttp)
    implementation(libs.xz)

    testImplementation(libs.junit)
}
