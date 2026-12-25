import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Les Poroiniens"
    versionCode = 5
    contentWarning = ContentWarning.MIXED

    source {
        lang = "fr"
        baseUrl = "https://lesporoiniens.org"
    }
}
