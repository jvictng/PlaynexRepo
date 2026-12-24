// Incremente a cada mudança, senão o Cloudstream não oferece a atualização
version = 2

cloudstream {
    description = "Canais de TV e esportes ao vivo."
    authors = listOf("jvictng")

    /**
     * Status: 0 = fora do ar, 1 = ok, 2 = lento, 3 = beta
     */
    status = 1

    tvTypes = listOf("Live")
    language = "pt-br"
    requiresResources = false
    isCrossPlatform = false

    iconUrl = "https://embedprime.lat/apple-touch-icon.png"
}

android {
    namespace = "com.playnex.embedprime"
}
