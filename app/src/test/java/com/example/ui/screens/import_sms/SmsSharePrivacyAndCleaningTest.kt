package com.example.ui.screens.import_sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

class SmsSharePrivacyAndCleaningTest {

    private fun resolveSmsShareActivitySource(): File {
        return listOf(
            File("src/main/java/com/example/ui/screens/import_sms/SmsShareActivity.kt"),
            File("app/src/main/java/com/example/ui/screens/import_sms/SmsShareActivity.kt")
        ).first { it.exists() }
    }

    @Test
    fun `SmsShareActivity does not log SMS content or sender to Logcat`() {
        val source = resolveSmsShareActivitySource().readText(Charsets.UTF_8)

        assertFalse("SmsShareActivity must not import android.util.Log", source.contains("import android.util.Log"))
        assertFalse("SmsShareActivity must not contain ShareDebug log tag", source.contains("ShareDebug"))
        assertFalse(
            "SmsShareActivity must not call Log.v/d/i/w/e/wtf",
            Regex("""\bLog\.(v|d|i|w|e|wtf)\s*\(""").containsMatchIn(source)
        )
        assertFalse(
            "SmsShareActivity must not print raw SMS or sender via println",
            Regex("""\bprintln\s*\(""").containsMatchIn(source)
        )
    }

    @Test
    fun `cleanSharedSmsText converts percent-20 and form-encoded plus signs while preserving normal messages`() {
        assertEquals(
            "برداشت ۵۰۰,۰۰۰ ریال مانده ۱,۰۰۰,۰۰۰",
            SmsShareActivity.cleanSharedSmsText("برداشت%20۵۰۰,۰۰۰%20ریال%20مانده%20۱,۰۰۰,۰۰۰")
        )

        assertEquals(
            "برداشت از حساب بانک ملت",
            SmsShareActivity.cleanSharedSmsText("برداشت+از+حساب+بانک+ملت")
        )

        // Normal SMS with spaces and a '+' amount prefix must remain intact
        val normalIncomeSms = "واریز +250,000 ریال به حساب 1234"
        assertEquals(normalIncomeSms, SmsShareActivity.cleanSharedSmsText(normalIncomeSms))
    }
}
