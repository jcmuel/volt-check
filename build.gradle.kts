import com.diffplug.spotless.extra.wtp.EclipseWtpFormatterStep

plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    id("io.gitlab.arturbosch.detekt") version "1.23.8" apply false
    id("org.jetbrains.kotlinx.kover") version "0.9.11" apply false
    id("com.diffplug.spotless") version "8.12.0"
}

// Lock the buildscript classpath: the `plugins {}` block above pins the plugin
// IDs, but each plugin pulls transitive dependencies (e.g. a Kotlin BOM) whose
// versions would otherwise float. A fresh resolution (clean CI cache) can then
// pick different transitive versions than a warm local cache, breaking the
// dependency verification. Pinning the classpath makes both resolve identically.
buildscript {
    configurations.classpath {
        resolutionStrategy.activateDependencyLocking()
    }
}

// Formats all project XML files via Spotless + WTP.
// Runs through `spotlessCheck` (part of `check`); fix with `gradle spotlessApply`.
spotless {
    format("xml") {
        target("**/*.xml")
        targetExclude("**/build/**", "scratch/**", ".idea/**")
        eclipseWtp(EclipseWtpFormatterStep.XML).configFile(file("gradle/spotless-xml.prefs"))
        trimTrailingWhitespace()
        endWithNewline()
    }
}
