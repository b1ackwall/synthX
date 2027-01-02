package com.v1per.synthx.data.sxmic.sync

import android.content.Context
import com.v1per.synthx.data.repository.SongRepositoryImpl

/** A song's title and artists as text, for this phone's own record of a job: they are never sent or logged. */
internal data class SxmicSongName(val title: String, val artist: String)

/** The names of these songs as the library has them now; one that is gone is left out. */
internal fun sxmicSongNames(app: Context): suspend (List<String>) -> Map<String, SxmicSongName> = { ids ->
    SongRepositoryImpl.create(app).getSongsByIds(ids).associate { it.id to SxmicSongName(it.title, it.artist) }
}
