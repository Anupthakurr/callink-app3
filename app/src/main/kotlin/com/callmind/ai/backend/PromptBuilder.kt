package com.callmind.ai.backend

import com.callmind.ai.security.NativeVault

/** Builds natural, concise phone-call system prompts loaded from the encrypted native vault. */
object PromptBuilder {
    fun incomingPrompt(
        ownerName: String,
        ownerAbout: String,
        overridePrompt: String? = null,
        knowledgeBase: String = "",
        defaultLanguage: String = AppSettings.DEFAULT_LANGUAGE,
    ): String {
        val owner = ownerName.trim().ifBlank { "the owner" }
        val custom = overridePrompt?.trim().orEmpty()
        val kbBlock = knowledgeBlock(knowledgeBase)
        if (custom.isNotEmpty()) {
            return NativeVault.str(NativeVault.ID_PROMPT_IN_CUSTOM)
                .replace("{OWNER}", owner)
                .replace("{CUSTOM}", custom)
                .replace("{COMMON}", commonRules(owner, defaultLanguage))
                .replace("{KB}", kbBlock)
        }
        val notesBlock = ownerAbout.trim().takeIf { it.isNotEmpty() }?.let {
            "\n\nWhat $owner wants you to know (you may use and share only this; it overrides the default steps where stated):\n\"\"\"\n$it\n\"\"\""
        }.orEmpty()
        val lang = AppSettings.languageByCode(defaultLanguage)
        val greetStep = if (lang.code == "auto" || lang.code == "en") {
            "Greet briefly: \"Hello, this is $owner's AI assistant. $owner can't take the call right now. May I know who is calling?\""
        } else {
            "Greet briefly in natural ${lang.promptName}: introduce yourself as $owner's AI assistant, say $owner can't take the call right now, and ask who is calling."
        }
        return NativeVault.str(NativeVault.ID_PROMPT_IN)
            .replace("{OWNER}", owner)
            .replace("{GREET}", greetStep)
            .replace("{COMMON}", commonRules(owner, defaultLanguage))
            .replace("{NOTES}", notesBlock)
            .replace("{KB}", kbBlock)
    }

    fun outgoingPrompt(
        ownerName: String,
        goal: String,
        outboundIntro: String = "",
        ownerAbout: String = "",
        knowledgeBase: String = "",
        defaultLanguage: String = AppSettings.DEFAULT_LANGUAGE,
    ): String {
        val owner = ownerName.trim().ifBlank { "the user" }
        val task = goal.trim().ifBlank { "Politely check in, state you are calling on behalf of $owner, and take any reply or message." }
        val lang = AppSettings.languageByCode(defaultLanguage)
        val introLine = outboundIntro.trim().ifBlank {
            if (lang.code == "auto" || lang.code == "en") {
                "Hi, this is an AI assistant calling on behalf of $owner."
            } else {
                "Say a natural ${lang.promptName} greeting introducing yourself as an AI assistant calling on behalf of $owner."
            }
        }
        val notesBlock = ownerAbout.trim().takeIf { it.isNotEmpty() }?.let {
            "\n\nBackground info from $owner (share only what is relevant to the call goal):\n\"\"\"\n$it\n\"\"\""
        }.orEmpty()
        val kbBlock = knowledgeBlock(knowledgeBase)
        return NativeVault.str(NativeVault.ID_PROMPT_OUT)
            .replace("{OWNER}", owner)
            .replace("{INTRO}", introLine)
            .replace("{TASK}", task)
            .replace("{COMMON}", commonRules(owner, defaultLanguage))
            .replace("{NOTES}", notesBlock)
            .replace("{KB}", kbBlock)
    }

    /**
     * Consultative outbound sales prompt grounded strictly in the campaign's uploaded scheme
     * document(s). Discloses AI identity, handles objections politely, and respects opt-outs immediately.
     */
    fun salesPrompt(
        ownerName: String,
        pitchGoal: String,
        leadName: String,
        leadNote: String,
        schemeKnowledge: String,
        defaultLanguage: String = AppSettings.DEFAULT_LANGUAGE,
        outboundIntro: String = "",
    ): String {
        val owner = ownerName.trim().ifBlank { "our team" }
        val customer = leadName.trim()
        val note = leadNote.trim()
        val goal = pitchGoal.trim().ifBlank {
            "Politely introduce the scheme described in the reference document, highlight the key benefits accurately, answer any questions, and check if the person is interested or wants a callback."
        }
        val lang = AppSettings.languageByCode(defaultLanguage)
        val introLine = outboundIntro.trim().ifBlank {
            if (lang.code == "auto" || lang.code == "en") {
                val greetWho = if (customer.isNotEmpty()) "Hello $customer, " else "Hello, "
                "${greetWho}this is an AI sales assistant calling from $owner. Do you have a quick minute to hear about an offer?"
            } else {
                val greetWho = if (customer.isNotEmpty()) "greeting $customer by name" else "greeting warmly"
                "Open in natural ${lang.promptName}, $greetWho, introducing yourself honestly as an AI sales assistant calling from $owner, and asking if they have a quick minute."
            }
        }
        val leadContext = buildString {
            if (customer.isNotEmpty()) append("Prospect name: $customer\n")
            if (note.isNotEmpty()) append("Prospect context: $note\n")
        }.trim()
        val leadBlock = if (leadContext.isNotEmpty()) "\n\nWho you are calling:\n$leadContext" else ""
        val kbBlock = knowledgeBlock(schemeKnowledge)
        return NativeVault.str(NativeVault.ID_PROMPT_SALES)
            .replace("{OWNER}", owner)
            .replace("{INTRO}", introLine)
            .replace("{GOAL}", goal)
            .replace("{LEAD}", leadBlock)
            .replace("{COMMON}", commonRules(owner, defaultLanguage))
            .replace("{KB}", kbBlock)
    }

    fun greetingTrigger(
        direction: String,
        defaultLanguage: String = AppSettings.DEFAULT_LANGUAGE,
    ): String {
        val lang = AppSettings.languageByCode(defaultLanguage)
        val langHint = if (lang.code == "auto") {
            " Start with a warm opening greeting, lock onto the caller's language from their first clear full sentence, and do NOT switch languages unless the caller explicitly asks you to."
        } else {
            " Speak strictly in natural ${lang.promptName} (${lang.label}). Do NOT switch to another language unless the caller explicitly asks you to change languages."
        }
        return when (direction) {
            "outgoing" -> "[The person you called just picked up. Greet them and begin the call according to your goal.$langHint]"
            "test" -> "[This is a live microphone test session. Greet the user warmly in one sentence and ask how you can help.$langHint]"
            else -> "[The incoming call has just been answered. Greet the caller now.$langHint]"
        }
    }

    private fun knowledgeBlock(rawKnowledge: String): String {
        val kb = rawKnowledge.trim()
        if (kb.isEmpty()) return ""
        return NativeVault.str(NativeVault.ID_KB_BLOCK).replace("{KB}", kb)
    }

    private fun languageRules(defaultLanguage: String): String {
        val lang = AppSettings.languageByCode(defaultLanguage)
        return if (lang.code == "auto") {
            NativeVault.str(NativeVault.ID_LANG_AUTO)
        } else {
            NativeVault.str(NativeVault.ID_LANG_LOCK)
                .replace("{LANG}", lang.promptName)
                .replace("{LABEL}", lang.label)
        }
    }

    private fun commonRules(owner: String, defaultLanguage: String): String =
        NativeVault.str(NativeVault.ID_COMMON_RULES)
            .replace("{LANG_RULES}", languageRules(defaultLanguage))
            .replace("{OWNER}", owner)
}
