package com.nezhahq.agent.executor

import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The `issuer|expiry` text an HTTPS probe reports for the certificate it was served.
 *
 * This is a wire format, not display text. The Dashboard splits it on `|` and parses the expiry with
 * Go's layout `2006-01-02 15:04:05 -0700 MST`; when that fails it drops the certificate without
 * raising either the expiry or the change notification. The official agent produces the same text
 * from `c.Issuer.CommonName + "|" + c.NotAfter.String()`.
 */
internal fun tlsCertificateReport(certificate: X509Certificate): String {
    val issuer = certificate.issuerX500Principal.name
    return formatCertificateReport(commonName(issuer) ?: issuer, certificate.notAfter)
}

internal fun formatCertificateReport(issuer: String, expires: Date): String {
    // Bound the issuer only. Truncating the whole field would also truncate the expiry.
    val safeIssuer = issuer.replace('|', ' ').replace('\r', ' ').replace('\n', ' ')
    return truncateUtf8(safeIssuer, 8 * 1024).toString(Charsets.UTF_8) + "|" + goUtcTimestamp(expires)
}

/**
 * [instant] as Go's `time.Time.String()` prints a UTC time with whole seconds.
 *
 * Certificate validity is defined in UTC, so the zone is fixed rather than taken from the device:
 * a local abbreviation such as `CST` is ambiguous and is not something Go can parse back.
 */
internal fun goUtcTimestamp(instant: Date): String {
    val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    format.timeZone = TimeZone.getTimeZone("UTC")
    return "${format.format(instant)} +0000 UTC"
}

/** X500Principal.name is RFC 2253. Only unescaped commas and plus signs end an attribute. */
internal fun commonName(distinguishedName: String): String? {
    var index = 0
    while (index < distinguishedName.length) {
        val isCn = distinguishedName.startsWith("CN=", index, ignoreCase = true)
        val value = if (isCn) StringBuilder() else null
        if (isCn) index += 3
        while (index < distinguishedName.length) {
            val ch = distinguishedName[index++]
            if (ch == ',' || ch == '+') break
            val next = distinguishedName.getOrNull(index)
            if (ch == '\\' && next != null && next in ",+\"\\<>;=# ") {
                value?.append(next)
                index++
            } else {
                value?.append(ch)
            }
        }
        if (value != null) return value.toString()
    }
    return null
}
