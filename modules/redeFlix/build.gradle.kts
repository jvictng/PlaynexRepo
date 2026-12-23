// Incremente a cada mudança, senão o Cloudstream não oferece a atualização
version = 2

cloudstream {
    description = "Filmes, séries e dramas curtos."
    authors = listOf("jvictng")

    /**
     * Status: 0 = fora do ar, 1 = ok, 2 = lento, 3 = beta
     */
    status = 3

    tvTypes = listOf("TvSeries", "Movie", "Anime", "AsianDrama")
    language = "pt-br"
    requiresResources = false
    isCrossPlatform = false

    iconUrl = "https://redeflixapi.my/favicon.png"
}

android {
    namespace = "com.playnex.redeflix"
    // Bypass do Cloudflare compartilhado entre as extensões
    sourceSets.getByName("main").kotlin.directories.add(rootProject.file("helpers/cloudflare/src/main/kotlin").toString())
}
