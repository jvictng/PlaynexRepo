rootProject.name = "playnex-repo"

// Cada pasta em modules/ com build.gradle.kts é uma extensão (módulo); shared/, docs/ e gradle/ ficam fora.
// A pasta é camelCase (dramasLove); o módulo, que dá nome à extensão e ao .cs3, é PascalCase (DramasLove).
file("modules").listFiles()
    ?.filter { it.isDirectory && File(it, "build.gradle.kts").exists() }
    ?.sortedBy { it.name }
    ?.forEach { dir ->
        val module = dir.name.replaceFirstChar { it.uppercase() }
        include(module)
        project(":$module").projectDir = dir
    }
