plugins {
  kotlin("multiplatform") version "2.4.21"
  alias(libs.plugins.spotless)
}

group = "io.github.safeuq"

version = "0.1.0"

kotlin {
  jvmToolchain(25)
  jvm {
    mainRun { mainClass.set("automateflow.cli.MainKt") }
  }
  js {
    nodejs()
  }
  macosArm64()
  iosArm64()
  iosSimulatorArm64()
  linuxX64()

  sourceSets {
    commonMain.dependencies {
      implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.12.0")
    }
    commonTest.dependencies {
      implementation(kotlin("test"))
    }
  }
}

spotless {
  format("misc") {
    target("*.md")
    trimTrailingWhitespace()
    endWithNewline()
  }
  kotlinGradle { ktfmt().googleStyle() }
}

spotless {
  kotlin {
    target("src/**/*.kt")
    ktfmt().googleStyle()
  }
}

// Round-trip tests read the private sample flows from samples/ (git-ignored, never published).
tasks.withType<Test>().configureEach {
  systemProperty("flo.samples", rootDir.resolve("samples").absolutePath)
}
