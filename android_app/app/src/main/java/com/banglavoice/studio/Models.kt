package com.banglavoice.studio

data class VoiceProfile(val id: String, val name: String, val duration: Double, val accuracy: Int)

data class DubSegment(val start: Double, val end: Double, val en: String, val bn: String)

data class Prompt(val emotion: String, val hint: String, val text: String)

const val MAX_VOICES = 20
const val MIN_SECONDS = 30.0

val REACTION_TAGS = listOf("[excited]", "[shocked]", "[sad]", "[angry]", "[laugh]")

val PROMPTS = listOf(
    Prompt(
        "😄 Excited",
        "Bright, fast, high-energy - smile while you speak",
        "আরে বাহ! আজকে আমি এত খুশি যে বলে বোঝাতে পারব না! চলো, সবাই মিলে উৎসব করি, এটা সত্যিই দারুণ একটা দিন!"
    ),
    Prompt(
        "😱 Shocked",
        "Breathless, surprised, voice rising at the end",
        "কী?! এটা কীভাবে সম্ভব? আমি নিজের চোখকে বিশ্বাস করতে পারছি না! সত্যিই কি এমন কিছু ঘটেছে?"
    ),
    Prompt(
        "😐 Serious",
        "Calm, low, steady and firm",
        "মনোযোগ দিয়ে শোনো। এই কাজটা খুব গুরুত্বপূর্ণ, আর এতে কোনো ভুল করার সুযোগ নেই। আমাদের সবাইকে সময়মতো দায়িত্ব পালন করতে হবে।"
    ),
    Prompt(
        "😢 Sad",
        "Slow, soft, heavy - let the voice tremble a little",
        "আজ মনটা খুব ভারী লাগছে। কিছু কিছু স্মৃতি কখনো ভোলা যায় না, আর তাদের হারানোর ব্যথা বুকের ভেতর রয়ে যায়।"
    ),
    Prompt(
        "😂 Laughing",
        "Real laughter between the words",
        "হা হা হা! তুমি এত মজার কথা বলো কীভাবে? আমি তো হাসতে হাসতে শেষ হয়ে গেলাম, আর থামতেই পারছি না!"
    )
)

/** Visual accuracy estimate of a clone based on reference duration (server enforces the same 30s minimum). */
fun accuracyOf(sec: Double): Int =
    if (sec < MIN_SECONDS) ((sec / MIN_SECONDS) * 50).toInt().coerceAtLeast(0)
    else minOf(100, (55 + (sec - MIN_SECONDS) / 60.0 * 45).toInt())
