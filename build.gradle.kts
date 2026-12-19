plugins {
    application
    jacoco
    alias(libs.plugins.spotless)
    alias(libs.plugins.shadow)
}

group = "io.github.amarz45"
version = "0.2.0-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

// JavaFX ships one jar per operating system. This picks the one for the machine running the
// build, so a build made on Linux runs on Linux and a build made on Windows runs on Windows.
// JavaFX goes on the class path, not the module path: the app has no module-info.java,
// because Tika's forked parser starts its child JVM with the parent's class path.
val javafxPlatform: String = run {
    val os = System.getProperty("os.name").lowercase()
    val arm = System.getProperty("os.arch") in setOf("aarch64", "arm64")
    when {
        os.contains("win") -> "win"
        os.contains("mac") -> if (arm) "mac-aarch64" else "mac"
        else -> if (arm) "linux-aarch64" else "linux"
    }
}

dependencies {
    implementation(libs.lucene.core)
    implementation(libs.lucene.analysis.common)
    implementation(libs.lucene.queryparser)

    implementation(libs.tika.pipes.fork.parser)

    implementation(platform(libs.langchain4j.bom))
    implementation(libs.langchain4j.open.ai)
    implementation(libs.langchain4j.ollama)
    implementation(libs.langchain4j.embeddings.bge.small.en.v15)

    implementation(libs.jackson.databind)
    implementation(libs.jackson.jsr310)
    implementation(libs.picocli)
    implementation(libs.directory.watcher)
    implementation(libs.jul.to.slf4j)

    for (module in listOf("base", "graphics", "controls")) {
        implementation("org.openjfx:javafx-$module:${libs.versions.javafx.get()}:$javafxPlatform")
    }

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.assertj.core)
}

application {
    applicationName = "findany"
    // `findany` alone prints help; `findany gui` opens the GUI (see docs/notes/handoff.md).
    mainClass = "io.github.amarz45.findanything.ui.CliApp"
    // Lucene uses the foreign-function API for memory-mapped index files; without this flag the
    // JDK prints a "restricted method" warning on every start.
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

// One runnable jar with every library inside (`java -jar build/libs/findany.jar ...`), which
// KUMA's evaluation runner starts as `java -jar my-agent.jar --eval-session` (Stage 3).
tasks.shadowJar {
    archiveFileName = "findany.jar"
    // Shadow drops a second copy of a file before its transformers see it, unless duplicates are
    // included; the transformers below merge the copies, and the rest are removed below, so the
    // jar has one entry per name.
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    dependencies {
        // Tika's parser package is published as a .pom that only lists the parsers; the parsers
        // themselves are separate jars and stay in. The .pom has nothing to unpack.
        exclude(dependency("org.apache.tika:tika-parsers-standard-package"))
        // jcl-over-slf4j has the same classes and comes first on the launcher's class path, so
        // it's the copy the app uses; keep only it.
        exclude(dependency("commons-logging:commons-logging"))
    }
    // Bouncy Castle's OSGi manifests, which nothing reads outside OSGi.
    exclude("META-INF/versions/9/OSGI-INF/MANIFEST.MF")
    // Every library's licence and notice, one after another.
    for (file in listOf("LICENSE", "LICENSE.md", "LICENSE.txt", "NOTICE", "NOTICE.txt", "DEPENDENCIES")) {
        append("META-INF/$file")
    }
    // Lucene's codecs and analyzers, Tika's parsers and others are found through
    // META-INF/services files, which several libraries share: merge them rather than keep one.
    mergeServiceFiles()
    // Tika 4 lists its parsers, detectors and config entries the same way, in META-INF/tika/*.idx
    // files that each module jar has its own copy of. Keeping only one copy breaks the forked
    // parser ("Unrecognized parse-context entry 'timeout-limits'").
    for (list in listOf(
        "detectors", "encoding-detectors", "language-detectors", "metadata-filters",
        "parse-context", "parsers", "renderers", "translators",
    )) {
        append("META-INF/tika/$list.idx")
    }
    // Log4j 2's plugin lists, likewise.
    transform(com.github.jengelman.gradle.plugins.shadow.transformers.Log4j2PluginsCacheFileTransformer::class.java)
    manifest {
        attributes(
            // Lucene's jars hold extra classes for newer JDKs; they're only used in a multi-release jar.
            "Multi-Release" to "true",
            // The jar's equivalent of applicationDefaultJvmArgs' --enable-native-access.
            "Enable-Native-Access" to "ALL-UNNAMED",
        )
    }
}

// Puts what the KUMA image needs next to kuma/Dockerfile: the runnable jar as my-agent.jar (the
// name the course's runner starts) and a copy of the test corpus as the user's files. Both are
// generated and ignored by Git. Sync also removes corpus files that were deleted since last time;
// everything else in kuma/ is kept.
tasks.register<Sync>("kumaFiles") {
    from(tasks.shadowJar) { rename { "my-agent.jar" } }
    from("testdata/corpus") { into("corpus") }
    into("kuma")
    preserve {
        include("**")
        exclude("my-agent.jar", "corpus/**")
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-serial", "-Xlint:-processing"))
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // The GUI tests run the real JavaFX toolkit without a display: the headless windowing
    // platform (JavaFX 26 and later) with the software renderer. Left to itself, Prism picks
    // OpenGL when a display happens to exist, and that pipeline crashes the test JVM.
    systemProperty("glass.platform", "headless")
    systemProperty("prism.order", "sw")
    // Tests never touch your real index or settings: FINDANY_HOME points at the build folder.
    environment("FINDANY_HOME", layout.buildDirectory.dir("test-findany-home").get().asFile.absolutePath)
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// Test coverage (Stage 3): `./gradlew test jacocoTestReport`, then open
// build/reports/jacoco/test/html/index.html. Text extraction runs in Tika's child process, so
// Tika's own code isn't measured; IsolatedTextExtractor, in the test process, is.
jacoco {
    toolVersion = libs.versions.jacoco.get()
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        html.required = true // to read in a browser
        xml.required = true // for the report's summary table
    }
}

spotless {
    java {
        target("src/**/*.java")
        googleJavaFormat(libs.versions.googleJavaFormat.get()).aosp().reflowLongStrings(false)
    }
}
