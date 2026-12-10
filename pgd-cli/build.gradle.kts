plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinSerialization)
    application
}

dependencies {
    implementation(project(":pgd-core"))
    // Optional: only loaded when the JVM is 22+ and libpg_query is installed.
    runtimeOnly(project(":pgd-native"))
    runtimeOnly(libs.logback)

    testImplementation(libs.kotlin.testJunit)
    testImplementation(libs.junit)
}

application {
    applicationName = "pgd"
    mainClass.set("io.pgdescribe.cli.MainKt")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

tasks.test {
    systemProperty("pgd.cli.classpath", sourceSets.main.get().runtimeClasspath.asPath)
}

distributions.named("main") {
    contents {
        from("native-libs") { into("native") }
    }
}

tasks.named<Tar>("distTar") {
    compression = Compression.GZIP
    archiveExtension.set("tar.gz")
}
