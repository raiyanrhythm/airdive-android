package com.airdive.agent.agent

import com.airdive.agent.model.AgentAction
import com.airdive.agent.model.ScreenSnapshot

/**
 * Evaluates agent actions for high-risk financial or destructive effects,
 * and recognizes short spoken commands (stop, yes, no) in several languages.
 */
object SafetyGuard {

    enum class Answer { YES, NO }

    private val fillerWords = setOf("please", "airdive", "hey", "now", "it", "that", "just", "plz")

    private val stopPhrases = setOf(
        "stop", "cancel", "abort", "pause", "hold on", "never mind", "nevermind", "quit", "stop stop",
        // Hindi / Urdu
        "ruko", "ruk jao", "rukiye", "band karo", "bas", "bas karo", "रुको", "रुक जाओ", "रुकिए", "बंद करो", "बस", "बस करो",
        "رکو", "رک جاؤ", "بند کرو", "بس", "بس کرو",
        // Bengali
        "thamo", "thamun", "bondho koro", "থামো", "থামুন", "থাম", "বন্ধ করো", "বন্ধ করুন", "বাতিল করো",
        // Spanish, Arabic
        "para", "detente", "alto", "cancela", "cancelar", "توقف", "قف"
    )

    private val yesPhrases = setOf(
        "yes", "yeah", "yep", "yup", "ok", "okay", "sure", "allow", "confirm", "go ahead", "yes go ahead", "do", "yes do",
        "proceed", "approve", "yes confirm", "yes allow",
        "haan", "han", "haan ji", "ji haan", "theek hai", "thik hai", "kar do", "हाँ", "हां", "जी हाँ", "जी हां", "ठीक है", "कर दो",
        "ہاں", "جی ہاں", "ٹھیک ہے", "کر دو",
        "hya", "hyan", "thik ache", "koro", "হ্যাঁ", "হ্যা", "জি", "ঠিক আছে", "করো", "করুন",
        "sí", "si", "vale", "claro", "نعم"
    )

    private val noPhrases = setOf(
        "no", "nope", "nah", "skip", "deny", "don't", "dont", "do not", "don't do", "dont do", "no don't", "no thanks",
        "nahi", "nahin", "mat karo", "नहीं", "नही", "मत करो", "نہیں", "مت کرو",
        "na", "korona", "না", "করো না", "لا"
    )

    private val sensitiveKeywords = listOf(
        "pay", "payment", "checkout", "check out", "place order", "confirm order", "order now", "buy", "purchase",
        "transfer", "send money", "cash out", "withdraw", "donate", "upi",
        "delete", "erase", "remove account", "factory reset", "reset phone", "erase all data", "clear data",
        "uninstall", "format sd card", "format storage",
        "भुगतान", "पेमेंट", "खरीदें", "पैसे भेजें", "हटाएं", "हटाएँ", "मिटाएं", "मिटाएँ", "डिलीट", "अनइंस्टॉल",
        "পেমেন্ট", "কিনুন", "টাকা পাঠান", "সেন্ড মানি", "ক্যাশ আউট", "মুছুন", "মুছে ফেলুন", "ডিলিট", "আনইনস্টল",
        "ادائیگی", "خریدیں", "حذف کریں", "دفع", "شراء", "حذف",
        "pagar", "comprar", "transferir", "eliminar", "borrar", "desinstalar"
    )

    private val secretFieldKeywords = listOf(
        "password", "passcode", "passwort", "contraseña", "pin", "otp", "cvv", "cvc", "card number", "one-time code",
        "verification code", "पासवर्ड", "পাসওয়ার্ড", "পিন", "ওটিপি", "پاس ورڈ"
    )

    private val sensitivePattern = wholeWords(sensitiveKeywords)
    private val secretPattern = wholeWords(secretFieldKeywords)

    private val tapTypes = setOf("tap", "tap_element", "double_tap", "long_press", "swipe")

    fun isStopCommand(utterance: String): Boolean = normalize(utterance) in stopPhrases

    /** Reads a reply to "please confirm". Anything that is not clearly yes or no returns null. */
    fun parseAnswer(utterance: String): Answer? = when (normalize(utterance)) {
        in noPhrases -> Answer.NO
        in yesPhrases -> Answer.YES
        else -> null
    }

    /**
     * Returns a human-readable safety reason if the action should be confirmed before execution,
     * or null if it is safe to run automatically.
     */
    fun checkSensitiveAction(action: AgentAction, snapshot: ScreenSnapshot): String? {
        val type = action.type.lowercase().trim()
        val target = snapshot.targetOf(action)
        val haystack = listOfNotNull(target?.text, target?.contentDescription, action.label).joinToString(" \n ")

        if (type == "type_text") {
            val secret = target?.isPassword == true || secretPattern.containsMatchIn(haystack)
            return if (secret) "Password or security code field" else null
        }
        if (type !in tapTypes) return null

        // Icon-only buttons often carry their meaning only in the resource id, e.g. "btn_delete".
        val resourceWords = target?.resourceId.orEmpty()
            .replace(Regex("([a-z])([A-Z])"), "$1 $2")
            .replace(Regex("[_-]+"), " ")
        val iconOnly = target != null && target.text.isBlank() && target.contentDescription.isBlank()
        val searched = if (iconOnly) "$haystack \n $resourceWords" else haystack

        return sensitivePattern.find(searched)?.let { "Matches sensitive action: \"${it.value.lowercase()}\"" }
    }

    private fun normalize(utterance: String): String {
        val words = utterance.lowercase()
            .replace('’', '\'')
            .replace(Regex("[.,!?;:।۔،؟¡¿\"]+"), " ")
            .trim()
            .split(Regex("\\s+"))
        return words.filterNot { it in fillerWords }.joinToString(" ")
    }

    /** Matches whole words only, so "format" never fires on "information" or "upi" on "occupied". */
    private fun wholeWords(keywords: List<String>): Regex {
        val alternatives = keywords.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        return Regex("(?<![\\p{L}\\p{M}\\p{N}])(?:$alternatives)(?![\\p{L}\\p{M}\\p{N}])", RegexOption.IGNORE_CASE)
    }
}
