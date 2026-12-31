package com.doublesymmetry.trackplayer.service

import com.doublesymmetry.kotlinaudio.models.MediaType
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.upstream.DataSpec
import com.google.android.exoplayer2.upstream.HttpDataSource
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy
import com.google.android.exoplayer2.source.LoadEventInfo
import com.google.android.exoplayer2.source.MediaLoadData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * [CrossfadeLoadErrorPolicy]: a server's error answer fails the load at once (parity with AVPlayer,
 * Djeeloo PR 538), a load with no answer keeps ExoPlayer's default retries.
 */
class CrossfadeLoadErrorPolicyTest {
    // DataSpec needs an android.net.Uri, a stub on the plain JVM (no Robolectric here): the
    // exceptions only keep a reference to it, so an instance made without a constructor will do.
    private fun <T> withoutConstructor(type: Class<T>): T {
        val field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return type.cast(unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type))
    }

    private val dataSpec: DataSpec = withoutConstructor(DataSpec::class.java)

    private fun secondFailure(error: IOException) = LoadErrorHandlingPolicy.LoadErrorInfo(
        withoutConstructor(LoadEventInfo::class.java),
        MediaLoadData(C.DATA_TYPE_MEDIA),
        error,
        // The default policy waits (count - 1) s before a new try: the second failure shows it.
        2
    )

    private fun refused(status: Int) = HttpDataSource.InvalidResponseCodeException(
        status, "status $status", null, emptyMap(), dataSpec, ByteArray(0)
    )

    @Test
    fun aServerErrorAnswerIsNotAskedAgain() {
        for (status in listOf(403, 404, 410, 500, 503)) {
            assertEquals(C.TIME_UNSET, CrossfadeLoadErrorPolicy.retryDelayMsFor(refused(status)) { 1_000L })
        }
    }

    @Test
    fun aRefusalWrappedInAnotherErrorIsStillSeen() {
        assertTrue(CrossfadeLoadErrorPolicy.serverRefused(IOException("source", refused(503))))
    }

    @Test
    fun aLoadWithNoAnswerKeepsTheDefaultRetries() {
        val timeout = HttpDataSource.HttpDataSourceException(
            SocketTimeoutException("read timed out"),
            dataSpec,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            HttpDataSource.HttpDataSourceException.TYPE_READ
        )
        assertFalse(CrossfadeLoadErrorPolicy.serverRefused(timeout))
        assertEquals(1_000L, CrossfadeLoadErrorPolicy.retryDelayMsFor(timeout) { 1_000L })
    }

    @Test
    fun theEngineFailsARefusedDirectFileAtOnce() {
        val policy = CrossfadeLoadErrorPolicy { true }
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(secondFailure(refused(503))))
    }

    @Test
    fun anHlsSongKeepsTheDefaultRetriesBecauseTheProxyAlreadyRetries() {
        val policy = CrossfadeLoadErrorPolicy { false }
        assertTrue(policy.getRetryDelayMsFor(secondFailure(refused(503))) > 0L)
    }

    @Test
    fun onlyADirectFileFailsAtOnce() {
        assertTrue(CrossfadeLoadErrorPolicy.refusalEndsLoadFor(MediaType.DEFAULT))
        assertFalse(CrossfadeLoadErrorPolicy.refusalEndsLoadFor(MediaType.HLS))
    }

    @Test
    fun aDirectFileWithNoAnswerIsStillAskedAgain() {
        val timeout = HttpDataSource.HttpDataSourceException(
            SocketTimeoutException("read timed out"),
            dataSpec,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            HttpDataSource.HttpDataSourceException.TYPE_READ
        )
        assertEquals(1_000L, CrossfadeLoadErrorPolicy { true }.getRetryDelayMsFor(secondFailure(timeout)))
    }
}
