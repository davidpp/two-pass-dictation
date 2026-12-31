package io.github.davidpp.twopassdictation.app

import io.github.davidpp.twopassdictation.nano.Nano

internal val decoder: Decoder? =
    Decoder { directory, language, consume ->
        Nano(directory).use { model ->
            consume { samples -> model.decode(samples, language) }
        }
    }
