// The protocol generator, run by `make protocol`: protocol.json's minors and the SDK's REQUIRES, from
// the vendored version table. Not part of the SDK.
plugins {
    // AGP's built-in Kotlin puts this plugin on the build classpath, at the version AGP was built with.
    id("org.jetbrains.kotlin.jvm")
    application
}

application {
    mainClass = "sh.pug.genprotocol.MainKt"
}

tasks.named<JavaExec>("run") {
    workingDir = rootDir
}

kotlin {
    compilerOptions {
        allWarningsAsErrors = true
    }
}

dependencies {
    implementation(libs.org.json)
    testImplementation(libs.kotlin.test.junit)
}
