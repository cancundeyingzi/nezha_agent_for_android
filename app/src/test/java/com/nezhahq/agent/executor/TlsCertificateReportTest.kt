package com.nezhahq.agent.executor

import java.security.KeyStore
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.security.auth.x500.X500Principal
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The Dashboard parses the expiry with Go's layout `2006-01-02 15:04:05 -0700 MST` and silently
 * drops the certificate when that fails, so these tests pin the text itself rather than a
 * round trip through this module's own formatter.
 */
class TlsCertificateReportTest {
    private lateinit var originalZone: TimeZone
    private lateinit var originalLocale: Locale

    @Before
    fun rememberDefaults() {
        originalZone = TimeZone.getDefault()
        originalLocale = Locale.getDefault()
    }

    @After
    fun restoreDefaults() {
        TimeZone.setDefault(originalZone)
        Locale.setDefault(originalLocale)
    }

    @Test
    fun `an instant is printed as Go prints a UTC time`() {
        assertEquals("2026-11-06 15:18:49 +0000 UTC", goUtcTimestamp(Date(1_793_978_329_000L)))
        assertEquals("1970-01-01 00:00:00 +0000 UTC", goUtcTimestamp(Date(0L)))
    }

    @Test
    fun `sub-second precision is dropped rather than rounded`() {
        assertEquals("1970-01-01 00:00:00 +0000 UTC", goUtcTimestamp(Date(999L)))
    }

    @Test
    fun `the device zone and locale never reach the wire`() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
        // A locale with its own digits and calendar would otherwise change the numerals.
        Locale.setDefault(Locale.forLanguageTag("ar-SA-u-nu-arab"))

        assertEquals("2026-11-06 15:18:49 +0000 UTC", goUtcTimestamp(Date(1_793_978_329_000L)))
    }

    @Test
    fun `the report matches the layout the Dashboard parses`() {
        val certificate = fixtureCertificate()

        val report = tlsCertificateReport(certificate)

        val (issuer, expiry) = report.split("|").also { assertEquals(report, 2, it.size) }
        assertEquals("localhost", issuer)
        assertTrue(expiry, GO_UTC_LAYOUT.matches(expiry))
        val parsed = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).parse(expiry.removeSuffix(" UTC"))
        assertEquals(certificate.notAfter.time / 1000, parsed!!.time / 1000)
    }

    @Test
    fun escapedIssuerSeparatorsAndMultiValuedAttributesKeepTheCommonName() {
        fun issuer(dn: String) = commonName(X500Principal(dn).name)
        assertEquals("Acme, Inc.+CA", issuer("""CN=Acme\, Inc.\+CA,O=Acme"""))
        assertEquals("Test CA", issuer("OU=Lab+CN=Test CA,C=CN"))
        assertEquals("例子\\CA", issuer("""CN=例子\\CA,O=Test"""))
        assertEquals(null, issuer("""O=Test\,CN=Alias,C=CN"""))
    }

    @Test
    fun longIssuerCannotSplitTheRecordOrTruncateTheExpiry() {
        val (issuer, expiry) = formatCertificateReport("a|b\n" + "证".repeat(4000), Date(0)).split("|")
        assertTrue(issuer.startsWith("a b "))
        assertTrue(issuer.toByteArray().size <= 8192)
        assertTrue('\uFFFD' !in issuer)
        assertEquals("1970-01-01 00:00:00 +0000 UTC", expiry)
    }

    private fun fixtureCertificate(): X509Certificate {
        val keys = KeyStore.getInstance("PKCS12")
        TlsCertificateReportTest::class.java.getResourceAsStream("/monitor-localhost.p12").use {
            keys.load(requireNotNull(it) { "Missing localhost TLS fixture" }, "changeit".toCharArray())
        }
        return keys.getCertificate("monitor-localhost") as X509Certificate
    }

    private companion object {
        val GO_UTC_LAYOUT = Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} \+0000 UTC""")
    }
}
