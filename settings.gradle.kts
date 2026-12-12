plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "balloons"

include(":frontend", ":counter-contract", ":counter-core", ":counter", ":counter:frontend")
