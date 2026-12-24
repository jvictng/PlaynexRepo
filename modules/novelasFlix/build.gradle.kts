// Incremente a cada mudança, senão o Cloudstream não oferece a atualização
version = 1

cloudstream {
    description = "Novelas e doramas em português."
    authors = listOf("jvictng")

    /**
     * Status: 0 = fora do ar, 1 = ok, 2 = lento, 3 = beta
     */
    status = 3

    tvTypes = listOf("TvSeries")
    language = "pt-br"
    requiresResources = false
    isCrossPlatform = false

    iconUrl = "https://novelasflix.love/favicon.ico"
}

android {
    namespace = "com.playnex.novelasflix"
}
