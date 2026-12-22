// Incremente a cada mudança, senão o Cloudstream não oferece a atualização
version = 1

cloudstream {
    description = "Animes, donghuas e filmes."
    authors = listOf("jvictng")

    /**
     * Status: 0 = fora do ar, 1 = ok, 2 = lento, 3 = beta
     */
    status = 1

    tvTypes = listOf("Anime", "AnimeMovie")
    language = "pt-br"
    requiresResources = false
    isCrossPlatform = false

    iconUrl = "https://i.iinfo.cz/s/product-icons/android/79/11/otakulogia.png"
}

android {
    namespace = "com.playnex.otakulogia"
}
