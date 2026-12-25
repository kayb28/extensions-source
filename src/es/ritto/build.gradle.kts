import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Ritto"
    versionCode = 5
    contentWarning = ContentWarning.MIXED

    source {
        lang = "es"
        baseUrl = "https://somosrit.top"
    }

    deeplink {
        path("/obra/..*")
        path("/scan/..*")
        path("/autor/..*")
        path("/catalogo")
    }
}
