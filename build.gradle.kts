// Top-level build file for Vauchi Android
plugins {
    id("com.android.application") version "9.2.0" apply false
    id("com.android.library") version "9.2.0" apply false
    id("org.jetbrains.kotlin.android") version "2.2.10" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.2.10" apply false
    id("com.android.compose.screenshot") version "0.0.1-alpha13" apply false
    id("com.github.triplet.play") version "4.0.0" apply false
}

// A local-bindings build leaves out the published platform AAR, which a
// STRICT lock refuses as unresolved lock state. It is a development build:
// no CI or release job sets the property (vauchi/private#1426).
val usesLocalBindings =
    hasProperty("localBindings") || System.getenv("VAUCHI_LOCAL_BINDINGS") != null

allprojects {
    dependencyLocking {
        lockAllConfigurations()
        lockMode.set(if (usesLocalBindings) LockMode.LENIENT else LockMode.STRICT)
    }
}
