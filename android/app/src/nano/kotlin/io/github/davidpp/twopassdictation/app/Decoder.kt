package io.github.davidpp.twopassdictation.app

import io.github.davidpp.twopassdictation.DecodedWindow
import io.github.davidpp.twopassdictation.nano.Nano

internal val decoder: Decoder? =
    Decoder { directory, language, consume ->
        Nano(directory).use { model ->
            // Nano v2 can transcribe automatically but emits no detected language label.
            consume { samples -> DecodedWindow(model.decode(samples, language)) }
        }
    }
