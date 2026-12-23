package com.printgo.app

import com.printgo.app.data.ipp.IppClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Secure (IPPS) printers on the local network: no question on first connect, a question only when the certificate changes. */
class TlsTrustTest {
    private val fp = "8D:86:E8:42:FA:ED:4D:33:BC:E9:7E:75:65:1C:38:D8:7C:3A:4E:A7:46:69:0B:D5:CB:39:45:7D:9C:5D:3D:BA"

    @Test
    fun firstCertificateIsTrustedWithoutAsking() {
        assertTrue(IppClient.certificateAccepted(null, fp))
        assertTrue(IppClient.certificateAccepted("", fp))
    }

    @Test
    fun sameCertificateIsTrustedAgain() {
        assertTrue(IppClient.certificateAccepted(fp, fp.lowercase()))
    }

    @Test
    fun changedCertificateIsRefused() {
        assertFalse(IppClient.certificateAccepted(fp, fp.replace("8D:86", "11:22")))
    }
}
