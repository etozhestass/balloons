import org.jooq.codegen.gradle.CodegenTask
import org.jooq.meta.jaxb.Logging

plugins {
    alias(libs.plugins.jooq)
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlinter)
}

repositories { mavenCentral() }
kotlin { jvmToolchain(21) }
dependencies {
    jooqCodegen(libs.h2)
    implementation(project(":counter-contract"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.jooq.core)
}

jooq {
    configuration {
        logging = Logging.WARN

        jdbc {
            driver = "org.h2.Driver"
            url = "jdbc:h2:mem:;INIT=RUNSCRIPT FROM '${projectDir}/src/main/resources/station-schema.sql'"
        }

        generator {
            name = "org.jooq.codegen.KotlinGenerator"

            database {
                inputSchema = "PUBLIC"
                includes = ".*"
            }

            target {
                directory = "build/jooq"
                packageName = "org.icpclive.counter.station.db"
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
        inputs.file("src/main/resources/station-schema.sql")
    }
}
