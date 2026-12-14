plugins { java }
group = "nl.amsterdamumc"
version = "0.1.1"
java { toolchain.languageVersion.set(JavaLanguageVersion.of(25)) }
repositories {
    mavenCentral()
    maven("https://maven.scijava.org/content/repositories/releases")
}
dependencies {
    val local = providers.gradleProperty("qupathAppDir")
    if (local.isPresent) compileOnly(fileTree(local.get()) { include("*.jar") })
    else {
        compileOnly("io.github.qupath:qupath-gui-fx:0.7.0")
        compileOnly("com.google.code.gson:gson:2.13.2")
        for (module in listOf("base", "graphics", "controls", "swing", "web"))
            compileOnly("org.openjfx:javafx-$module:25.0.2:linux")
    }
}
tasks.withType<JavaCompile>().configureEach { options.encoding = "UTF-8" }
tasks.jar {
    manifest.attributes("Implementation-Version" to project.version)
    from("LICENSE") { into("META-INF") }
}
