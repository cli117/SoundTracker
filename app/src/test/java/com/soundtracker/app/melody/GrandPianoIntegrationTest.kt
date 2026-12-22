package com.soundtracker.app.melody

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GrandPianoIntegrationTest {

    @Test
    fun grandPianoEnumHasExpectedStudioConfig() {
        val piano = StudioInstrument.GRAND_PIANO
        assertEquals("三角钢琴", piano.displayName)
        assertEquals("钢琴", piano.shortName)
        assertEquals(0, piano.bank)
        assertEquals(0, piano.presetNumber)
        assertEquals(4, piano.defaultOctave)
        assertEquals(1.2f, piano.gainDb, 0.001f)
        assertEquals(0.30f, piano.defaultReverb, 0.001f)
        assertEquals(0.00f, piano.chorusDepth, 0.0001f)
    }

    @Test
    fun dedicatedLosslessGrandPianoSoundFontIsAlignedStereoMultiVelocityAndUnlooped() {
        val candidates = listOf(
            File("src/main/assets/soundfonts/grand_piano.sf2"),
            File("app/src/main/assets/soundfonts/grand_piano.sf2")
        )
        val sf2File = candidates.firstOrNull { it.isFile }
        assertTrue("grand_piano.sf2 should exist in assets/soundfonts", sf2File != null)

        var smplPayloadOffset = -1L
        var smplPayloadSize = 0L
        var pdtaBytes: ByteArray? = null

        RandomAccessFile(sf2File!!, "r").use { raf ->
            val fileLen = raf.length()
            assertTrue("grand_piano.sf2 should be a lossless multi-layer bank (>100 MB)", fileLen > 100L * 1024 * 1024)

            val head = ByteArray(12)
            raf.readFully(head)
            assertEquals("RIFF", String(head, 0, 4, Charsets.US_ASCII))
            assertEquals("sfbk", String(head, 8, 4, Charsets.US_ASCII))

            var pos = 12L
            val chunkHdr = ByteArray(8)
            val listTypeBuf = ByteArray(4)
            while (pos + 8L <= fileLen) {
                raf.seek(pos)
                raf.readFully(chunkHdr)
                val cid = String(chunkHdr, 0, 4, Charsets.US_ASCII)
                val csz = ByteBuffer.wrap(chunkHdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                if (cid == "LIST" && pos + 12L <= fileLen) {
                    raf.readFully(listTypeBuf)
                    val lt = String(listTypeBuf, Charsets.US_ASCII)
                    if (lt == "sdta") {
                        var sub = pos + 12L
                        val subEnd = pos + 8L + csz
                        while (sub + 8L <= subEnd) {
                            raf.seek(sub)
                            raf.readFully(chunkHdr)
                            val sid = String(chunkHdr, 0, 4, Charsets.US_ASCII)
                            val ssz = ByteBuffer.wrap(chunkHdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                            if (sid == "smpl") {
                                smplPayloadOffset = sub + 8L
                                smplPayloadSize = ssz
                                break
                            }
                            sub += 8L + ssz + (ssz and 1L)
                        }
                    } else if (lt == "pdta") {
                        val payloadLen = (csz - 4L).toInt()
                        val buf = ByteArray(payloadLen)
                        raf.readFully(buf)
                        pdtaBytes = buf
                    }
                }
                pos += 8L + csz + (csz and 1L)
            }
        }

        assertTrue("smpl chunk must exist", smplPayloadOffset > 0L && smplPayloadSize > 0L)
        assertEquals(
            "smpl payload offset must be 4-byte aligned for zero-copy int16 mmap",
            0L,
            smplPayloadOffset % 4L
        )
        val pdta = pdtaBytes ?: error("pdta chunk missing")

        val subChunks = HashMap<String, ByteArray>()
        val pdtaBuf = ByteBuffer.wrap(pdta).order(ByteOrder.LITTLE_ENDIAN)
        var p = 0
        while (p + 8 <= pdta.size) {
            val id = String(pdta, p, 4, Charsets.US_ASCII)
            val sz = pdtaBuf.getInt(p + 4)
            subChunks[id] = pdta.copyOfRange(p + 8, p + 8 + sz)
            p += 8 + sz + (sz and 1)
        }

        val phdr = ByteBuffer.wrap(subChunks["phdr"]!!).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, phdr.getShort(20).toInt() and 0xFFFF) // Program 0
        assertEquals(0, phdr.getShort(22).toInt() and 0xFFFF) // Bank 0

        val instBytes = subChunks["inst"]!!
        val ibagBuf = ByteBuffer.wrap(subChunks["ibag"]!!).order(ByteOrder.LITTLE_ENDIAN)
        val igenBuf = ByteBuffer.wrap(subChunks["igen"]!!).order(ByteOrder.LITTLE_ENDIAN)
        val shdrBytes = subChunks["shdr"]!!
        val shdrBuf = ByteBuffer.wrap(shdrBytes).order(ByteOrder.LITTLE_ENDIAN)
        val instBuf = ByteBuffer.wrap(instBytes).order(ByteOrder.LITTLE_ENDIAN)

        val zoneStart = instBuf.getShort(20).toInt() and 0xFFFF
        val zoneEnd = instBuf.getShort(22 + 20).toInt() and 0xFFFF
        val totalSamples = (smplPayloadSize / 2L).toInt()

        val velRanges = HashSet<Pair<Int, Int>>()
        val sampleTypes = HashSet<Int>()
        val sampleRates = HashSet<Int>()
        val bassMidReleases = HashSet<Int>()
        val undampedTrebleReleases = HashSet<Int>()

        data class Zone(val kLo: Int, val kHi: Int, val vLo: Int, val vHi: Int, val pan: Int)
        val zones = ArrayList<Zone>(zoneEnd - zoneStart)

        for (z in zoneStart until zoneEnd) {
            val g0 = ibagBuf.getShort(z * 4).toInt() and 0xFFFF
            val g1 = ibagBuf.getShort((z + 1) * 4).toInt() and 0xFFFF
            var kLo = 0
            var kHi = 127
            var vLo = 0
            var vHi = 127
            var pan = 0
            var relTc = -12000
            var loopMode = 0
            var sid = -1
            for (g in g0 until g1) {
                val op = igenBuf.getShort(g * 4).toInt() and 0xFFFF
                val amtShort = igenBuf.getShort(g * 4 + 2).toInt()
                val amtWord = amtShort and 0xFFFF
                when (op) {
                    17 -> pan = amtShort
                    38 -> relTc = amtShort
                    43 -> {
                        kLo = amtWord and 0xFF
                        kHi = (amtWord ushr 8) and 0xFF
                    }
                    44 -> {
                        vLo = amtWord and 0xFF
                        vHi = (amtWord ushr 8) and 0xFF
                    }
                    53 -> sid = amtWord
                    54 -> loopMode = amtWord
                }
            }
            assertTrue("Every instrument zone must reference a valid sample", sid >= 0)
            assertEquals("Grand piano samples must be unlooped natural decays", 0, loopMode)
            velRanges.add(vLo to vHi)
            zones.add(Zone(kLo, kHi, vLo, vHi, pan))

            val shOff = sid * 46
            val sStart = shdrBuf.getInt(shOff + 20)
            val sEnd = shdrBuf.getInt(shOff + 24)
            val sRate = shdrBuf.getInt(shOff + 36)
            val sType = shdrBuf.getShort(shOff + 44).toInt() and 0xFFFF
            assertTrue("Sample bounds must fit inside smpl payload", sStart in 0 until sEnd && sEnd <= totalSamples)
            sampleRates.add(sRate)
            sampleTypes.add(sType)

            if (kHi < 89) bassMidReleases.add(relTc)
            if (kLo >= 89) undampedTrebleReleases.add(relTc)
        }

        assertEquals("Dedicated piano must have 8 physical velocity layers", 8, velRanges.size)
        assertEquals("Dedicated piano must be 44.1 kHz", setOf(44100), sampleRates)
        assertEquals("Dedicated piano must use true stereo L/R sample pairs (types 2 & 4)", setOf(2, 4), sampleTypes)
        assertTrue(
            "High undamped treble (F6..C8) must have longer release than damped bass/mid",
            (undampedTrebleReleases.minOrNull() ?: -12000) > (bassMidReleases.maxOrNull() ?: 0)
        )

        // Verify key/velocity coverage across the full playable piano span & extreme transpositions
        for (key in listOf(0, 21, 24, 36, 48, 60, 72, 84, 89, 96, 108, 127)) {
            for (vel in listOf(0, 15, 28, 29, 44, 60, 74, 88, 102, 115, 116, 127)) {
                val pans = zones.filter { key in it.kLo..it.kHi && vel in it.vLo..it.vHi }.map { it.pan }.sorted()
                assertEquals("key=$key vel=$vel must trigger an exact stereo L/R pair", listOf(-500, 500), pans)
            }
        }
    }

    @Test
    fun baseSoundFontNoLongerContainsLegacyGrandPianoPreset() {
        val candidates = listOf(
            File("src/main/assets/soundfonts/studio_instruments.sf2"),
            File("app/src/main/assets/soundfonts/studio_instruments.sf2")
        )
        val sf2File = candidates.firstOrNull { it.isFile }
        assertTrue("studio_instruments.sf2 should exist", sf2File != null)
        val bytes = sf2File!!.readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var phdrOffset = -1
        var phdrSize = 0
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val sz = buf.getInt(pos + 4)
            if (id == "LIST" && pos + 12 <= bytes.size && String(bytes, pos + 8, 4, Charsets.US_ASCII) == "pdta") {
                var sub = pos + 12
                val end = pos + 8 + sz
                while (sub + 8 <= end) {
                    val subId = String(bytes, sub, 4, Charsets.US_ASCII)
                    val subSz = buf.getInt(sub + 4)
                    if (subId == "phdr") {
                        phdrOffset = sub + 8
                        phdrSize = subSz
                        break
                    }
                    sub += 8 + subSz + (subSz and 1)
                }
                break
            }
            pos += 8 + sz + (sz and 1)
        }
        assertTrue(phdrOffset > 0 && phdrSize >= 38 * 2)
        val presetCount = (phdrSize / 38) - 1
        assertEquals(11, presetCount)
        for (i in 0 until presetCount) {
            val recOff = phdrOffset + i * 38
            val presetNum = buf.getShort(recOff + 20).toInt() and 0xFFFF
            val bankNum = buf.getShort(recOff + 22).toInt() and 0xFFFF
            assertFalse("Legacy preset 0:0 must not exist in studio_instruments.sf2", bankNum == 0 && presetNum == 0)
        }
    }
}
