package archive.store.derivatives

import archive.store.contract.AcceptedMime
import archive.store.disk.AudioPlan
import archive.store.disk.DerivativePlan
import archive.store.disk.DisplayPlan
import archive.store.disk.DisplayType
import archive.store.disk.FfmpegPlan
import archive.store.disk.OutputFormat
import archive.store.disk.PosterPlan
import archive.store.disk.VideoPlan
import archive.store.media.Sniffed
import archive.store.media.Sniffer

/** What the store makes so every browser can show a file. */
object Plans {
    fun displayMime(plan: DisplayPlan): AcceptedMime? = when (plan.type) {
        DisplayType.NONE -> null
        DisplayType.HEIC_TO_JPEG -> AcceptedMime.JPEG
        DisplayType.FFMPEG -> if (plan.ffmpeg?.format == OutputFormat.M4A) AcceptedMime.M4A else AcceptedMime.MP4
    }

    fun plan(sniffed: Sniffed): DerivativePlan {
        val tracks = sniffed.movie?.tracks.orEmpty()
        val video = tracks.firstOrNull { it.handler == "vide" }
        val audio = tracks.firstOrNull { it.handler == "soun" }
        return when (sniffed.mime) {
            AcceptedMime.HEIC, AcceptedMime.HEIF -> DerivativePlan(DisplayPlan.HEIC_TO_JPEG, PosterPlan.DISPLAY_IMAGE)
            AcceptedMime.JPEG, AcceptedMime.PNG, AcceptedMime.WEBP -> DerivativePlan(DisplayPlan.NONE, PosterPlan.IMAGE)
            AcceptedMime.PDF, AcceptedMime.MP3, AcceptedMime.AAC -> DerivativePlan(DisplayPlan.NONE, PosterPlan.NONE)
            AcceptedMime.M4A ->
                if (audio?.codec == "mp4a") {
                    DerivativePlan(DisplayPlan.NONE, PosterPlan.NONE)
                } else {
                    DerivativePlan(DisplayPlan.ffmpeg(FfmpegPlan(VideoPlan.NONE, AudioPlan.AAC, OutputFormat.M4A)), PosterPlan.NONE)
                }
            AcceptedMime.MP4, AcceptedMime.QUICKTIME -> {
                val ffmpeg = FfmpegPlan(
                    video = if (Sniffer.isH264(video?.codec)) VideoPlan.COPY else VideoPlan.H264,
                    audio = when {
                        audio == null -> AudioPlan.NONE
                        audio.codec == "mp4a" -> AudioPlan.COPY
                        else -> AudioPlan.AAC
                    },
                    format = OutputFormat.MP4,
                )
                if (sniffed.mime == AcceptedMime.MP4 && ffmpeg.video == VideoPlan.COPY && ffmpeg.audio != AudioPlan.AAC) {
                    DerivativePlan(DisplayPlan.NONE, PosterPlan.VIDEO)
                } else {
                    DerivativePlan(DisplayPlan.ffmpeg(ffmpeg), PosterPlan.VIDEO)
                }
            }
        }
    }
}
