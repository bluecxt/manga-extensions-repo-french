import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "HentaiPaw"
    versionCode = 18
    contentWarning = ContentWarning.NSFW

    listOf("all", "en", "fr", "ja", "zh", "es", "ko", "pt", "ru", "it", "de").forEach { sourceLang ->
        source {
            lang = sourceLang
            baseUrl = "https://hentaipaw.com"
        }
    }
}
