import java.io.File
import org.gradle.api.tasks.PathSensitivity

/*
    Find-My-Bruecke: Apples Escrow-/CloudKit-Export als Python-Modul (Chaquopy).

    Aufbau uebernommen aus OpenTagViewer, das genau diesen Stack bereits auf Android
    betreibt. Zwei bewusste Abweichungen:

    * Chaquopy 17.2.0 statt 16.1.0 - 16.x referenziert `org.gradle.util.VersionNumber`,
      das in Gradle 9 entfernt wurde.
    * Python 3.11 statt 3.12 - hier ist kein 3.12 installiert, und Chaquopy 17 verlangt,
      dass `buildPython` exakt zur App-Version passt. Entscheidend ist aber die
      Wheel-Verfuegbarkeit: Chaquopy veroeffentlicht PyYAML-Android-Wheels fuer cp310-cp313
      (cp312/313 nur arm64/x86_64), fuer cp314 gibt es praktisch keine. 3.11 ist der
      einzige lokal vorhandene Interpreter mit passenden Android-Wheels.
      Falls im Smoke-Test ein nativer dlopen-Fehler auf einem 16-KB-Seiten-Geraet kommt:
      auf 3.13 wechseln (dann muss lokal ein 3.13 installiert werden).
*/

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.chaquopy)
}

android {
    namespace = "me.kavishdevar.librepods.findmy"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        minSdk = 33

        // Chaquopy liefert CPython nur fuer 64-Bit-ABIs.
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1+"
        }
    }

    defaultConfig {
        externalNativeBuild {
            cmake {
                // Unicorn baut nur die x86-Emulation (CoreADI ist x86_64-Code).
                arguments += listOf("-DANDROID_STL=c++_shared")
                cppFlags += listOf("-fexceptions")
            }
        }
    }
}

/*
    FindMy >= 0.9 haengt an `anisette`, das fuer lokales Anisette `unicorn` (einen
    CPU-Emulator) importiert. Chaquopy kann unicorns nativen Code nicht fuer Android
    bauen, also scheitert die Abhaengigkeitsaufloesung ohne Stellvertreter. Wir bauen
    daher ein reines Python-Stub-Wheel aus `stubs/unicorn/` - kein vorgefertigtes .whl,
    weil ein Binaerartefakt, das eine bekannte Abhaengigkeit imitiert, schwer zu pruefen ist.
*/
val unicornStubWheel = layout.buildDirectory.file(
    "generated/stub-wheels/unicorn-2.1.1-py3-none-any.whl"
)

fun resolvePythonExecutable(): String {
    providers.gradleProperty("pythonExecutable").orNull?.let { return it }

    // Chaquopy 17: buildPython muss zur App-Version passen - hier 3.11.
    val candidates = listOf(
        File(System.getenv("LOCALAPPDATA") ?: "", "Programs/Python/Python311/python.exe"),
        File(System.getenv("USERPROFILE") ?: "", "AppData/Local/Programs/Python/Python311/python.exe"),
    )
    candidates.firstOrNull { it.isFile && it.canExecute() }?.let { return it.absolutePath }

    val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    val names = if (isWindows) listOf("python.exe", "python3.exe") else listOf("python3", "python")
    val pathDirs = (System.getenv("PATH") ?: "").split(File.pathSeparator).filter { it.isNotBlank() }
    for (name in names) {
        for (dir in pathDirs) {
            val candidate = File(dir, name)
            if (!candidate.isFile || !candidate.canExecute()) continue
            if (candidate.length() == 0L) continue
            if (candidate.absolutePath.contains("WindowsApps", ignoreCase = true)) continue
            return candidate.absolutePath
        }
    }

    throw GradleException(
        "Kein Python 3.11 gefunden. Installiere Python 3.11 oder uebergebe " +
            "-PpythonExecutable=/pfad/zu/python."
    )
}

val generateUnicornStubWheel = tasks.register<Exec>("generateUnicornStubWheel") {
    group = "build"
    description = "Baut das reine Python-Stub-Wheel fuer unicorn (Chaquopy-Stellvertreter)."

    val script = layout.projectDirectory.file("scripts/build_unicorn_stub_wheel.py")

    inputs.dir(layout.projectDirectory.dir("stubs/unicorn"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(script).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.file(unicornStubWheel)
    outputs.cacheIf { true }

    commandLine(
        resolvePythonExecutable(),
        script.asFile.absolutePath,
        unicornStubWheel.get().asFile.absolutePath
    )
}

// Chaquopy installiert aus dem Wheel-Pfad, es muss also vor pip existieren.
tasks.matching { it.name.contains("PythonRequirements") || it.name.contains("PythonReqs") }
    .configureEach { dependsOn(generateUnicornStubWheel) }

chaquopy {
    defaultConfig {
        version = "3.11"
        buildPython(resolvePythonExecutable())

        pip {
            install(unicornStubWheel.get().asFile.absolutePath)

            // Fork mit dem iCloud-Keychain-Export; ein Commit, keine Branch-Spitze.
            install(
                "git+https://github.com/parawanderer/FindMy.py@37d5ca0b4ab0143e53ca158d61cf6d5e18bd6ba8"
            )
            install("NSKeyedUnArchiver==1.5")

            // Nur 6.0.3 ist als Android-Wheel im Chaquopy-Repo verfuegbar (API-kompatibel
            // zu OpenTagViewers 6.0.2).
            install("pyyaml==6.0.3")

            // `bleak` verlangt `dbus-fast>=1.83.0; sys_platform == "linux"`, und Android
            // meldet sich als Linux. Im Chaquopy-Repo liegen nur Wheels bis 1.17.0; auf
            // Android nutzt bleak den Android-Backend-Pfad ohne D-Bus. Der lokale
            // Quell-Stub (reines Python) befriedigt nur die Aufloesung.
            install("libs/dbus-fast")
        }
    }

    sourceSets {
        getByName("main") {
            // Nur das Export-Paket, nicht der Desktop-Wizard.
            srcDir("src/main/python")
        }
    }
}
