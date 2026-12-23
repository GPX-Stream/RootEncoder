package com.pedro.whip

import android.util.Log
import com.pedro.common.AudioCodec
import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.common.base.BaseSender
import com.pedro.common.frame.MediaFrame
import com.pedro.common.onMainThread
import com.pedro.common.socket.base.UdpStreamSocket
import com.pedro.common.validMessage
import com.pedro.rtsp.rtcp.BaseSenderReport
import com.pedro.rtsp.rtp.packets.AacPacket
import com.pedro.rtsp.rtp.packets.Av1Packet
import com.pedro.rtsp.rtp.packets.BasePacket
import com.pedro.rtsp.rtp.packets.G711Packet
import com.pedro.rtsp.rtp.packets.H264Packet
import com.pedro.rtsp.rtp.packets.H265Packet
import com.pedro.rtsp.rtp.packets.OpusPacket
import com.pedro.rtsp.rtp.packets.Vp8Packet
import com.pedro.rtsp.rtp.packets.Vp9Packet
import com.pedro.rtsp.rtp.sockets.BaseRtpSocket
import com.pedro.rtsp.rtp.sockets.RtpSocketTcp
import com.pedro.rtsp.rtsp.RtpFrame
import com.pedro.rtsp.utils.CryptoProperties
import com.pedro.rtsp.utils.RtpConstants
import com.pedro.whip.utils.Nack
import com.pedro.whip.utils.ResendBudget
import com.pedro.whip.utils.ResendBuffer
import com.pedro.whip.webrtc.CommandsManager
import kotlinx.coroutines.isActive
import java.io.IOException
import java.nio.ByteBuffer

class WhipSender(
    connectChecker: ConnectChecker,
    private val commandsManager: CommandsManager
): BaseSender(connectChecker, "WhipSender") {

    private var videoPacket: BasePacket = H264Packet(commandsManager.rtpTracks.trackVideo)
    private var audioPacket: BasePacket = AacPacket(commandsManager.rtpTracks.trackAudio)
    private var rtpSocket: BaseRtpSocket? = null
    private var baseSenderReport: BaseSenderReport? = null
    // GPX R90 — what was sent last, to answer the server's resend requests
    private val videoResend = ResendBuffer(VIDEO_HISTORY, RESEND_MAX_AGE_MS, RESEND_MIN_GAP_MS) { System.nanoTime() }
    private val audioResend = ResendBuffer(AUDIO_HISTORY, RESEND_MAX_AGE_MS, RESEND_MIN_GAP_MS) { System.nanoTime() }
    private val resendBudget = ResendBudget(RESEND_SHARE, RESEND_BURST_BYTES)
    private var resendAsked = 0L
    private var resendSent = 0L
    private var resendLoggedAt = 0L

    @Throws(IOException::class)
    fun setSocketsInfo(socket: UdpStreamSocket) {
        rtpSocket = BaseRtpSocket.getInstance(socket)
        baseSenderReport = BaseSenderReport.getInstance(commandsManager.rtpTracks, socket)
    }

    fun setCrypto(rtpProperties: CryptoProperties, rtcpProperties: CryptoProperties) {
        baseSenderReport?.setCrypto(rtcpProperties)
        videoPacket.setCryptoProperties(rtpProperties)
        audioPacket.setCryptoProperties(rtpProperties)
    }

    // GPX R87 — an incomplete set is dropped and the previous packet stays, as in the other senders.
    // WHIP's client calls setVideoInfo from its connect coroutine.
    private fun dropVideoInfo(codec: String) {
        Log.e(TAG, "setVideoInfo: dropping an incomplete $codec parameter set")
    }

    override fun setVideoInfo(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) {
        videoPacket = when (commandsManager.videoCodec) {
            VideoCodec.H264 -> {
                if (pps == null) return dropVideoInfo("h264")
                H264Packet(commandsManager.rtpTracks.trackVideo).apply { sendVideoInfo(sps, pps) }
            }
            VideoCodec.H265 -> {
                if (vps == null || pps == null) return dropVideoInfo("h265")
                H265Packet(commandsManager.rtpTracks.trackVideo).apply { sendVideoInfo(sps, pps, vps) }
            }
            VideoCodec.AV1 -> Av1Packet(commandsManager.rtpTracks.trackVideo)
            VideoCodec.VP8 -> Vp8Packet(commandsManager.rtpTracks.trackVideo)
            VideoCodec.VP9 -> Vp9Packet(commandsManager.rtpTracks.trackVideo)
        }
    }

    override fun setAudioInfo(sampleRate: Int, isStereo: Boolean) {
        audioPacket = when (commandsManager.audioCodec) {
            AudioCodec.G711 -> G711Packet(commandsManager.rtpTracks.trackAudio)
            AudioCodec.AAC, AudioCodec.HE_AAC -> AacPacket(commandsManager.rtpTracks.trackAudio).apply { setAudioInfo(sampleRate) }
            AudioCodec.OPUS -> OpusPacket(commandsManager.rtpTracks.trackAudio)
        }
    }

    // GPX R72
    override fun sendsVideo(): Boolean = !commandsManager.videoDisabled

    override suspend fun onRun() {
        val ssrcVideo = commandsManager.videoSsrc
        val ssrcAudio = commandsManager.audioSsrc
        baseSenderReport?.setSSRC(ssrcVideo, ssrcAudio)
        videoPacket.setSSRC(ssrcVideo)
        audioPacket.setSSRC(ssrcAudio)
        // GPX R14 — cap WHIP packets at 1200 bytes. An SFU relaying to viewers adds RTX and header
        // extensions, and at the RTSP default the relayed packet exceeds path MTU on the viewer leg,
        // fragments and is dropped, so keyframes never arrive and the viewer sees no picture.
        videoPacket.overrideMaxPacketSize(MAX_PACKET_BYTES)
        audioPacket.overrideMaxPacketSize(MAX_PACKET_BYTES)
        val isTcp = rtpSocket is RtpSocketTcp
        while (scope.isActive && running) {
            val error = runCatching {
                consumeFrame { mediaFrame ->
                    getRtpPackets(mediaFrame) { rtpFrames ->
                        var size = 0L
                        var isVideo = false
                        rtpFrames.forEach { rtpFrame ->
                            // GPX R90 — held before it is written, so that a request cannot arrive first
                            val history = if (rtpFrame.isVideoFrame(commandsManager.rtpTracks.trackVideo)) videoResend else audioResend
                            history.put(rtpFrame.buffer)
                            resendBudget.onMedia(rtpFrame.buffer.size)
                            rtpSocket?.sendFrame(rtpFrame)
                            //4 is tcp header length
                            val packetSize = (if (isTcp) rtpFrame.length + 4 else rtpFrame.length).toLong()
                            bytesSend.addAndGet(packetSize)
                            bytesSendPerSecond.addAndGet(packetSize)
                            size += packetSize
                            isVideo = rtpFrame.isVideoFrame(commandsManager.rtpTracks.trackVideo)
                            if (isVideo) videoFramesSent.incrementAndGet()
                            else audioFramesSent.incrementAndGet()
                            if (baseSenderReport?.update(rtpFrame) == true) {
                                //4 is tcp header length
                                val reportSize = (if (isTcp) RtpConstants.REPORT_PACKET_LENGTH + 4 else RtpConstants.REPORT_PACKET_LENGTH).toLong()
                                bytesSend.addAndGet(reportSize)
                                bytesSendPerSecond.addAndGet(reportSize)
                                if (isEnableLogs) Log.i(TAG, "wrote report")
                            }
                        }
                        rtpSocket?.flush()
                        if (isEnableLogs) {
                            val type = if (isVideo) "Video" else "Audio"
                            Log.i(TAG, "wrote $type packet, size $size")
                        }
                    }
                }
            }.exceptionOrNull()
            if (error != null) {
                // GPX R61 — a send that failed because stop() closed the socket under it is a stop,
                // not a fault. BaseSender.stop() clears `running` before stopImp() closes the socket,
                // so `running` already false here means the close was on purpose. A fault while the
                // stream runs still gets one report; the same reading is not applied to the other
                // protocols' senders (fork plan, R61).
                if (!running) {
                    Log.i(TAG, "send interrupted by stop: ${error.validMessage()}")
                    return
                }
                onMainThread {
                    connectChecker.onConnectionFailed("Error send packet, ${error.validMessage()}")
                }
                Log.e(TAG, "send error: ", error)
                running = false
                return
            }
        }
    }

    /**
     * GPX R90 — writes again the packets of [nack] that are still held. They are not counted in
     * [bytesSend]: that count tells the liveness check that new media is leaving.
     */
    suspend fun resend(nack: Nack) {
        if (!running) return
        val buffer = when {
            !commandsManager.videoDisabled && nack.mediaSsrc == commandsManager.videoSsrc -> videoResend
            !commandsManager.audioDisabled && nack.mediaSsrc == commandsManager.audioSsrc -> audioResend
            else -> return
        }
        nack.sequences.forEach { sequence ->
            resendAsked++
            // a whole packet is reserved, so that one refused here stays free to be asked for again
            if (!resendBudget.spend(MAX_PACKET_BYTES)) return@forEach
            val packet = buffer.take(sequence)
            // only what is written is charged: a request that sends nothing must not use up the budget
            resendBudget.giveBack(MAX_PACKET_BYTES - (packet?.size ?: 0))
            if (packet == null) return@forEach
            try {
                rtpSocket?.sendFrame(RtpFrame(packet, 0, packet.size, 0))
                resendSent++
            } catch (e: IOException) {
                // a fault of the connection is reported by the media send, not by a resend
                Log.w(TAG, "resend failed: ${e.validMessage()}")
            }
        }
        val now = System.nanoTime()
        if (now - resendLoggedAt >= RESEND_LOG_NANOS) {
            resendLoggedAt = now
            Log.i(TAG, "resend: $resendAsked asked, $resendSent sent")
        }
    }

    override suspend fun stopImp(clear: Boolean) {
        videoResend.clear() // GPX R90
        audioResend.clear()
        baseSenderReport?.reset()
        baseSenderReport?.close()
        rtpSocket?.close()
        audioPacket.reset()
        videoPacket.reset()
    }

    private suspend fun getRtpPackets(mediaFrame: MediaFrame?, callback: suspend (List<RtpFrame>) -> Unit) {
        if (mediaFrame == null) return
        when (mediaFrame.type) {
            MediaFrame.Type.VIDEO -> videoPacket.createAndSendPacket(mediaFrame) { callback(it) }
            MediaFrame.Type.AUDIO -> audioPacket.createAndSendPacket(mediaFrame) { callback(it) }
        }
    }

    private companion object {
        // GPX R90 — about 9 s of video and 4 s of Opus at 1080p 2 Mbit/s; the age limit is the tighter one
        const val VIDEO_HISTORY = 2048
        const val AUDIO_HISTORY = 256
        // GPX R90 — a packet later than this is behind the next keyframe (1 s by default)
        const val RESEND_MAX_AGE_MS = 1_000L
        // GPX R90 — above the 75 to 100 ms round trip to the ingest, so a request in flight adds no copy
        const val RESEND_MIN_GAP_MS = 150L
        // GPX R90 — resends add at most a quarter to the media, plus about one keyframe saved up
        const val RESEND_SHARE = 4
        const val RESEND_BURST_BYTES = 65_536
        const val MAX_PACKET_BYTES = 1_200
        const val RESEND_LOG_NANOS = 1_000_000_000L // GPX diagnostic (#1220)
    }
}
