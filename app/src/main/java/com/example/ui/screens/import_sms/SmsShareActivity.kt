package com.example.ui.screens.import_sms

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import com.example.MainActivity

object SharedSmsHolder {
    var sharedText: String? = null
    var sharedSender: String? = null
}

class SmsShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val rawText = if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            intent.getStringExtra(Intent.EXTRA_TEXT)
                ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        } else null

        val extraSender = intent?.getStringExtra("address")
            ?: intent?.getStringExtra(Intent.EXTRA_SUBJECT)
            ?: intent?.getStringExtra("sender")
            ?: intent?.getStringExtra("phone_number")

        if (!rawText.isNullOrBlank()) {
            val cleaned = cleanSharedSmsText(rawText)

            SharedSmsHolder.sharedText = cleaned
            SharedSmsHolder.sharedSender = extraSender

            val mainIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("shared_sms_text", cleaned)
                if (!extraSender.isNullOrBlank()) {
                    putExtra("shared_sms_sender", extraSender)
                }
                putExtra("navigate_to", "import_sms")
            }
            startActivity(mainIntent)
        }
        finish()
    }

    companion object {
        internal fun cleanSharedSmsText(rawText: String): String {
            var cleaned = rawText
            // If the shared text contains URL encoded space %20
            if (cleaned.contains("%20")) {
                cleaned = cleaned.replace("%20", " ")
            }
            // If the shared text uses '+' as space separator (e.g. url form-encoded without spaces)
            if (cleaned.contains("+") && !cleaned.contains(" ") && cleaned.contains(Regex("""[^\d\s]\+[^\d\s]"""))) {
                cleaned = cleaned.replace("+", " ")
            }
            return cleaned
        }
    }
}
