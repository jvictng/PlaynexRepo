// Incremente a cada mudança, senão o Cloudstream não oferece a atualização
version = 1

cloudstream {
    description = "Animes dublados e legendados em HD e FHD."
    authors = listOf("jvictng")

    /**
     * Status: 0 = fora do ar, 1 = ok, 2 = lento, 3 = beta
     */
    status = 1

    tvTypes = listOf("Anime", "AnimeMovie")
    language = "pt-br"
    requiresResources = false
    isCrossPlatform = false

    iconUrl = "https://sushianimes.com.br/public/static/favicon.png"
}

android {
    namespace = "com.playnex.sushianimes"
    // Resolvedor do Blogger compartilhado entre as extensões
    sourceSets.getByName("main").kotlin.directories.add(rootProject.file("helpers/blogger/src/main/kotlin").toString())
}
