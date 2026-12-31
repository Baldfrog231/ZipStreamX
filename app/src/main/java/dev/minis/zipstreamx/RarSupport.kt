package dev.minis.zipstreamx

import com.github.junrar.Archive
import com.github.junrar.ArchiveOptions
import com.github.junrar.io.SeekableReadOnlyByteChannel
import com.github.junrar.volume.Volume
import com.github.junrar.volume.VolumeManager
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/**
 * Exposes one range-backed channel as the only volume Junrar is allowed to read.
 * For multi-part sets the channel is the concatenation of all volumes, so
 * Junrar never needs a second volume.
 */
class HttpVolumeManager(private val channel: SeekableByteChannel) : VolumeManager {
    override fun nextVolume(archive: Archive, lastVolume: Volume?): Volume {
        if (lastVolume != null) {
            throw IOException("Multi-volume RAR: continuation volume not available from a single link")
        }
        return object : Volume {
            override fun getChannel(): SeekableReadOnlyByteChannel =
                RarSeekableChannel(this@HttpVolumeManager.channel)
            override fun getLength(): Long = this@HttpVolumeManager.channel.size()
            override fun getArchive(): Archive = archive
        }
    }
}

/** Junrar's seekable-channel interface, delegated to the existing range channel. */
class RarSeekableChannel(private val channel: SeekableByteChannel) : SeekableReadOnlyByteChannel {
    override fun getPosition(): Long = channel.position()

    override fun setPosition(pos: Long) {
        channel.position(pos)
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(buffer: ByteArray, off: Int, count: Int): Int {
        if (count == 0) return 0
        val n = channel.read(ByteBuffer.wrap(buffer, off, count))
        return if (n < 0) -1 else n
    }

    override fun readFully(buffer: ByteArray, count: Int): Int {
        var done = 0
        while (done < count) {
            val n = read(buffer, done, count - done)
            if (n < 0) throw EOFException("Unexpected EOF after $done of $count bytes")
            done += n
        }
        return count
    }

    // ArchiveEngine owns the channel via use {}, so Junrar must not close it here.
    override fun close() = Unit
}

object RarSupport {
    init {
        // Bound Junrar's extraction threads; its default is unbounded.
        System.setProperty("junrar.extractor.max-threads", "2")
        // Junrar's default 32 KiB pipe makes the copy loop write to MediaStore in
        // tiny chunks; 1 MiB lets decompression and writing overlap in big writes.
        System.setProperty("junrar.extractor.buffer-size", "1048576")
    }

    /** The 4 GiB default dictionary budget is unsafe for a phone. */
    fun open(channel: SeekableByteChannel): Archive = Archive(
        HttpVolumeManager(channel),
        ArchiveOptions.builder().maxDictionarySize(128L * 1024 * 1024).build(),
    )
}
