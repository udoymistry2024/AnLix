package com.anlix.shell.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RootfsIpcPathsTest {

    @Test
    fun requestRoundTripsEveryArgument() {
        val encoded = RootfsIpcPaths.encodeRequest(
            "s-1", listOf("anlix", "notify", "Build done", "17 files -- flag='x'")
        )
        val request = RootfsIpcPaths.parseRequest(encoded)!!
        assertEquals("s-1", request.session)
        assertEquals(listOf("anlix", "notify", "Build done", "17 files -- flag='x'"), request.argv)
    }

    @Test
    fun onlyOurOwnHeadersAreTreatedAsRequests() {
        assertNull(RootfsIpcPaths.parseRequest("https://example.com"))
        assertNull(RootfsIpcPaths.parseRequest(""))
        assertNull(RootfsIpcPaths.parseRequest("ANLIX-RESP 0\nok"))
    }

    @Test
    fun headerWithoutASessionStillRoutesToTheSharedBox() {
        assertEquals("shared", RootfsIpcPaths.parseRequest("ANLIX-REQ\nanlix battery")!!.session)
    }

    @Test
    fun responseRoundTripsMultiLineOutput() {
        val encoded = RootfsIpcPaths.encodeResponse(0, "level: 87\nstatus: charging")
        val response = RootfsIpcPaths.parseResponse(encoded)!!
        assertEquals(0, response.exitCode)
        assertEquals("level: 87\nstatus: charging", response.output)
    }

    @Test
    fun failureResponsesKeepTheirExitCode() {
        val response = RootfsIpcPaths.parseResponse(RootfsIpcPaths.encodeResponse(2, "bad"))!!
        assertEquals(2, response.exitCode)
        assertEquals("bad", response.output)
    }

    @Test
    fun partialOrForeignFilesAreNotResponses() {
        assertNull(RootfsIpcPaths.parseResponse(""))
        assertNull(RootfsIpcPaths.parseResponse("ANLIX-RESP notanumber\nbody"))
        assertNull(RootfsIpcPaths.parseResponse("ANLIX-REQ s1\nanlix battery"))
    }

    @Test
    fun sessionIdsAreFileNameSafeAndBounded() {
        assertEquals("abc_123__x", RootfsIpcPaths.sanitize("abc/123..x"))
        assertEquals("shared", RootfsIpcPaths.sanitize(null))
        assertEquals("___", RootfsIpcPaths.sanitize("///"))
        assertEquals(48, RootfsIpcPaths.sanitize("z".repeat(200)).length)
    }

    @Test
    fun requestAndResponseNamesNeverCollide() {
        assertNotEquals(
            RootfsIpcPaths.requestName("s1"),
            RootfsIpcPaths.responseName("s1")
        )
        assertTrue(RootfsIpcPaths.requestName("s1").startsWith(".anlix_req."))
        assertEquals(".open_url", RootfsIpcPaths.URL_TRIGGER)
    }

    @Test
    fun guestPreferenceOrderKeepsFastTmpFirst() {
        assertEquals("/dev/shm", RootfsIpcPaths.GUEST_DIRS.first())
        assertTrue(RootfsIpcPaths.GUEST_DIRS.contains("/tmp"))
    }

    @Test
    fun watchDirsMirrorTheGuestDirectoriesThatActuallyExist() {
        val shm = File("/data/shm")
        val rootfs = File("/data/rootfs")
        assertEquals(
            listOf(shm, File(rootfs, "tmp"), File(rootfs, "home/ubuntu")),
            RootfsIpcPaths.watchDirs(shm, rootfs)
        )
    }

    @Test
    fun stagingFileIsNotClaimedAsRequest() {
        // Regression: the observer claimed `.anlix_req.shared.tmp` mid-write,
        // deleting it before the CLI renamed it -> "cannot write" over SSH.
        assertTrue(RootfsIpcPaths.isRequestName(".anlix_req.shared-123"))
        assertFalse(RootfsIpcPaths.isRequestName(".anlix_req.shared.tmp"))
        assertFalse(RootfsIpcPaths.isRequestName(".anlix_stage.shared-123"))
        assertFalse(RootfsIpcPaths.isRequestName(".anlix_resp.shared-123"))
    }
}
