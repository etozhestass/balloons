import org.jooq.codegen.gradle.CodegenTask
import org.jooq.meta.jaxb.Logging

plugins {
    application
    java
    alias(libs.plugins.jooq)
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.shadow)
    alias(libs.plugins.kotlinter)
}

group = "org.icpclive.counter"
version = rootProject.version

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("org.icpclive.counter.ApplicationKt")
}

repositories {
    mavenCentral()
}

dependencies {
    jooqCodegen(libs.h2)

    implementation(project(":counter-contract"))
    implementation(project(":counter-core"))
    implementation(libs.bundles.ktor)
    implementation(libs.logback)
    implementation("com.github.ajalt.clikt:clikt:5.1.0")
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.h2)
    implementation(libs.bundles.jooq)
    implementation(libs.bcrypt)

    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

jooq {
    configuration {
        logging = Logging.WARN

        jdbc {
            driver = "org.h2.Driver"
            url = "jdbc:h2:mem:;INIT=RUNSCRIPT FROM '${projectDir}/src/main/resources/counter-schema.sql'"
        }

        generator {
            name = "org.jooq.codegen.KotlinGenerator"

            database {
                inputSchema = "PUBLIC"
                includes = ".*"
            }

            target {
                directory = "build/jooq"
                packageName = "org.icpclive.counter.db"
            }

            generate {
                isKotlinNotNullPojoAttributes = true
                isKotlinNotNullRecordAttributes = true
                isKotlinNotNullInterfaceAttributes = true
                isKotlinDefaultedNullablePojoAttributes = false
                isKotlinDefaultedNullableRecordAttributes = false
            }
        }
    }
}

tasks.compileKotlin {
    dependsOn(tasks.jooqCodegen)
}

tasks.withType<org.jmailen.gradle.kotlinter.tasks.ConfigurableKtLintTask> {
    dependsOn(tasks.jooqCodegen)
    exclude { it.file.path.contains("/build/jooq/") }
}

tasks {
    named<CodegenTask>("jooqCodegen") {
        inputs.file("src/main/resources/counter-schema.sql")
    }

    named<Test>("test") {
        useJUnitPlatform()
    }

    jar {
        archiveClassifier = "plain"
    }

    shadowJar {
        // Shadow 9 defaults to EXCLUDE, which drops duplicate META-INF/services before merging
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
        mergeServiceFiles()
        archiveClassifier = null
    }

    processResources {
        if (providers.gradleProperty("balloons.embedFrontend").orNull == "true") {
            from(project(":counter:frontend").tasks.named("pnpm_run_build")) {
                into("frontend")
            }
        }
    }

    register<Zip>("release") {
        group = "release"
        from(shadowJar) { rename { "counter.jar" } }
        from("release-archive")
        from(rootProject.file("LICENSE"), rootProject.file("COUNTER.md"))
        filesMatching("*.sh") { permissions { unix("755") } }
        archiveFileName = "counter-${project.version}.zip"
        destinationDirectory = project.layout.buildDirectory.dir("artifacts")
    }
}
