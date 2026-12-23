import com.android.build.api.dsl.LibraryExtension

plugins {
    id("com.android.library") version "9.5.3" apply false
}

subprojects {
    apply(plugin = "com.android.library")
    apply(plugin = "maven-publish")
    group = "com.github.nuitsjp.muse-gadget-android"
    version = providers.gradleProperty("releaseVersion").getOrElse("0.2.0-SNAPSHOT")

    val noticeDir = layout.buildDirectory.dir("generated/notices").get().asFile
    val notices = tasks.register<Sync>("prepareNotices") {
        into(noticeDir)
        into("muse-gadget-android/${project.name}") {
            from(rootProject.files("LICENSE", "THIRD_PARTY_NOTICES.md", "licenses/Apache-2.0.txt"))
            from(rootProject.file("licenses/${project.name}"))
        }
    }

    tasks.named("preBuild") { dependsOn(notices) }

    extensions.configure<LibraryExtension> {
        sourceSets.getByName("main").assets.directories.add(noticeDir.absolutePath)
        namespace = "jp.nuits.muse." + project.name.replace("-", "")
        compileSdk = 35
        defaultConfig { minSdk = 30 }
        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }
        testOptions.unitTests.isReturnDefaultValues = true
        publishing.singleVariant("release") { withSourcesJar() }
    }

    afterEvaluate {
        extensions.configure<PublishingExtension> {
            publications.create<MavenPublication>("release") {
                from(components["release"])
                pom {
                    name.set(project.name)
                    description.set("Muse Gadget Android client – " + project.name)
                    url.set("https://github.com/nuitsjp/muse-gadget-android")
                    licenses { license {
                        name.set("MIT License")
                        url.set("https://opensource.org/license/mit")
                    } }
                }
            }
        }
    }
}
