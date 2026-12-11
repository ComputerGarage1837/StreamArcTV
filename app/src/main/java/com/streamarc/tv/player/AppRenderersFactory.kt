package com.streamarc.tv.player

import android.content.Context
import android.os.Handler
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.streamarc.tv.data.Prefs
import com.streamarc.tv.util.AppLog

/**
 * Renderers tuned for the boxes this app runs on:
 *
 * - Audio the box's own decoders can't handle, or handle badly (MPEG Layer II on most boxes,
 *   Dolby on boxes whose Dolby decoder only works as passthrough), is decoded in software by
 *   the bundled FFmpeg renderer, which is tried before the device decoders for the formats it
 *   was built with (AAC is left to the device).
 * - Dolby / DTS bitstreams are never passed through over HDMI unless the user asks for it in
 *   Settings: many boxes claim the TV accepts them, and when it doesn't the channel is silent.
 * - Surround sound is mixed down to stereo in the app, so a 5.1 channel plays the same on a
 *   box whose sound output only really does two channels.
 * - H.264 video of 720p or smaller is decoded in software while [softwareSmallVideo] is set: the
 *   Amlogic hardware decoder path on the 4K boxes can take the whole box down (a kernel panic in
 *   its frame-sync code) on some 720p channels, and the software decoder plays those sizes fine.
 *   Anything larger stays on the hardware decoder, which software cannot keep up with.
 */
@UnstableApi
class AppRenderersFactory(context: Context) : DefaultRenderersFactory(context) {

    private val passthrough = Prefs(context).dolbyPassthrough

    init {
        setExtensionRendererMode(EXTENSION_RENDERER_MODE_PREFER)
        setEnableDecoderFallback(true)
    }

    /** Decode H.264 of 720p or smaller in software. Turned off for a player whose software decoding fell behind. */
    var softwareSmallVideo = true

    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>
    ) {
        super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
            eventHandler, eventListener, allowedVideoJoiningTimeMs, out)
        if (!softwareSmallVideo) return
        // Swap the stock device-decoder renderer for one that can see the video's size when it picks a decoder.
        val i = out.indexOfFirst { it.javaClass == MediaCodecVideoRenderer::class.java }
        if (i < 0) return
        out[i] = object : MediaCodecVideoRenderer(context, codecAdapterFactory, mediaCodecSelector,
            allowedVideoJoiningTimeMs, enableDecoderFallback, eventHandler, eventListener, DROPPED_FRAMES_TO_NOTIFY) {
            override fun getDecoderInfos(mediaCodecSelector: MediaCodecSelector, format: Format, requiresSecureDecoder: Boolean): List<MediaCodecInfo> {
                val infos = super.getDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder)
                if (requiresSecureDecoder || !isSmallH264(format)) return infos
                val software = infos.filter { it.softwareOnly && try { it.isFormatSupported(format) } catch (_: Exception) { false } }
                if (software.isEmpty() || infos.firstOrNull()?.softwareOnly == true) return infos
                AppLog.i("Player", "${format.width}x${format.height} H.264: software decoder first (720p or smaller)")
                return software + infos.filter { it !in software }
            }
        }
    }

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean
    ): AudioSink? {
        if (passthrough) return super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams)
        AppLog.i("Player", "audio sink: decode on device, stereo downmix (Dolby passthrough off)")
        @Suppress("DEPRECATION")
        return DefaultAudioSink.Builder(context)
            .setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
            .setAudioProcessorChain(DefaultAudioSink.DefaultAudioProcessorChain(stereoDownmix()))
            .setEnableFloatOutput(false)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .build()
    }

    companion object {
        /** Same as the stock renderer's own figure. */
        private const val DROPPED_FRAMES_TO_NOTIFY = 50

        /** H.264 no larger than 1280x720 either way up; an unknown size counts as large. */
        fun isSmallH264(format: Format): Boolean {
            if (format.sampleMimeType != MimeTypes.VIDEO_H264) return false
            val long = maxOf(format.width, format.height)
            val short = minOf(format.width, format.height)
            return short > 0 && long <= 1280 && short <= 720
        }

        /**
         * Mixes 3–8 channel PCM down to stereo; mono and stereo pass through untouched. Every
         * plausible channel count needs a matrix, because the processor rejects any input it
         * has no matrix for and that would fail playback outright.
         */
        fun stereoDownmix(): ChannelMixingAudioProcessor {
            val p = ChannelMixingAudioProcessor()
            p.putChannelMixingMatrix(ChannelMixingMatrix.create(1, 1))
            p.putChannelMixingMatrix(ChannelMixingMatrix.create(2, 2))
            // Rows are input channels (Android order), columns are output L, R.
            val c = 0.707f   // centre
            val s = 0.5f     // surrounds
            val f = 0.707f   // front left / right
            p.putChannelMixingMatrix(ChannelMixingMatrix(3, 2, floatArrayOf(      // L R C
                f, 0f,  0f, f,  c, c)))
            p.putChannelMixingMatrix(ChannelMixingMatrix(4, 2, floatArrayOf(      // L R Lb Rb
                f, 0f,  0f, f,  s, 0f,  0f, s)))
            p.putChannelMixingMatrix(ChannelMixingMatrix(5, 2, floatArrayOf(      // L R C Ls Rs
                f, 0f,  0f, f,  c, c,  s, 0f,  0f, s)))
            p.putChannelMixingMatrix(ChannelMixingMatrix(6, 2, floatArrayOf(      // L R C LFE Ls Rs
                f, 0f,  0f, f,  c, c,  0f, 0f,  s, 0f,  0f, s)))
            p.putChannelMixingMatrix(ChannelMixingMatrix(7, 2, floatArrayOf(      // L R C LFE Lb Rb Cb
                f, 0f,  0f, f,  c, c,  0f, 0f,  s, 0f,  0f, s,  s, s)))
            p.putChannelMixingMatrix(ChannelMixingMatrix(8, 2, floatArrayOf(      // L R C LFE Ls Rs Lb Rb
                f, 0f,  0f, f,  c, c,  0f, 0f,  s, 0f,  0f, s,  s, 0f,  0f, s)))
            return p
        }
    }
}
