// Incremente a cada mudança, senão o Cloudstream não oferece a atualização
version = 1

cloudstream {
    description = "Animes, doramas, tokusatsus e filmes."
    authors = listOf("jvictng")

    /**
     * Status: 0 = fora do ar, 1 = ok, 2 = lento, 3 = beta
     */
    status = 1

    tvTypes = listOf("Anime", "AsianDrama", "TvSeries", "Movie")
    language = "pt-br"
    requiresResources = false
    isCrossPlatform = false

    iconUrl = "https://i.postimg.cc/1tzYdPfK/cineotaku.png"
}

android {
    namespace = "com.playnex.cineotaku"

    // Código compartilhado entre as extensões da plataforma contenthub
    sourceSets.getByName("main").kotlin.directories.add(rootProject.file("helpers/contenthub/src/main/kotlin").toString())
}
