// Incremente a cada mudança, senão o Cloudstream não oferece a atualização
version = 2

cloudstream {
    description = "Novelas brasileiras em HD."
    authors = listOf("jvictng")

    /**
     * Status: 0 = fora do ar, 1 = ok, 2 = lento, 3 = beta
     */
    status = 1

    tvTypes = listOf("TvSeries")
    language = "pt-br"
    requiresResources = false
    isCrossPlatform = false

    iconUrl = "https://novelasflix.love/favicon.ico"
}

android {
    namespace = "com.playnex.novelasflix"
}
