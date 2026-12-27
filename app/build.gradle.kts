import java.nio.file.Files
import java.util.zip.ZipFile
import java.nio.file.StandardCopyOption

plugins {
    kotlin("jvm")
    application
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        // We are the host app, like upstream's :app module.
        optIn.addAll("com.lagradost.cloudstream3.InternalAPI", "com.lagradost.cloudstream3.Prerelease")
    }
}

dependencies {
    implementation(project(":android-shim"))
    // Translates Dalvik bytecode (classes.dex inside .cs3) to JVM bytecode.
    implementation("de.femtopedia.dex2jar:dex-translator:2.4.38")
    implementation("org.ow2.asm:asm:9.10.1")
    implementation("com.github.weisj:jsvg:1.6.1")
    implementation("org.ow2.asm:asm-tree:9.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-javafx:1.11.0")
    // Resolve the host platform before selecting platform-specific native runtimes.
    val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    val mac = System.getProperty("os.name").startsWith("Mac", ignoreCase = true)
    val arm = System.getProperty("os.arch") == "aarch64"
    // Chromium Embedded Framework: request interception, pop-up control and native browser downloads.
    implementation("me.friwi:jcefmaven:152.0.6")
    // Bundle the matching Chromium native runtime in each platform build. This adds roughly
    // 100 MB to the installer but removes the first-launch network download of JCEF.
    val jcefNativesVersion = "jcef-17e805a+cef-152.0.6+g708dc14+chromium-152.0.7977.83"
    val jcefNativesArtifact = when {
        mac && arm -> "jcef-natives-macosx-arm64"
        mac -> "jcef-natives-macosx-amd64"
        windows && arm -> "jcef-natives-windows-arm64"
        windows -> "jcef-natives-windows-amd64"
        arm -> "jcef-natives-linux-arm64"
        else -> "jcef-natives-linux-amd64"
    }
    runtimeOnly("me.friwi:$jcefNativesArtifact:$jcefNativesVersion")
    // NewPipe Extractor, which the official app ships: extensions such as YoutubeProvider (official repository) use it.
    implementation("com.github.teamnewpipe:NewPipeExtractor:v0.27.1")
    // org.xmlpull.v1 is part of Android; extensions' settings screens reference it (42 of 587 scanned).
    implementation("xmlpull:xmlpull:1.1.3.1")
    // JavaFX 21 LTS (runs on the Java 21 Ubuntu ships); GPU-accelerated, CSS-styled UI.
    // JavaFX ships per-system native code: build on Windows for the Windows version.
    val fxPlatform = when {
        windows -> "win"
        mac -> if (arm) "mac-aarch64" else "mac"
        arm -> "linux-aarch64"
        else -> "linux"
    }
    for (module in listOf("base", "graphics", "controls", "media", "web", "swing")) {
        implementation("org.openjfx:javafx-$module:21.0.8:$fxPlatform")
    }
    // Many streaming sites serve WebP posters, which JavaFX cannot decode itself.
    implementation("com.github.usefulness:webp-imageio:0.11.0")
    implementation("org.jsoup:jsoup:1.21.1")
    // Jsoup marks its nullability with JSpecify, which is provided (not transitive) by its POM.
    implementation("org.jspecify:jspecify:1.0.0")
    // Built-in player: libVLC 3 (from the system's VLC packages) through JNA.
    implementation("uk.co.caprica:vlcj:4.12.1")
    testImplementation(kotlin("test"))
    testImplementation("org.testfx:testfx-core:4.0.18")
    testImplementation("org.testfx:testfx-junit5:4.0.18")
    testRuntimeOnly("org.testfx:openjfx-monocle:21.0.2")
}

application {
    applicationName = "RoarStream"
    // Boot starts MainKt, with an installed update patch when there is one (Boot.java).
    mainClass.set("com.lagradost.cloudstream3.linux.Boot")
    applicationDefaultJvmArgs = buildList {
        addAll(listOf(
            // Plugin bytecode comes from dex2jar and may reference Android classes we only stub.
            "-XX:+UnlockDiagnosticVMOptions",
            "-XX:-BytecodeVerificationRemote",
            "--enable-native-access=ALL-UNNAMED",
        ))
        if (System.getProperty("os.name").startsWith("Mac", ignoreCase = true)) {
            // JCEF's macOS app handler and off-screen AWT rendering require these opens.
            addAll(listOf(
                "--add-opens=java.desktop/sun.awt=ALL-UNNAMED",
                "--add-opens=java.desktop/sun.lwawt=ALL-UNNAMED",
                "--add-opens=java.desktop/sun.lwawt.macosx=ALL-UNNAMED",
            ))
        }
        // JCEF's off-screen renderer uses these desktop internals on all platforms.
        addAll(listOf(
            "--add-exports=java.base/java.lang=ALL-UNNAMED",
            "--add-exports=java.desktop/sun.awt=ALL-UNNAMED",
            "--add-exports=java.desktop/sun.java2d=ALL-UNNAMED",
            "-Dstdout.encoding=UTF-8",
            "-Dstderr.encoding=UTF-8",
        ))
    }
}

tasks.test {
    useJUnitPlatform()
    // The tests load the example extension both as a real Dalvik .cs3 and as a cross-platform .jar.
    val repo = project(":examples:InternetArchiveProvider").layout.buildDirectory.dir("repo")
    val demo = project(":tests:DemoProvider").layout.buildDirectory.dir("repo")
    dependsOn(":examples:InternetArchiveProvider:makeRepo", ":tests:DemoProvider:makeRepo")
    systemProperty("example.repo", repo.get().asFile.absolutePath)
    systemProperty("demo.repo", demo.get().asFile.absolutePath)
    systemProperty("tests.dir", rootProject.file("tests").absolutePath)
    systemProperty("cloudstream.home", layout.buildDirectory.dir("test-home").get().asFile.absolutePath)
    // The mock sites run with Python; Windows calls it "python" (-Ptest.python=python).
    systemProperty("test.python", (findProperty("test.python") as String?) ?: "python3")
    // Windows: the VLC folder the app bundles (-PvlcDir=...), for the libVLC playback test.
    (findProperty("vlcDir") as String?)?.let { systemProperty("jna.library.path", it); systemProperty("cs.vlc.dir", it) }
    // Windows/Mac: the libmpv folder the app bundles (-PmpvDir=...), for the mpv playback test.
    (findProperty("mpvDir") as String?)?.let { systemProperty("cs.mpv.dir", it) }
    jvmArgs("-XX:+UnlockDiagnosticVMOptions", "-XX:-BytecodeVerificationRemote")
}

// Self-contained .deb (bundles a Java runtime) built with the JDK's jpackage:
//   ./gradlew :app:packageDeb  ->  app/build/jpackage/RoarStream_<version>_amd64.deb
val packageDeb by tasks.registering(Exec::class) {
    group = "distribution"
    dependsOn(tasks.installDist)
    val lib = layout.buildDirectory.dir("install/RoarStream/lib")
    val out = layout.buildDirectory.dir("jpackage")
    val resources = layout.buildDirectory.dir("jpackage-resources")
    val packaging = rootProject.file("packaging/linux")
    doFirst {
        out.get().asFile.deleteRecursively()
        val res = resources.get().asFile.apply { mkdirs() }
        // jpackage picks up <name>.desktop from --resource-dir, so the link handler is registered on install.
        res.resolve("RoarStream.desktop").writeText(
            packaging.resolve("cloudstream-linux.desktop").readText()
                .replace("@EXEC@", "/opt/RoarStream/bin/RoarStream")
                .replace("@ICON@", "/opt/RoarStream/lib/RoarStream.png")
        )
    }
    commandLine(buildList {
        // -PjpackageType=app-image builds the unpacked app without dpkg/fakeroot.
        val type = (findProperty("jpackageType") as String?) ?: "deb"
        addAll(listOf("jpackage", "--type", type, "--name", "RoarStream", "--app-version", "2.0.0"))
        addAll(listOf("--input", lib.get().asFile.path, "--main-jar", "app.jar"))
        addAll(listOf("--main-class", application.mainClass.get(), "--dest", out.get().asFile.path))
        addAll(listOf("--resource-dir", resources.get().asFile.path))
        addAll(listOf("--icon", rootProject.file("app/src/main/resources/ui/icon.png").path))
        addAll(listOf("--description", "RoarStream: movies, series, anime and live TV"))
        addAll(listOf("--jlink-options", "--strip-debug --no-man-pages --no-header-files --strip-native-commands"))
        // Android gives extensions roughly java.base; the rest is for Swing, TLS, Jackson, Rhino and okhttp.
        addAll(listOf("--add-modules", listOf(
            "java.base", "java.desktop", "java.logging", "java.management", "java.naming", "java.net.http", "javafx.media", "javafx.swing", "javafx.web",
            "java.prefs", "java.scripting", "java.sql", "java.xml", "jdk.charsets", "jdk.crypto.ec",
            "jdk.localedata", "jdk.unsupported", "jdk.zipfs", "jdk.httpserver",
        ).joinToString(",")))
        if (type == "deb") {
            addAll(listOf("--linux-shortcut", "--linux-menu-group", "AudioVideo;Video", "--linux-app-category", "video"))
            addAll(listOf("--linux-package-deps", "libvlc5, vlc-plugin-base, libmpv2 | libmpv1"))
        }
        application.applicationDefaultJvmArgs.forEach { addAll(listOf("--java-options", it)) }
    })
}

// Windows: the app image (RoarStream\RoarStream.exe with its own Java runtime and VLC) and the .msi installer,
// built with the JDK's jpackage on Windows (CI: the "windows" job in .github/workflows/build.yml).
//   ./gradlew :app:packageWindows -PvlcDir=C:\path\to\vlc                 -> build\jpackage-win\Stream Goat\
//   ./gradlew :app:packageWindows -PvlcDir=... -PjpackageType=msi          -> build\jpackage-win\RoarStream-<v>.msi
val packageWindows by tasks.registering(Exec::class) {
    group = "distribution"
    dependsOn(tasks.installDist)
    val lib = layout.buildDirectory.dir("install/RoarStream/lib")
    val input = layout.buildDirectory.dir("jpackage-win-input")
    val out = layout.buildDirectory.dir("jpackage-win")
    val version = file("src/main/kotlin/com/lagradost/cloudstream3/linux/ui/AppWindow.kt").readText()
        .let { Regex("VERSION = \"([0-9.]+)").find(it)!!.groupValues[1] }
    val type = (findProperty("jpackageType") as String?) ?: "app-image"
    doFirst {
        val inDir = input.get().asFile.apply { deleteRecursively(); mkdirs() }
        lib.get().asFile.copyRecursively(inDir)
        // VLC for Windows (libvlc.dll, libvlccore.dll, plugins\) goes into <app>\app\vlc; see Os.bundledVlcDir.
        (findProperty("vlcDir") as String?)?.let { file(it).copyRecursively(inDir.resolve("vlc")) }
        // libmpv (the main player, see ui/Mpv.kt) goes into <app>/mpv.
        (findProperty("mpvDir") as String?)?.let { file(it).copyRecursively(inDir.resolve("mpv")) }
        if (type == "app-image") out.get().asFile.deleteRecursively()
    }
    commandLine(buildList {
        addAll(listOf("jpackage", "--type", type, "--name", "RoarStream", "--app-version", version))
        addAll(listOf("--vendor", "Aman Singh", "--dest", out.get().asFile.path))
        addAll(listOf("--description", "RoarStream: movies, series, anime and live TV"))
        if (type == "app-image") {
            addAll(listOf("--input", input.get().asFile.path, "--main-jar", "app.jar", "--main-class", application.mainClass.get()))
            addAll(listOf("--icon", rootProject.file("packaging/windows/RoarStream.ico").path))
            // A second launcher with a console window for the command line (roarstream-cli.exe doctor, install…).
            addAll(listOf("--add-launcher", "roarstream-cli=" + rootProject.file("packaging/windows/cli-launcher.properties").path))
            addAll(listOf("--jlink-options", "--strip-debug --no-man-pages --no-header-files --strip-native-commands"))
            addAll(listOf("--add-modules", listOf(
                "java.base", "java.desktop", "java.logging", "java.management", "java.naming", "java.net.http", "javafx.media", "javafx.swing", "javafx.web",
                "java.prefs", "java.scripting", "java.sql", "java.xml", "jdk.charsets", "jdk.crypto.ec",
                "jdk.localedata", "jdk.unsupported", "jdk.zipfs", "jdk.httpserver",
            ).joinToString(",")))
            application.applicationDefaultJvmArgs.forEach { addAll(listOf("--java-options", it)) }
        } else {
            // The installer wraps the app image built first: per-user (no admin prompt), Start menu and desktop
            // shortcuts, upgrades in place (the upgrade code never changes).
            addAll(listOf("--app-image", out.get().asFile.resolve("RoarStream").path))
            addAll(listOf("--win-per-user-install", "--win-menu", "--win-menu-group", "RoarStream", "--win-shortcut"))
            addAll(listOf("--win-upgrade-uuid", "6f1c2b9e-4d1a-4c2e-9a57-3e5b8d0c7a41"))
            addAll(listOf("--about-url", "https://github.com/IamSingh01/stream-goat"))
        }
    })
}

// macOS (Apple Silicon and Intel): RoarStream.app with its own Java runtime and VLC, and a .dmg, built with the JDK's
// jpackage on a Mac (CI: .github/workflows/macos.yml). The VLC folder is VLC.app's Contents/MacOS (lib/, plugins/).
//   ./gradlew :app:packageMac -PvlcDir=/path/to/vlc                      -> build/jpackage-mac/RoarStream.app
//   ./gradlew :app:packageMac -PvlcDir=... -PjpackageType=dmg             -> build/jpackage-mac/RoarStream-<v>.dmg
val packageMac by tasks.registering(Exec::class) {
    group = "distribution"
    dependsOn(tasks.installDist)
    val lib = layout.buildDirectory.dir("install/RoarStream/lib")
    val input = layout.buildDirectory.dir("jpackage-mac-input")
    val out = layout.buildDirectory.dir("jpackage-mac")
    val runtime = layout.buildDirectory.dir("jpackage-mac-runtime")
    val javaHome = File(System.getProperty("java.home"))
    val runtimeModules = listOf(
        "java.base", "java.desktop", "java.logging", "java.management", "java.naming", "java.net.http", "javafx.media", "javafx.swing", "javafx.web",
        "java.prefs", "java.scripting", "java.sql", "java.xml", "jdk.charsets", "jdk.crypto.ec",
        "jdk.localedata", "jdk.unsupported", "jdk.zipfs", "jdk.httpserver",
    )
    val version = file("src/main/kotlin/com/lagradost/cloudstream3/linux/ui/AppWindow.kt").readText()
        .let { Regex("VERSION = \"([0-9.]+)").find(it)!!.groupValues[1] }
    val type = (findProperty("jpackageType") as String?) ?: "app-image"
    val iconFile = layout.buildDirectory.file("generated/branding/RoarStream.icns")
    doFirst {
        val inDir = input.get().asFile.apply { deleteRecursively(); mkdirs() }
        lib.get().asFile.copyRecursively(inDir)
        // Pre-extract the matching JCEF native bundle into the app image. JCEF otherwise
        // expands this ~100 MB archive on the user's first browser launch.
        val jcefNativeJar = configurations.runtimeClasspath.get().files.firstOrNull {
            it.name.startsWith("jcef-natives-macosx-") && it.extension == "jar"
        } ?: error("The macOS JCEF native runtime was not resolved")
        val jcefArchive = layout.buildDirectory.file("tmp/jcef-macos-natives.tar.gz").get().asFile
        jcefArchive.parentFile.mkdirs()
        ZipFile(jcefNativeJar).use { jar ->
            val entry = jar.entries().asSequence().firstOrNull { it.name.endsWith(".tar.gz") }
                ?: error("The JCEF native artifact contains no .tar.gz bundle")
            jar.getInputStream(entry).use { inputStream ->
                jcefArchive.outputStream().use { outputStream -> inputStream.copyTo(outputStream) }
            }
        }
        val bundledJcefDir = inDir.resolve("jcef-runtime")
        bundledJcefDir.deleteRecursively()
        copy {
            from(tarTree(resources.gzip(jcefArchive)))
            into(bundledJcefDir)
        }
        check(bundledJcefDir.resolve("build_meta.json").isFile) {
            "The bundled JCEF runtime is missing build_meta.json"
        }
        bundledJcefDir.resolve("install.lock").writeText("bundled by RoarStream\\n")
        // The extracted runtime is now the launch-time copy; don't ship the compressed
        // native archive a second time inside Contents/app/lib.
        inDir.listFiles()?.filter { it.name.startsWith("jcef-natives-macosx-") && it.extension == "jar" }
            ?.forEach { check(it.delete()) { "Could not remove duplicate JCEF native archive: $it" } }
        jcefArchive.delete()
        // Build the runtime explicitly: MacPorts jpackage can omit libjawt.dylib when it invokes jlink internally.
        val runtimeDir = runtime.get().asFile.apply { deleteRecursively() }
        val jlink = javaHome.resolve("bin/jlink")
        check(jlink.isFile) { "jlink not found in the active JDK: $jlink" }
        // JavaFX modules are supplied by the platform-specific OpenJFX dependencies,
        // not by the JDK's jmods directory. Include those modular JARs for jlink resolution.
        val javafxModuleJars = configurations.runtimeClasspath.get().files
            .filter { it.name.startsWith("javafx-") && it.extension == "jar" }
        check(javafxModuleJars.isNotEmpty()) {
            "JavaFX runtime modules were not resolved for this macOS architecture"
        }
        val modulePath = (listOf(javaHome.resolve("jmods")) + javafxModuleJars)
            .joinToString(File.pathSeparator) { it.absolutePath }
        val jlinkResult = ProcessBuilder(buildList {
            add(jlink.path)
            addAll(listOf("--module-path", modulePath))
            addAll(listOf("--add-modules", runtimeModules.joinToString(",")))
            addAll(listOf("--output", runtimeDir.path))
            addAll(listOf("--strip-debug", "--no-man-pages", "--no-header-files", "--strip-native-commands"))
        }).inheritIO().start().waitFor()
        check(jlinkResult == 0) { "jlink failed while creating the macOS runtime" }
        // Some JDK distributions keep libjawt in the full JDK but omit it from jlink output.
        // Restore it from the same JDK so the packaged runtime remains self-contained.
        val runtimeJawt = runtimeDir.resolve("lib/libjawt.dylib")
        if (!runtimeJawt.isFile) {
            val sourceJawt = javaHome.resolve("lib/libjawt.dylib")
            check(sourceJawt.isFile) {
                "The active JDK does not provide libjawt.dylib: $sourceJawt. Use a complete macOS JDK."
            }
            Files.copy(sourceJawt.toPath(), runtimeJawt.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        check(runtimeJawt.isFile) { "Could not create a complete macOS runtime (libjawt.dylib is missing)" }
        // jlink can omit the JDK's CA bundle (or fail to preserve a vendor-managed link).
        // Ship the build JDK's trust store inside the app runtime so HTTPS works without
        // depending on a separate Java installation on the user's Mac.
        val sourceCacerts = javaHome.resolve("lib/security/cacerts")
        check(sourceCacerts.isFile) { "The active JDK has no CA certificate store: $sourceCacerts" }
        val runtimeCacerts = runtimeDir.resolve("lib/security/cacerts")
        runtimeCacerts.parentFile.mkdirs()
        Files.copy(
            sourceCacerts.toPath(),
            runtimeCacerts.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
        )
        check(runtimeCacerts.isFile && runtimeCacerts.length() > 0L) {
            "Could not bundle the CA certificate store into the macOS runtime"
        }
        // Build the macOS icon from the supplied RoarStream lion asset.
        val iconset = layout.buildDirectory.dir("generated/branding/RoarStream.iconset").get().asFile
        iconset.deleteRecursively()
        iconset.mkdirs()
        // macOS Dock/app icon is deliberately separate from the in-app/splash artwork.
        val sourceIcon = rootProject.file("packaging/macos/appicon.png")
        val iconSizes = listOf(
            16 to "icon_16x16.png", 32 to "icon_16x16@2x.png",
            32 to "icon_32x32.png", 64 to "icon_32x32@2x.png",
            128 to "icon_128x128.png", 256 to "icon_128x128@2x.png",
            256 to "icon_256x256.png", 512 to "icon_256x256@2x.png",
            512 to "icon_512x512.png", 1024 to "icon_512x512@2x.png",
        )
        iconSizes.forEach { (size, name) ->
            val result = ProcessBuilder("sips", "-z", size.toString(), size.toString(), sourceIcon.path,
                "--out", iconset.resolve(name).path).inheritIO().start().waitFor()
            check(result == 0) { "sips failed while generating $name" }
        }
        iconFile.get().asFile.parentFile.mkdirs()
        val iconResult = ProcessBuilder("iconutil", "-c", "icns", iconset.path, "-o", iconFile.get().asFile.path)
            .inheritIO().start().waitFor()
        check(iconResult == 0 && iconFile.get().asFile.isFile) { "Could not create the RoarStream .icns icon" }
        // VLC's lib/ and plugins/ go into RoarStream.app/Contents/app/vlc; see Os.bundledVlcDir.
        (findProperty("vlcDir") as String?)?.let { file(it).copyRecursively(inDir.resolve("vlc")) }
        // libmpv (the main player, see ui/Mpv.kt) goes into <app>/mpv.
        (findProperty("mpvDir") as String?)?.let { file(it).copyRecursively(inDir.resolve("mpv")) }
        // FFmpeg CLI is used by yt-dlp to merge separate audio/video tracks and process HLS/DASH.
        (findProperty("ffmpegDir") as String?)?.let { file(it).copyRecursively(inDir.resolve("ffmpeg")) }
        if (type == "app-image") {
            out.get().asFile.deleteRecursively()
        } else if (type == "dmg") {
            val destination = out.get().asFile
            destination.deleteRecursively()
            destination.mkdirs()
            val imageArgs = buildList {
                addAll(listOf("jpackage", "--type", "app-image", "--name", "RoarStream", "--app-version", version))
                addAll(listOf("--vendor", "Aman Singh", "--dest", destination.path))
                addAll(listOf("--description", "RoarStream: movies, series, anime and live TV"))
                addAll(listOf("--input", input.get().asFile.path, "--main-jar", "app.jar", "--main-class", application.mainClass.get()))
                addAll(listOf("--icon", iconFile.get().asFile.path))
                addAll(listOf("--mac-package-identifier", "com.aman.roarstream", "--mac-package-name", "RoarStream"))
                addAll(listOf("--mac-app-category", "public.app-category.entertainment"))
                addAll(listOf("--runtime-image", runtimeDir.path))
                application.applicationDefaultJvmArgs.forEach { addAll(listOf("--java-options", it)) }
            }
            val result = ProcessBuilder(imageArgs).inheritIO().start().waitFor()
            check(result == 0 && destination.resolve("RoarStream.app").isDirectory) {
                "Could not create RoarStream.app before packaging the DMG"
            }
        }
    }
    commandLine(buildList {
        addAll(listOf("jpackage", "--type", type, "--name", "RoarStream", "--app-version", version))
        addAll(listOf("--vendor", "Aman Singh", "--dest", out.get().asFile.path))
        addAll(listOf("--description", "RoarStream: movies, series, anime and live TV"))
        if (type == "app-image") {
            addAll(listOf("--input", input.get().asFile.path, "--main-jar", "app.jar", "--main-class", application.mainClass.get()))
            addAll(listOf("--icon", iconFile.get().asFile.path))
            addAll(listOf("--mac-package-identifier", "com.aman.roarstream", "--mac-package-name", "RoarStream"))
            addAll(listOf("--mac-app-category", "public.app-category.entertainment"))
            addAll(listOf("--runtime-image", runtime.get().asFile.path))
            application.applicationDefaultJvmArgs.forEach { addAll(listOf("--java-options", it)) }
        } else {
            // The .dmg wraps the app image built (and signed) first, with a link to Applications to drag it to.
            addAll(listOf("--app-image", out.get().asFile.resolve("RoarStream.app").path))
        }
    })
}

// Google Drive backup: client credentials are supplied by the build environment (GitHub Actions secrets).
val cloudConfig = tasks.register("cloudConfig") {
    val out = layout.buildDirectory.dir("generated/cloud")
    val id = providers.environmentVariable("GOOGLE_CLIENT_ID").orElse("")
    val secret = providers.environmentVariable("GOOGLE_CLIENT_SECRET").orElse("")
    inputs.property("id", id)
    inputs.property("secret", secret)
    outputs.dir(out)
    doLast {
        out.get().file("stream-goat-cloud.properties").asFile.apply { parentFile.mkdirs() }
            .writeText("GOOGLE_CLIENT_ID=${id.get()}\nGOOGLE_CLIENT_SECRET=${secret.get()}\n")
    }
}

// Update patches (Boot.java, Updates): which build this is, and the certificate patches must be signed with
// (the GitHub builds export it from the signing key: ROARSTREAM_UPDATE_CERT; without it patches are off).
val updateConfig = tasks.register("updateConfig") {
    val out = layout.buildDirectory.dir("generated/update")
    val sha = providers.environmentVariable("GITHUB_SHA").orElse("dev")
    val cert = providers.environmentVariable("ROARSTREAM_UPDATE_CERT").orElse("")
    inputs.property("sha", sha)
    inputs.property("cert", cert)
    outputs.dir(out)
    doLast {
        val dir = out.get().asFile.apply { deleteRecursively(); mkdirs() }
        dir.resolve("roarstream-build.properties").writeText("build=${sha.get().take(12)}\n")
        cert.get().takeIf { it.isNotBlank() }?.let(::file)?.takeIf { it.isFile }?.copyTo(dir.resolve("roarstream-update.pem"))
    }
}
sourceSets.main { resources.srcDir(cloudConfig); resources.srcDir(updateConfig) }
