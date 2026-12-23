// Incremente a cada mudança, senão o Cloudstream não oferece a atualização
version = 1

cloudstream {
    description = "Canais de TV ao vivo e esportes."
    authors = listOf("jvictng")

    /**
     * Status: 0 = fora do ar, 1 = ok, 2 = lento, 3 = beta
     */
    status = 3

    tvTypes = listOf("Live")
    language = "pt-br"
    requiresResources = false
    isCrossPlatform = false

    iconUrl = "https://reidoscanais.love/apple-icon.png"
}

android {
    namespace = "com.playnex.reidoscanais"
}
