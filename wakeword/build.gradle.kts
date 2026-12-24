plugins { id("com.android.library") }

android.defaultConfig.consumerProguardFiles("consumer-rules.pro")

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    testImplementation("junit:junit:4.13.2")
}
