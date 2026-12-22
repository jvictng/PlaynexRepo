// Incremente a cada mudança, senão o Cloudstream não oferece a atualização
version = 1

cloudstream {
    description = "Hentais dublados e legendados em HD e FHD."
    authors = listOf("jvictng")

    /**
     * Status: 0 = fora do ar, 1 = ok, 2 = lento, 3 = beta
     */
    status = 1

    tvTypes = listOf("NSFW")
    language = "pt-br"
    requiresResources = false
    isCrossPlatform = false

    iconUrl = "https://t0.gstatic.com/faviconV2?client=SOCIAL&type=FAVICON&fallback_opts=TYPE,SIZE,URL&url=http://hentailandia.com.br&size=256"
}

android {
    namespace = "com.playnex.hentailandia"
    // Resolvedor do Blogger compartilhado entre as extensões
    sourceSets.getByName("main").kotlin.directories.add(rootProject.file("helpers/blogger/src/main/kotlin").toString())
}
