// Incremente a cada mudança, senão o Cloudstream não oferece a atualização
version = 1

cloudstream {
    description = "Animes dublados e legendados."
    authors = listOf("jvictng")

    /**
     * Status: 0 = fora do ar, 1 = ok, 2 = lento, 3 = beta
     */
    status = 1

    tvTypes = listOf("Anime", "AnimeMovie")
    language = "pt-br"
    requiresResources = false
    isCrossPlatform = false

    iconUrl = "https://i.postimg.cc/fbY9h00b/cineanimes.png"
}

android {
    namespace = "com.playnex.cineanimes"

    // Código compartilhado entre as extensões da plataforma contenthub
    sourceSets.getByName("main").kotlin.directories.add(rootProject.file("helpers/contenthub/src/main/kotlin").toString())
}
