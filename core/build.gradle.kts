plugins { id("com.android.library") }

android.defaultConfig.consumerProguardFiles("consumer-rules.pro")

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    api("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.15.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    testImplementation(project(":media-rtc"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213")
}

tasks.register("interopClasspath") {
    val tests = tasks.named<Test>("testDebugUnitTest")
    dependsOn(tests.map { it.classpath })
    doLast {
        layout.buildDirectory.file("interop-classpath.txt").get().asFile.writeText(tests.get().classpath.asPath)
    }
}
