
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

buildscript {
    repositories {
        mavenCentral()
    }

    dependencies {
        classpath("org.yaml:snakeyaml:2.7")
    }
}

plugins {
    java
}

group = "com.tirestore"
version = "0.1.0-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(
        platform("org.springframework.boot:spring-boot-dependencies:4.2.0")
    )

    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    testImplementation("org.testcontainers:testcontainers")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")

    testImplementation("org.postgresql:postgresql")

    testImplementation("org.flywaydb:flyway-core")
    testRuntimeOnly("org.flywaydb:flyway-database-postgresql")

    testImplementation("org.yaml:snakeyaml")
}

val provisionerDirectory = projectDir.parentFile

val databaseConfigDirectory =
    provisionerDirectory.resolve("databases")

val enabledServicesFile =
    provisionerDirectory.resolve("test-enabled-services.yml")

require(enabledServicesFile.isFile) {
    "Missing test-enabled-services.yml"
}

val yaml = Yaml(
    SafeConstructor(
        LoaderOptions().apply {
            isAllowDuplicateKeys = false
        }
    )
)

val readinessConfig = enabledServicesFile.inputStream().use {
    yaml.load<Any>(it)
} as? Map<*, *> ?: error(
    "Invalid test-enabled-services.yml"
)

val configuredServices =
    readinessConfig["services"] as? List<*>
        ?: error("Missing services list")

val enabledServices = configuredServices.map { value ->
    require(
        value is String &&
        value.matches(Regex("[a-z][a-z0-9-]*"))
    ) {
        "Invalid service name: $value"
    }

    value
}

require(enabledServices.isNotEmpty()) {
    "No services enabled for database integration testing"
}

require(enabledServices.distinct().size == enabledServices.size) {
    "Duplicate services in test-enabled-services.yml"
}

enabledServices.forEach { service ->
    require(
        databaseConfigDirectory.resolve("$service.yml").isFile
    ) {
        "Missing database configuration for enabled service: $service"
    }
}

val selectedService = providers.gradleProperty("service").orNull

require(
    selectedService == null || selectedService in enabledServices
) {
    "Service is not enabled for database integration testing: $selectedService"
}

val selectedServices =
    if (selectedService != null) {
        listOf(selectedService)
    } else {
        enabledServices.sorted()
    }

fun Test.configureDatabaseTests(service: String) {
    group = "verification"

    description = "Run database integration tests for $service"

    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath

    useJUnitPlatform()

    systemProperty("database.test.service", service)

    systemProperty(
        "database.test.provisioner",
        provisionerDirectory.absolutePath
    )

    maxParallelForks = 1

    systemProperty(
        "junit.jupiter.execution.parallel.enabled",
        "false"
    )

    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
    }

    outputs.upToDateWhen { false }
}

val serviceTestTasks = selectedServices.map { service ->
    tasks.register<Test>("testDatabase-$service") {
        dependsOn(tasks.testClasses)

        configureDatabaseTests(service)
    }
}

tasks.test {
    dependsOn(serviceTestTasks)

    enabled = false
}
