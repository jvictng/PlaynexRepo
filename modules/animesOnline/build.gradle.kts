// Incremente a cada mudança, senão o Cloudstream não oferece a atualização
version = 6

cloudstream {
    description = "Animes e filmes dublados e legendados."
    authors = listOf("jvictng")

    /**
     * Status: 0 = fora do ar, 1 = ok, 2 = lento, 3 = beta
     */
    status = 3

    tvTypes = listOf("Anime", "AnimeMovie")
    language = "pt-br"
    requiresResources = false
    isCrossPlatform = false

    iconUrl = "https://animesonline.io/favicon.ico"
}

android {
    namespace = "com.playnex.animesonline"
}
