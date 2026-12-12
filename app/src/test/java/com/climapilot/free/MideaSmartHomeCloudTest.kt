package com.climapilot.free

import com.climapilot.free.midea.MideaSmartHomeCloud
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * EN: Signature and password hashes must match msmart-ng's SmartHomeCloud._Security byte for byte,
 *     otherwise Midea rejects the login. Reference values computed with the Python algorithm.
 * DE: Signatur und Passwort-Hashes müssen byte-genau zu msmart-ngs SmartHomeCloud._Security passen,
 *     sonst lehnt Midea die Anmeldung ab. Referenzwerte mit dem Python-Algorithmus berechnet.
 */
class MideaSmartHomeCloudTest {
    private val loginId = "78307011-0c53-4381-b394-9439491c"
    private val password = "das_ist_passwort1"

    @Test fun signMatchesMsmart() = assertEquals(
        "2e479647d6684a61774b1c153be33d8b6f904c953fda2ae8ff5dead10536f053",
        MideaSmartHomeCloud.sign("{\"a\":1}", "abcd"),
    )

    @Test fun passwordMatchesMsmart() = assertEquals(
        "95af4ece622c769cf68e477ce2afc047009e703b2f0a40f56c24ce866fc4c904",
        MideaSmartHomeCloud.encryptPassword(loginId, password),
    )

    @Test fun iamPasswordMatchesMsmart() = assertEquals(
        "061602dd85d0a6c42963c2e4bc42c37b37f97dc60901313bc233ee2d920ea772",
        MideaSmartHomeCloud.encryptIamPassword(loginId, password),
    )
}
